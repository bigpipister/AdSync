// 測試用 LDAPS 代理：讓 Samba 表現得像接受 userParameters 的真 AD
// Samba 不允許經 LDAP 寫入 userParameters（bugzilla 8077），202/205 新增帳號因此一律失敗
// 代理在 add / modify 時把這些屬性拿掉再轉給 Samba，值記在記憶體；查詢回傳時再補回去
// → 新增會成功，下一輪比對讀得到先前寫入的值，不會因屬性不見而被當成「有修改」
//   java -cp unboundid-ldapsdk.jar LdapStripProxy.java <keystore.p12> <密碼> <監聽埠=後端主機:埠> ...
// STRIP_ATTRS：要代管的屬性（逗號分隔，預設 userParameters）。代管的值只存在記憶體：
// 後端 AD 還原快照或重建時要一併重啟代理（docker compose rm -sf ldap-proxy）
import com.unboundid.ldap.listener.*;
import com.unboundid.ldap.protocol.*;
import com.unboundid.ldap.sdk.*;
import com.unboundid.util.ObjectPair;
import com.unboundid.util.ssl.*;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

public class LdapStripProxy {

    static final Set<String> STRIP = new HashSet<>();

    public static void main(String[] args) throws Exception {
        for (String a : System.getenv().getOrDefault("STRIP_ATTRS", "userParameters").split(","))
            if (!a.isBlank()) STRIP.add(a.trim().toLowerCase());

        SSLUtil serverSsl = new SSLUtil(new KeyStoreKeyManager(args[0], args[1].toCharArray(), "PKCS12", null), null);
        SSLUtil clientSsl = new SSLUtil(new TrustAllTrustManager());

        for (int i = 2; i < args.length; i++) {
            String[] p = args[i].split("[=:]");
            int port = Integer.parseInt(p[0]);
            ServerSet backend = new SingleServerSet(p[1], Integer.parseInt(p[2]), clientSsl.createSSLSocketFactory());
            Store store = new Store(p[1] + ":" + p[2]);   // 每個後端各自一份代管值
            LDAPListenerConfig cfg = new LDAPListenerConfig(port,
                    new StripHandler(new ProxyRequestHandler(backend), null, store));
            cfg.setServerSocketFactory(serverSsl.createSSLServerSocketFactory());
            new LDAPListener(cfg).startListening();
            System.out.printf("listening :%d -> %s  strip=%s%n", port, store.name, STRIP);
        }
        Thread.currentThread().join();
    }

    static boolean managed(String attr) {
        return STRIP.contains(attr.toLowerCase());
    }

    static String key(String dn) {
        try {
            return DN.normalize(dn);
        } catch (LDAPException e) {
            return dn.toLowerCase();
        }
    }

    /** 代管屬性的值：DN → (屬性 → 值) */
    static class Store {
        final String name;
        final Map<String, Map<String, Attribute>> values = new ConcurrentHashMap<>();

        Store(String name) {
            this.name = name;
        }

        void set(String dn, Attribute a) {
            values.computeIfAbsent(key(dn), k -> new ConcurrentHashMap<>()).put(a.getName().toLowerCase(), a);
        }

        // 刪除：記成沒有值的屬性，查詢時連後端原有的值一起隱藏
        void remove(String dn, String attr) {
            values.computeIfAbsent(key(dn), k -> new ConcurrentHashMap<>()).put(attr.toLowerCase(), new Attribute(attr));
        }
    }

    static boolean success(int resultCode) {
        return resultCode == ResultCode.SUCCESS_INT_VALUE;
    }

    /** ProxyRequestHandler 是 final，以包裝方式攔截；未代管的請求原樣轉發 */
    static class StripHandler extends LDAPListenerRequestHandler {
        final ProxyRequestHandler template;
        final ProxyRequestHandler d;
        final Store store;

        StripHandler(ProxyRequestHandler template, ProxyRequestHandler delegate, Store store) {
            this.template = template;
            this.d = delegate;
            this.store = store;
        }

        @Override
        public LDAPListenerRequestHandler newInstance(LDAPListenerClientConnection c) throws LDAPException {
            // 查詢結果回給用戶端前套上代管的值：經代理寫入的值較新，覆蓋後端原有的值
            // （samba 匯入 seed 時以本機 ldb 寫入的 userParameters 仍留在後端）
            c.addSearchEntryTransformer((id, entry, controls) -> {
                Map<String, Attribute> m = store.values.get(key(entry.getDN()));
                if (m == null || m.isEmpty()) return new ObjectPair<>(entry, controls);
                List<Attribute> attrs = new ArrayList<>();
                for (Attribute a : entry.getAttributes())
                    if (!m.containsKey(a.getName().toLowerCase())) attrs.add(a);
                for (Attribute v : m.values())
                    if (v.hasValue()) attrs.add(v);
                return new ObjectPair<>(new SearchResultEntryProtocolOp(entry.getDN(), attrs), controls);
            });
            return new StripHandler(template, template.newInstance(c), store);
        }

        @Override
        public void closeInstance() {
            if (d != null) d.closeInstance();
        }

        @Override
        public LDAPMessage processAddRequest(int id, AddRequestProtocolOp r, List<Control> c) {
            List<Attribute> keep = new ArrayList<>();
            List<Attribute> held = new ArrayList<>();
            for (Attribute a : r.getAttributes()) (managed(a.getName()) ? held : keep).add(a);

            LDAPMessage resp = d.processAddRequest(id, new AddRequestProtocolOp(r.getDN(), keep), c);
            if (success(resp.getAddResponseProtocolOp().getResultCode())) {
                store.values.remove(key(r.getDN()));   // 新建立的物件：清掉同 DN 舊物件留下的值
                for (Attribute a : held) {
                    store.set(r.getDN(), a);
                    System.out.printf("[%s] add    %s : %s=%s%n", store.name, r.getDN(), a.getName(), a.getValue());
                }
            }
            return resp;
        }

        @Override
        public LDAPMessage processModifyRequest(int id, ModifyRequestProtocolOp r, List<Control> c) {
            List<Modification> keep = new ArrayList<>();
            List<Modification> held = new ArrayList<>();
            for (Modification m : r.getModifications()) (managed(m.getAttributeName()) ? held : keep).add(m);
            if (held.isEmpty()) return d.processModifyRequest(id, r, c);

            LDAPMessage resp = keep.isEmpty()   // 只改代管屬性：不送後端，視同成功（真 AD 會寫入）
                    ? new LDAPMessage(id, new ModifyResponseProtocolOp(ResultCode.SUCCESS_INT_VALUE, null, null, null), (List<Control>) null)
                    : d.processModifyRequest(id, new ModifyRequestProtocolOp(r.getDN(), keep), c);
            if (success(resp.getModifyResponseProtocolOp().getResultCode()))
                for (Modification m : held) {
                    if (m.getModificationType() == ModificationType.DELETE || !m.hasValue())
                        store.remove(r.getDN(), m.getAttributeName());
                    else
                        store.set(r.getDN(), m.getAttribute());
                    System.out.printf("[%s] modify %s : %s %s=%s%n", store.name, r.getDN(), m.getModificationType(),
                            m.getAttributeName(), m.getAttribute().getValue());
                }
            return resp;
        }

        @Override
        public LDAPMessage processDeleteRequest(int id, DeleteRequestProtocolOp r, List<Control> c) {
            LDAPMessage resp = d.processDeleteRequest(id, r, c);
            if (success(resp.getDeleteResponseProtocolOp().getResultCode()))
                store.values.remove(key(r.getDN()));
            return resp;
        }

        @Override
        public LDAPMessage processModifyDNRequest(int id, ModifyDNRequestProtocolOp r, List<Control> c) {
            LDAPMessage resp = d.processModifyDNRequest(id, r, c);
            if (success(resp.getModifyDNResponseProtocolOp().getResultCode())) {
                Map<String, Attribute> m = store.values.remove(key(r.getDN()));
                if (m != null) {   // 搬移/改名：代管的值跟著新 DN
                    String parent = r.getNewSuperiorDN();
                    if (parent == null) {
                        try {
                            parent = new DN(r.getDN()).getParentString();
                        } catch (LDAPException e) {
                            parent = "";
                        }
                    }
                    store.values.put(key(r.getNewRDN() + "," + parent), m);
                }
            }
            return resp;
        }

        @Override public LDAPMessage processBindRequest(int id, BindRequestProtocolOp r, List<Control> c) { return d.processBindRequest(id, r, c); }
        @Override public LDAPMessage processCompareRequest(int id, CompareRequestProtocolOp r, List<Control> c) { return d.processCompareRequest(id, r, c); }
        @Override public LDAPMessage processExtendedRequest(int id, ExtendedRequestProtocolOp r, List<Control> c) { return d.processExtendedRequest(id, r, c); }
        @Override public LDAPMessage processSearchRequest(int id, SearchRequestProtocolOp r, List<Control> c) { return d.processSearchRequest(id, r, c); }
        @Override public void processAbandonRequest(int id, AbandonRequestProtocolOp r, List<Control> c) { d.processAbandonRequest(id, r, c); }
        @Override public void processUnbindRequest(int id, UnbindRequestProtocolOp r, List<Control> c) { d.processUnbindRequest(id, r, c); }
    }
}

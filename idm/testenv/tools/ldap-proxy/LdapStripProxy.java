// 測試用 LDAPS 代理：讓 Samba 表現得像接受 userParameters 的真 AD
// Samba 不允許經 LDAP 寫入 userParameters（bugzilla 8077），202/205 新增帳號因此一律失敗
// 代理在 add / modify 時把這些屬性拿掉再轉給 Samba，值記在記憶體；查詢回傳時再補回去
// → 新增會成功，下一輪比對讀得到先前寫入的值，不會因屬性不見而被當成「有修改」
//   java -cp unboundid-ldapsdk.jar LdapStripProxy.java <keystore.p12> <密碼> <監聽埠=後端主機:埠> ...
// STRIP_ATTRS：要代管的屬性（逗號分隔，預設 userParameters）。代管的值只存在記憶體：
// 後端 AD 還原快照或重建時要一併重啟代理（docker compose rm -sf ldap-proxy）
//
// 密碼過濾 DLL 模擬（Samba 沒有 Windows 的 password filter）：
//   PWD_HOOK_PORT=636  PWD_HOOK_URL=http://127.0.0.1:3888/adws/  PWD_HOOK_BIND_DN=...  PWD_HOOK_BIND_PW=...
//   經該埠成功寫入 unicodePwd（新增帳號或改/重設密碼）後，與 adpwdfilter.dll 相同 POST
//   {"name":sAMAccountName,"password":新密碼} 給攔截服務；sAMAccountName 以 bind 帳號回查（cn 不一定等於 sAMAccountName）
//   多個埠各自對應不同攔截服務時改用 PWD_HOOKS（以 ; 分隔多組，每組 埠|URL|bind DN|bind 密碼）：
//   PWD_HOOKS=636|http://10.23.88.105:3888/adws/|CN=...|密碼;2636|http://10.23.88.106:3888/adws/|CN=...|密碼
import com.unboundid.ldap.listener.*;
import com.unboundid.ldap.protocol.*;
import com.unboundid.ldap.sdk.*;
import com.unboundid.util.ObjectPair;
import com.unboundid.util.ssl.*;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class LdapStripProxy {

    static final Set<String> STRIP = new HashSet<>();

    public static void main(String[] args) throws Exception {
        for (String a : System.getenv().getOrDefault("STRIP_ATTRS", "userParameters").split(","))
            if (!a.isBlank()) STRIP.add(a.trim().toLowerCase());

        SSLUtil serverSsl = new SSLUtil(new KeyStoreKeyManager(args[0], args[1].toCharArray(), "PKCS12", null), null);
        SSLUtil clientSsl = new SSLUtil(new TrustAllTrustManager());
        // 埠 → {URL, bind DN, bind 密碼}
        Map<String, String[]> hooks = new HashMap<>();
        if (System.getenv("PWD_HOOK_PORT") != null)
            hooks.put(System.getenv("PWD_HOOK_PORT").trim(), new String[] { System.getenv("PWD_HOOK_URL"),
                    System.getenv("PWD_HOOK_BIND_DN"), System.getenv("PWD_HOOK_BIND_PW") });
        for (String h : System.getenv().getOrDefault("PWD_HOOKS", "").split(";")) {
            String[] f = h.trim().split("\\|", 4);
            if (f.length == 4) hooks.put(f[0].trim(), new String[] { f[1].trim(), f[2].trim(), f[3] });
        }

        for (int i = 2; i < args.length; i++) {
            String[] p = args[i].split("[=:]");
            int port = Integer.parseInt(p[0]);
            ServerSet backend = new SingleServerSet(p[1], Integer.parseInt(p[2]), clientSsl.createSSLSocketFactory());
            Store store = new Store(p[1] + ":" + p[2]);   // 每個後端各自一份代管值
            String[] hook = hooks.get(p[0]);
            if (hook != null)
                store.hook = new PwdHook(store.name, backend, hook[0], hook[1], hook[2]);
            LDAPListenerConfig cfg = new LDAPListenerConfig(port,
                    new StripHandler(new ProxyRequestHandler(backend), null, store));
            cfg.setServerSocketFactory(serverSsl.createSSLServerSocketFactory());
            new LDAPListener(cfg).startListening();
            System.out.printf("listening :%d -> %s  strip=%s  pwd-hook=%s%n", port, store.name, STRIP,
                    store.hook == null ? "-" : store.hook.url);
        }
        Thread.currentThread().join();
    }

    /** 模擬 adpwdfilter.dll：密碼寫入成功後通知攔截服務（依序送出，不擋 LDAP 回應） */
    static class PwdHook {
        final String name;
        final ServerSet backend;
        final String url;
        final String bindDn;
        final String bindPw;
        final HttpClient http = HttpClient.newHttpClient();
        final ExecutorService queue = Executors.newSingleThreadExecutor();
        LDAPConnectionPool pool;

        PwdHook(String name, ServerSet backend, String url, String bindDn, String bindPw) {
            this.name = name;
            this.backend = backend;
            this.url = url;
            this.bindDn = bindDn;
            this.bindPw = bindPw;
        }

        synchronized LDAPConnectionPool pool() throws LDAPException {
            if (pool == null)   // 用到才連：代理啟動時後端 AD 可能還沒好
                pool = new LDAPConnectionPool(backend, new SimpleBindRequest(bindDn, bindPw), 1, 2);
            return pool;
        }

        void notify(String dn, byte[] unicodePwd) {
            queue.submit(() -> {
                try {
                    // unicodePwd = UTF-16LE 的 "密碼"（含前後雙引號）
                    String pw = new String(unicodePwd, StandardCharsets.UTF_16LE);
                    if (pw.length() >= 2 && pw.startsWith("\"") && pw.endsWith("\""))
                        pw = pw.substring(1, pw.length() - 1);
                    SearchResultEntry e = pool().getEntry(dn, "sAMAccountName");
                    String sam = e == null ? null : e.getAttributeValue("sAMAccountName");
                    if (sam == null) {
                        System.out.printf("[%s] pwd-hook %s : sAMAccountName not found%n", name, dn);
                        return;
                    }
                    // 與 DLL 相同：body 直接字串串接，不跳脫
                    String body = "{\"name\":\"" + sam + "\",\"password\":\"" + pw + "\"}";
                    HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(url))
                            .header("Content-type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build(),
                            HttpResponse.BodyHandlers.ofString());
                    System.out.printf("[%s] pwd-hook %s (%s) -> %d %s%n", name, sam, dn, r.statusCode(), r.body());
                } catch (Exception ex) {
                    System.out.printf("[%s] pwd-hook %s failed : %s%n", name, dn, ex);
                }
            });
        }
    }

    static boolean isPwd(String attr) {
        return "unicodepwd".equalsIgnoreCase(attr);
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
        PwdHook hook;   // 有設時：密碼寫入成功後通知攔截服務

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
                if (store.hook != null)   // 新增帳號時帶的密碼，DLL 一樣會收到通知
                    for (Attribute a : keep)
                        if (isPwd(a.getName()) && a.hasValue()) store.hook.notify(r.getDN(), a.getValueByteArray());
            }
            return resp;
        }

        @Override
        public LDAPMessage processModifyRequest(int id, ModifyRequestProtocolOp r, List<Control> c) {
            List<Modification> keep = new ArrayList<>();
            List<Modification> held = new ArrayList<>();
            for (Modification m : r.getModifications()) (managed(m.getAttributeName()) ? held : keep).add(m);

            // 新密碼：管理者重設為 REPLACE，使用者自行變更為 DELETE 舊 + ADD 新
            byte[] newPwd = null;
            for (Modification m : keep)
                if (isPwd(m.getAttributeName()) && m.getModificationType() != ModificationType.DELETE && m.hasValue())
                    newPwd = m.getValueByteArrays()[0];

            LDAPMessage resp;
            if (held.isEmpty())
                resp = d.processModifyRequest(id, r, c);
            else if (keep.isEmpty())   // 只改代管屬性：不送後端，視同成功（真 AD 會寫入）
                resp = new LDAPMessage(id, new ModifyResponseProtocolOp(ResultCode.SUCCESS_INT_VALUE, null, null, null), (List<Control>) null);
            else
                resp = d.processModifyRequest(id, new ModifyRequestProtocolOp(r.getDN(), keep), c);

            boolean ok = success(resp.getModifyResponseProtocolOp().getResultCode());
            if (ok && newPwd != null && store.hook != null)
                store.hook.notify(r.getDN(), newPwd);
            if (ok)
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
                // 搬移/改名：代管的值跟著新 DN；搬 OU 時底下的物件 DN 也一起變，要連子樹一起換
                String parent = r.getNewSuperiorDN();
                if (parent == null) {
                    try {
                        parent = new DN(r.getDN()).getParentString();
                    } catch (LDAPException e) {
                        parent = "";
                    }
                }
                String oldKey = key(r.getDN());
                String newKey = key(r.getNewRDN() + "," + parent);
                for (String k : new ArrayList<>(store.values.keySet())) {
                    String moved = k.equals(oldKey) ? newKey
                            : k.endsWith("," + oldKey) ? k.substring(0, k.length() - oldKey.length()) + newKey : null;
                    if (moved == null) continue;
                    Map<String, Attribute> m = store.values.remove(k);
                    if (m != null) store.values.put(moved, m);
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

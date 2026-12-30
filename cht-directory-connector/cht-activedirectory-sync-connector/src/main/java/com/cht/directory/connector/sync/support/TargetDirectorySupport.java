package com.cht.directory.connector.sync.support;

import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

import javax.net.SocketFactory;

import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.AutowireCapableBeanFactory;
import org.springframework.stereotype.Component;

import com.cht.directory.connector.security.FakeX509TrustManager;
import com.cht.directory.connector.service.ActiveDirectoryService;
import com.cht.directory.connector.service.objects.ModifyObject;
import com.cht.directory.connector.service.utils.DateTimeUtils;
import com.cht.directory.connector.sync.config.TargetLdapProperties;
import com.cht.directory.connector.type.AuditLogsCategoryType;
import com.cht.directory.domain.ConnectorSpaceAdPersonDetails;
import com.cht.directory.domain.ConnectorSpaceAdPersonMirrorPwd;
import com.unboundid.ldap.sdk.FailoverServerSet;
import com.unboundid.ldap.sdk.LDAPConnection;
import com.unboundid.ldap.sdk.LDAPConnectionOptions;
import com.unboundid.ldap.sdk.LDAPConnectionPool;
import com.unboundid.ldap.sdk.LDAPResult;
import com.unboundid.ldap.sdk.ModificationType;
import com.unboundid.ldap.sdk.SearchResultEntry;
import com.unboundid.ldap.sdk.SimpleBindRequest;
import com.unboundid.util.ssl.SSLUtil;

import lombok.extern.slf4j.Slf4j;

/**
 * 同步到另一台目標 AD (ADWS205X 匯整 AD、ADWS206X 鏡像 AD) 的共用元件：
 * 建立連線、建立 ActiveDirectoryService、帳號屬性比對、密碼變更判斷。
 */
@Component
@Slf4j
public class TargetDirectorySupport {

    // userAccountControl 中不是儲存值、而是 AD 依狀態計算的位元：鎖定 (LOCKOUT)、密碼已過期 (PASSWORD_EXPIRED)
    // 不納入比對，避免目標 AD 回傳時帶出而每次都判定為不同
    private static final int UAC_COMPUTED_BITS = 0x10 | 0x800000;

    // accountExpires 永不到期：AD 以 0 或 0x7FFFFFFFFFFFFFFF 表示 (新帳號預設為後者)
    public static final String AD_NEVER_EXPIRES = "9223372036854775807";

    // 來源 DB 中「永不到期」的時間：掃描時 0 或空值轉為 null，0x7FFFFFFFFFFFFFFF 則轉為這個極大的時間
    private static final long NEVER_EXPIRES_MILLIS = DateTimeUtils.msADtoTimestamp(AD_NEVER_EXPIRES).getTime();

    // 帳號比對需要讀取的屬性
    public static final String[] PERSON_ATTRIBUTES = new String[] { "cn", "pwdLastSet", "employeeID", "sn",
            "ou", "extensionAttribute1", "extensionAttribute2", "accountExpires", "userPrincipalName",
            "sAMAccountName", "title", "department", "extensionAttribute10", "extensionAttribute11",
            "extensionAttribute12", "extensionAttribute13", "extensionAttribute14", "extensionAttribute15",
            "displayName", "userAccountControl", "userParameters", "pager" };

    // 鏡像名稱會寫入 status_logs / event_logs 的 jobname 與 audit_logs 的 correlationid，限制可用字元
    // (小寫英數字與 -，同時也是設定檔 key 可用的字元)
    private static final Pattern MIRROR_NAME_PATTERN = Pattern.compile("[a-z0-9][a-z0-9-]{0,31}");

    @Autowired
    private AutowireCapableBeanFactory beanFactory;

    /** -mirror 參數轉為鏡像名稱：去空白、轉小寫，未指定回傳 null */
    public static String normalizeMirrorName(String name) {

        return StringUtils.lowerCase(StringUtils.trimToNull(name));
    }

    public static boolean isValidMirrorName(String name) {

        return null != name && MIRROR_NAME_PATTERN.matcher(name).matches();
    }

    /**
     * 密碼落地比對 (ADWS206X)：鏡像 AD 的密碼是否落後於主 AD (details)。
     * 鏡像 AD 尚未攔截到這個帳號的密碼時視為落後，由呼叫端再以密碼變更時間確認 ({@link #isPasswordChanged})。
     * 兩邊時間相同時以主 AD 為準。
     */
    public static boolean isMirrorPasswordBehind(ConnectorSpaceAdPersonDetails source,
            ConnectorSpaceAdPersonMirrorPwd landed) {

        if (StringUtils.isBlank(source.getUnicodepwd()) || null == source.getPwdlastset())
            return false;

        if (null == landed || StringUtils.isBlank(landed.getUnicodepwdHash()))
            return true;

        if (StringUtils.equalsIgnoreCase(source.getUnicodepwdHash(), landed.getUnicodepwdHash()))
            return false;

        return null == landed.getPwdlastset() || !landed.getPwdlastset().after(source.getPwdlastset());
    }

    /**
     * 密碼落地比對 (ADWS203X 內網回寫)：主 AD (details) 的密碼是否落後於鏡像 AD 上攔截到的密碼
     */
    public static boolean isSourcePasswordBehind(ConnectorSpaceAdPersonDetails source,
            ConnectorSpaceAdPersonMirrorPwd landed) {

        if (null == landed || StringUtils.isBlank(landed.getUnicodepwd())
                || StringUtils.isBlank(landed.getUnicodepwdHash()) || null == landed.getPwdlastset())
            return false;

        if (StringUtils.equalsIgnoreCase(source.getUnicodepwdHash(), landed.getUnicodepwdHash()))
            return false;

        return null == source.getPwdlastset() || landed.getPwdlastset().after(source.getPwdlastset());
    }

    /**
     * 建立目標 AD 連線池 (不註冊為 Spring bean，避免其他 job 啟動時連線)
     *
     * @param configPrefix 設定前綴，用於錯誤訊息
     */
    public LDAPConnectionPool createConnectionPool(TargetLdapProperties ldap, String configPrefix)
            throws Exception {

        if (StringUtils.isBlank(ldap.getHost()) || StringUtils.isBlank(ldap.getUsername()))
            throw new IllegalStateException(configPrefix + ".ldap.host / username is not configured");

        String[] hosts = Arrays.stream(ldap.getHost().split(","))
                .map(String::trim)
                .filter(StringUtils::isNotBlank)
                .toArray(String[]::new);
        int[] ports = new int[hosts.length];
        Arrays.fill(ports, ldap.getPort());

        LDAPConnectionOptions connectionOptions = new LDAPConnectionOptions();
        connectionOptions.setConnectTimeoutMillis(ldap.getConnectTimeoutMs());

        SocketFactory socketFactory = null;

        if (ldap.isSecure()) {

            SSLUtil sslUtil = new SSLUtil(new FakeX509TrustManager());
            socketFactory = sslUtil.createSSLSocketFactory();
        }

        // 不使用 RoundRobin，避免同一輪作業分散到不同 DC 而受 AD 複寫延遲影響
        FailoverServerSet serverSet = new FailoverServerSet(hosts, ports, socketFactory, connectionOptions);
        SimpleBindRequest bindRequest = new SimpleBindRequest(ldap.getUsername(), ldap.getPassword());

        LDAPConnectionPool connectionPool = new LDAPConnectionPool(serverSet, bindRequest, 1,
                Math.max(1, ldap.getPoolSize()));

        connectionPool.setRetryFailedOperationsDueToInvalidConnections(true);

        LDAPConnection connection = connectionPool.getConnection();
        log.info("Target LDAP hosts : {}, connected to : {}:{}", Arrays.toString(hosts),
                connection.getConnectedAddress(), connection.getConnectedPort());
        connectionPool.releaseConnection(connection);

        return connectionPool;
    }

    /**
     * 建立連到目標 AD 的 ActiveDirectoryService
     */
    public ActiveDirectoryService createActiveDirectoryService(LDAPConnectionPool connectionPool, String domaindn,
            String mofdn) {

        ActiveDirectoryService service = new ActiveDirectoryService(connectionPool, domaindn, mofdn);

        // 注入各台 AD 共用的 schema 設定 (objectclass / objectcategory) 與 auditLogsService
        beanFactory.autowireBean(service);

        log.info("Target ActiveDirectory domaindn : {}, mofdn : {}", domaindn, mofdn);

        return service;
    }

    /**
     * 帳號白名單屬性逐欄比對，回傳有差異的屬性名稱。
     * 比對規則需與實際寫入一致，否則會每次都判定為不同：
     * 寫入 = ActiveDirectoryService.modifyOrganizationPerson + {@link #modifyPersonExtras}
     * (後者補寫 modifyOrganizationPerson 不處理的「永不到期」與 sn 為空時的 sAMAccountName)
     *
     * @param expectedUpn 目標 AD 上應有的 userPrincipalName
     */
    public List<String> diffPersonAttributes(ConnectorSpaceAdPersonDetails source, SearchResultEntry target,
            String expectedUpn) {

        List<String> diffAttrs = new ArrayList<>();

        compare(diffAttrs, target, "employeeID", source.getEmployeeid(), false);

        // sn 為系統保護屬性，modify 不會寫入空值
        if (StringUtils.isNotEmpty(source.getSn()))
            compare(diffAttrs, target, "sn", source.getSn(), false);

        compare(diffAttrs, target, "ou", source.getOu(), false);
        compare(diffAttrs, target, "extensionAttribute1", source.getExtensionattribute1(), false);
        compare(diffAttrs, target, "extensionAttribute2", source.getExtensionattribute2(), false);

        // 來源永不到期時，目標也必須是永不到期 (否則目標 AD 帳號會比主 AD 先到期而無法登入)
        String actualExpires = StringUtils.trimToNull(target.getAttributeValue("accountExpires"));
        if (isNeverExpires(source.getAccountexpires())) {

            if (!isNeverExpires(actualExpires))
                diffAttrs.add("accountExpires");
        } else if (!StringUtils.equals(actualExpires, DateTimeUtils.timestamptoMsAD(source.getAccountexpires()))) {

            diffAttrs.add("accountExpires");
        }

        compare(diffAttrs, target, "userPrincipalName", expectedUpn, true);

        // sAMAccountName 是登入名稱，一律比對 (sn 為空時由 modifyPersonExtras 寫入)
        compare(diffAttrs, target, "sAMAccountName", source.getSamaccountname(), true);

        compare(diffAttrs, target, "title", source.getTitle(), false);
        compare(diffAttrs, target, "department", source.getDepartment(), false);
        compare(diffAttrs, target, "extensionAttribute10", source.getExtensionattribute10(), false);
        compare(diffAttrs, target, "extensionAttribute11", source.getExtensionattribute11(), false);
        compare(diffAttrs, target, "extensionAttribute12", source.getExtensionattribute12(), false);
        compare(diffAttrs, target, "extensionAttribute13", source.getExtensionattribute13(), false);
        compare(diffAttrs, target, "extensionAttribute14", source.getExtensionattribute14(), false);
        compare(diffAttrs, target, "extensionAttribute15", source.getExtensionattribute15(), false);
        compare(diffAttrs, target, "displayName", source.getDisplayname(), false);

        // userAccountControl 比對整個值 (停用、密碼永不過期等)，modify 會寫入整個值；排除 AD 計算出來的位元
        String actualUac = StringUtils.trimToNull(target.getAttributeValue("userAccountControl"));
        if (!StringUtils.isNumeric(actualUac)
                || (Integer.parseInt(actualUac) & ~UAC_COMPUTED_BITS)
                        != (source.getUseraccountcontrol() & ~UAC_COMPUTED_BITS))
            diffAttrs.add("userAccountControl");

        compare(diffAttrs, target, "userParameters", source.getUserparameters(), false);
        compare(diffAttrs, target, "pager", source.getPager(), false);

        return diffAttrs;
    }

    /**
     * 補寫 modifyOrganizationPerson 不處理的屬性 (該方法也用於 ADWS202X，不更動其行為)：
     * <ul>
     * <li>來源永不到期：寫入永不到期 (modifyOrganizationPerson 在來源為空時不寫 accountExpires；
     * 來源為 0x7FFFFFFFFFFFFFFF 轉成的時間時，轉回後會失去尾數而不是永不到期)</li>
     * <li>來源 sn 為空：寫入 sAMAccountName (modifyOrganizationPerson 只在 sn 有值時寫入)</li>
     * </ul>
     * 每次 modifyOrganizationPerson 之後都呼叫：一律寫入應有的值，不依修改前的目標狀態判斷
     *
     * @return 沒有需要補寫的屬性時回傳 null
     */
    public LDAPResult modifyPersonExtras(ActiveDirectoryService service, String dn,
            ConnectorSpaceAdPersonDetails source) throws Exception {

        List<ModifyObject.Modification> modifications = new ArrayList<>();

        if (isNeverExpires(source.getAccountexpires()))
            modifications.add(replace("accountExpires", AD_NEVER_EXPIRES));

        if (StringUtils.isEmpty(source.getSn()) && StringUtils.isNotBlank(source.getSamaccountname()))
            modifications.add(replace("sAMAccountName", source.getSamaccountname().trim()));

        if (modifications.isEmpty())
            return null;

        log.info("  Modify person <{}> extra attributes : {}", dn,
                modifications.stream().map(ModifyObject.Modification::getAttribute).toList());

        ModifyObject modifyObject = new ModifyObject();
        modifyObject.setAuditLogsCategoryType(AuditLogsCategoryType.UserManagement_UpdateUserAttribute);
        modifyObject.setModifications(modifications);
        modifyObject.setDn(dn);

        return service.modify(modifyObject);
    }

    private static ModifyObject.Modification replace(String attribute, String value) {

        ModifyObject.Modification modification = new ModifyObject.Modification();
        modification.setType(ModificationType.REPLACE_INT_VALUE);
        modification.setAttribute(attribute);
        modification.setValues(new String[] { value });
        return modification;
    }

    /**
     * 傳給 addOrganizationPerson / modifyOrganizationPerson 的 accountExpires：永不到期時傳 null
     * (新增時採 AD 預設的永不到期；修改時由 modifyPersonExtras 寫入)，避免極大時間轉回後失去尾數
     */
    public static Timestamp accountExpiresToWrite(Timestamp accountExpires) {

        return isNeverExpires(accountExpires) ? null : accountExpires;
    }

    /** 來源 (DB) 的到期時間是否為永不到期：null 或 0x7FFFFFFFFFFFFFFF 轉成的時間 */
    static boolean isNeverExpires(Timestamp accountExpires) {

        return null == accountExpires || accountExpires.getTime() >= NEVER_EXPIRES_MILLIS;
    }

    /** 目標 AD 的 accountExpires 是否為永不到期：不存在、0 或 0x7FFFFFFFFFFFFFFF */
    static boolean isNeverExpires(String accountExpires) {

        return null == accountExpires || StringUtils.equals(accountExpires, "0")
                || StringUtils.equals(accountExpires, AD_NEVER_EXPIRES);
    }

    /**
     * 單一屬性比對，空字串與屬性不存在視為相同
     */
    public void compare(List<String> diffAttrs, SearchResultEntry target, String attribute, String expected,
            boolean ignoreCase) {

        String expectedValue = StringUtils.trimToNull(expected);
        String actualValue = StringUtils.trimToNull(target.getAttributeValue(attribute));

        boolean equal = ignoreCase ? StringUtils.equalsIgnoreCase(expectedValue, actualValue)
                : StringUtils.equals(expectedValue, actualValue);

        if (!equal)
            diffAttrs.add(attribute);
    }

    /**
     * 來源 pwdlastset > 目標 AD pwdLastSet - 緩衝 即需覆寫密碼
     */
    public boolean isPasswordChanged(ConnectorSpaceAdPersonDetails source, SearchResultEntry target,
            int pwdBufferMinutes) {

        if (StringUtils.isBlank(source.getUnicodepwd()) || null == source.getPwdlastset())
            return false;

        // 目標 AD 沒有密碼變更時間 (或為 0：下次登入須變更密碼) 一律覆寫
        Timestamp targetPwdlastset = getPwdLastSet(target);
        if (null == targetPwdlastset)
            return true;

        long bufferMillis = pwdBufferMinutes * 60_000L;

        return source.getPwdlastset().getTime() > targetPwdlastset.getTime() - bufferMillis;
    }

    public Timestamp getPwdLastSet(SearchResultEntry target) {

        String pwdLastSet = target.getAttributeValue("pwdLastSet");

        if (StringUtils.isBlank(pwdLastSet) || StringUtils.equals(pwdLastSet, "0"))
            return null;

        return DateTimeUtils.msADtoTimestamp(pwdLastSet);
    }
}

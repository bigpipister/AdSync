package com.cht.directory.connector.sync.support;

import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import javax.net.SocketFactory;

import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.AutowireCapableBeanFactory;
import org.springframework.stereotype.Component;

import com.cht.directory.connector.security.FakeX509TrustManager;
import com.cht.directory.connector.service.ActiveDirectoryService;
import com.cht.directory.connector.service.utils.DateTimeUtils;
import com.cht.directory.connector.sync.config.TargetLdapProperties;
import com.cht.directory.domain.ConnectorSpaceAdPersonDetails;
import com.unboundid.ldap.sdk.FailoverServerSet;
import com.unboundid.ldap.sdk.LDAPConnection;
import com.unboundid.ldap.sdk.LDAPConnectionOptions;
import com.unboundid.ldap.sdk.LDAPConnectionPool;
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

    // userAccountControl ACCOUNTDISABLE bit
    private static final int UAC_ACCOUNTDISABLE = 0x2;

    // 帳號比對需要讀取的屬性
    public static final String[] PERSON_ATTRIBUTES = new String[] { "cn", "pwdLastSet", "employeeID", "sn",
            "ou", "extensionAttribute1", "extensionAttribute2", "accountExpires", "userPrincipalName",
            "sAMAccountName", "title", "department", "extensionAttribute10", "extensionAttribute11",
            "extensionAttribute12", "extensionAttribute13", "extensionAttribute14", "extensionAttribute15",
            "displayName", "userAccountControl", "userParameters", "pager" };

    @Autowired
    private AutowireCapableBeanFactory beanFactory;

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
     * 比對規則需與 ActiveDirectoryService.modifyOrganizationPerson 的寫入規則一致，否則會每次都判定為不同。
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

        // modify 不會清除 accountExpires，來源為空時不比對
        if (null != source.getAccountexpires()) {

            String actual = target.getAttributeValue("accountExpires");
            String expected = DateTimeUtils.timestamptoMsAD(source.getAccountexpires());
            if (!StringUtils.equals(StringUtils.trimToNull(actual), expected))
                diffAttrs.add("accountExpires");
        }

        compare(diffAttrs, target, "userPrincipalName", expectedUpn, true);

        // modify 只在 sn 有值時才寫入 sAMAccountName
        if (StringUtils.isNotEmpty(source.getSn()))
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

        // userAccountControl 只比對啟用/停用
        String actualUac = target.getAttributeValue("userAccountControl");
        boolean actualDisabled = StringUtils.isNumeric(actualUac)
                && (Integer.parseInt(actualUac) & UAC_ACCOUNTDISABLE) != 0;
        boolean expectedDisabled = (source.getUseraccountcontrol() & UAC_ACCOUNTDISABLE) != 0;
        if (actualDisabled != expectedDisabled)
            diffAttrs.add("userAccountControl");

        compare(diffAttrs, target, "userParameters", source.getUserparameters(), false);
        compare(diffAttrs, target, "pager", source.getPager(), false);

        return diffAttrs;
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

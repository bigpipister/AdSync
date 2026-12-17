package com.cht.directory.connector.sync.service;

import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import javax.net.SocketFactory;

import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.exception.ExceptionUtils;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.AutowireCapableBeanFactory;
import org.springframework.stereotype.Component;

import com.cht.directory.connector.security.FakeX509TrustManager;
import com.cht.directory.connector.security.KmsClientService;
import com.cht.directory.connector.security.utils.DataUtils;
import com.cht.directory.connector.service.ActiveDirectoryService;
import com.cht.directory.connector.service.EventLogsService;
import com.cht.directory.connector.service.StatusLogsService;
import com.cht.directory.connector.service.utils.DateTimeUtils;
import com.cht.directory.connector.sync.config.ServiceParameters;
import com.cht.directory.connector.sync.config.TransferProperties;
import com.cht.directory.domain.ConnectorSpaceAdPersonDetails;
import com.cht.directory.repository.ConnectorSpaceAdPersonDetailsRepository;
import com.cht.directory.repository.ConnectorSpaceAdPersonExternalDetailsRepository;
import com.unboundid.ldap.sdk.DN;
import com.unboundid.ldap.sdk.FailoverServerSet;
import com.unboundid.ldap.sdk.LDAPConnection;
import com.unboundid.ldap.sdk.LDAPConnectionOptions;
import com.unboundid.ldap.sdk.LDAPConnectionPool;
import com.unboundid.ldap.sdk.LDAPResult;
import com.unboundid.ldap.sdk.RDN;
import com.unboundid.ldap.sdk.ResultCode;
import com.unboundid.ldap.sdk.SearchResult;
import com.unboundid.ldap.sdk.SearchResultEntry;
import com.unboundid.ldap.sdk.SimpleBindRequest;
import com.unboundid.util.ssl.SSLUtil;

import lombok.extern.slf4j.Slf4j;

/**
 * ADWS205X 帳號匯整
 * <p>
 * 將來源資料表 (details / external_details) 的帳號同步到另一台匯整 AD 的 targetdn 底下 (不同步 group、ou)：
 * <ul>
 * <li>新增：來源有、匯整 AD 沒有</li>
 * <li>刪除：匯整 AD 有、來源 objectguid = -1</li>
 * <li>屬性：白名單屬性逐欄比對 (不比 memberOf)，有差異即修改</li>
 * <li>密碼：來源 pwdlastset > 匯整 AD pwdLastSet - 緩衝 即覆寫</li>
 * </ul>
 * 匯整 AD 的狀態不落地，每次執行時直接讀取到記憶體比對。
 * 匯整 AD 的連線只在此 job 執行時建立，不影響其他 job。
 */
@Component
@Slf4j
public class ActiveDirectoryTransferService {

    private static final String JOB_NAME = "trans";
    private static final String JOB_DESC = "匯整AD帳號";

    private static final String SOURCE_DETAILS = "details";
    private static final String SOURCE_EXTERNAL_DETAILS = "external_details";

    // 內網已標記刪除
    private static final String OBJECTGUID_DELETED = "-1";
    // 排除清單 (excludepersonfile)，不處理
    private static final String OBJECTGUID_EXCLUDED = "-2";

    // userAccountControl ACCOUNTDISABLE bit
    private static final int UAC_ACCOUNTDISABLE = 0x2;

    private static final String[] TARGET_PERSON_ATTRIBUTES = new String[] { "cn", "pwdLastSet",
            "employeeID", "sn", "ou", "extensionAttribute1", "extensionAttribute2", "accountExpires",
            "userPrincipalName", "sAMAccountName", "title", "department", "extensionAttribute10",
            "extensionAttribute11", "extensionAttribute12", "extensionAttribute13", "extensionAttribute14",
            "extensionAttribute15", "displayName", "userAccountControl", "userParameters", "pager" };

    @Autowired
    private ServiceParameters serviceParameters;

    @Autowired
    private TransferProperties transferProperties;

    @Autowired
    private KmsClientService kmsClientService;

    @Autowired
    private ConnectorSpaceAdPersonDetailsRepository connectorSpaceAdPersonDetailsRepository;

    @Autowired
    private ConnectorSpaceAdPersonExternalDetailsRepository connectorSpaceAdPersonExternalDetailsRepository;

    @Autowired
    private StatusLogsService statusLogsService;

    @Autowired
    private EventLogsService eventLogsService;

    @Autowired
    private AutowireCapableBeanFactory beanFactory;

    private String health = "Y";

    private record Matched(ConnectorSpaceAdPersonDetails source, SearchResultEntry target) {
    }

    public void executeTransfer() throws Exception {

        log.info("ServiceParameters : {}", serviceParameters);
        log.info("TransferProperties : {}", transferProperties);

        Boolean running = true;
        health = "Y";
        Date date = new Date();
        Timestamp startDateTime = new Timestamp(date.getTime());
        long startTime = System.currentTimeMillis(); // 取得開始時間 (毫秒)
        statusLogsService.record(JOB_NAME, serviceParameters.getBasedn(), JOB_DESC,
                startDateTime, running, health, 0);

        LDAPConnectionPool targetConnectionPool = null;

        try {
            eventLogsService.del(JOB_NAME, serviceParameters.getBasedn());

            if (!transferProperties.isEnabled()) {
                throw new IllegalStateException(
                        "activedirectory.service.transfer.enabled is not true, transfer is not executed");
            }

            // 匯整 AD 的 domain 結構需明確設定，不沿用主 AD 的值
            if (StringUtils.isBlank(transferProperties.getDomaindn())
                    || StringUtils.isBlank(transferProperties.getUpndomain())) {
                throw new IllegalStateException(
                        "activedirectory.service.transfer.domaindn / upndomain is not configured");
            }

            // 只在此 job 執行時建立匯整 AD 連線
            targetConnectionPool = createTargetConnectionPool();
            ActiveDirectoryService targetAdService = createTargetActiveDirectoryService(targetConnectionPool);

            syncOrganizationPerson(targetAdService);
        } catch (Exception ex) {

            recordError(null, ex);
        } finally {

            if (null != targetConnectionPool)
                targetConnectionPool.close();
        }

        running = false;
        long endTime = System.currentTimeMillis(); // 取得結束時間 (毫秒)
        long duration = (endTime - startTime) / 1000; // 轉換為秒數
        statusLogsService.record(JOB_NAME, serviceParameters.getBasedn(), JOB_DESC,
                startDateTime, running, health, duration);
    }

    public void syncOrganizationPerson(ActiveDirectoryService targetAdService) throws Exception {

        String targetdn = getTargetdn();
        String upndomain = getTargetUpndomain();

        // 1. 讀取匯整 AD targetdn 底下所有帳號 (key: cn 小寫)
        log.info("Begin find all person under {} from target ActiveDirectory ...", targetdn);

        SearchResult searchResult = targetAdService.searchOrganizationPerson(targetdn, null,
                TARGET_PERSON_ATTRIBUTES);

        Map<String, SearchResultEntry> targetMap = new HashMap<>();
        for (SearchResultEntry entry : searchResult.getSearchEntries()) {

            String cn = entry.getAttributeValue("cn");
            if (StringUtils.isNotBlank(cn))
                targetMap.put(cn.toLowerCase(), entry);
        }
        log.info("Target ActiveDirectory person size: {}", targetMap.size());

        // 2. 讀取來源資料
        List<ConnectorSpaceAdPersonDetails> sourceList = loadSourcePersons();
        log.info("Source person size: {}", sourceList.size());

        // 3. 比對
        List<ConnectorSpaceAdPersonDetails> addList = new ArrayList<>();
        List<Matched> deleteList = new ArrayList<>();
        List<Matched> modifyList = new ArrayList<>();
        List<Matched> pwdList = new ArrayList<>();

        for (ConnectorSpaceAdPersonDetails source : sourceList) {

            if (StringUtils.isBlank(source.getCn())
                    || StringUtils.equals(source.getObjectguid(), OBJECTGUID_EXCLUDED))
                continue;

            SearchResultEntry target = targetMap.get(source.getCn().toLowerCase());

            // 來源已標記刪除
            if (StringUtils.equals(source.getObjectguid(), OBJECTGUID_DELETED)) {

                if (null != target)
                    deleteList.add(new Matched(source, target));
                continue;
            }

            // 匯整 AD 尚無此帳號
            if (null == target) {

                if (canAdd(source))
                    addList.add(source);
                continue;
            }

            try {
                List<String> diffAttrs = diffAttributes(source, target, upndomain);
                if (!diffAttrs.isEmpty()) {

                    log.info("Person <{}> attributes changed : {}", target.getDN(), diffAttrs);
                    modifyList.add(new Matched(source, target));
                }

                if (isPasswordChanged(source, target))
                    pwdList.add(new Matched(source, target));
            } catch (Exception ex) {

                recordError(target.getDN(), ex);
            }
        }

        log.info("Person to be added: {}, modified: {}, password changed: {}, deleted: {}",
                addList.size(), modifyList.size(), pwdList.size(), deleteList.size());

        // 4. 執行
        addPersons(targetAdService, addList, targetdn, upndomain);
        modifyPersons(targetAdService, modifyList, upndomain);
        changePasswords(targetAdService, pwdList);
        deletePersons(targetAdService, deleteList);
    }

    /**
     * 讀取來源資料，external_details 轉成 ConnectorSpaceAdPersonDetails 統一處理 (兩者欄位相同)
     */
    private List<ConnectorSpaceAdPersonDetails> loadSourcePersons() {

        String source = getSource();
        String placeholder = serviceParameters.getPlaceholder();

        log.info("Load source persons from {} (placeholder: {})", source, placeholder);

        List<ConnectorSpaceAdPersonDetails> sourceList = new ArrayList<>();

        if (StringUtils.equalsIgnoreCase(source, SOURCE_EXTERNAL_DETAILS)) {

            connectorSpaceAdPersonExternalDetailsRepository.findAllByPlaceholder(placeholder)
                    .forEach(external -> {
                        ConnectorSpaceAdPersonDetails details = new ConnectorSpaceAdPersonDetails();
                        BeanUtils.copyProperties(external, details);
                        sourceList.add(details);
                    });
        } else if (StringUtils.equalsIgnoreCase(source, SOURCE_DETAILS)) {

            sourceList.addAll(connectorSpaceAdPersonDetailsRepository.findAllByPlaceholder(placeholder));
        } else {

            throw new IllegalArgumentException("Unknown activedirectory.service.transfer.source : " + source);
        }

        // 有指定 basedn 時，只處理該 basedn 底下的帳號
        String basedn = serviceParameters.getBasedn();
        if (StringUtils.isNotBlank(basedn))
            sourceList.removeIf(details -> !StringUtils.endsWithIgnoreCase(details.getDn(), basedn));

        return sourceList;
    }

    private boolean canAdd(ConnectorSpaceAdPersonDetails source) {

        // 沒有密碼不新增，等有密碼再建立
        if (StringUtils.isBlank(source.getUnicodepwd())) {

            log.debug("Bypass adding person <{}> : password is blank", source.getCn());
            return false;
        }

        // 外網來源比照 ADWS202X，只新增要同步到外網的帳號 (extensionattribute1 = 1)
        if (StringUtils.equalsIgnoreCase(getSource(), SOURCE_EXTERNAL_DETAILS)
                && !StringUtils.equals(source.getExtensionattribute1(), "1")) {

            log.debug("Bypass adding person <{}> : extensionattribute1 is not 1", source.getCn());
            return false;
        }

        return true;
    }

    /**
     * 白名單屬性逐欄比對，回傳有差異的屬性名稱。
     * 比對規則需與 ActiveDirectoryService.modifyOrganizationPerson 的寫入規則一致，否則會每次都判定為不同。
     */
    private List<String> diffAttributes(ConnectorSpaceAdPersonDetails source, SearchResultEntry target,
            String upndomain) {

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

        compare(diffAttrs, target, "userPrincipalName", source.getCn() + upndomain, true);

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

    private void compare(List<String> diffAttrs, SearchResultEntry target, String attribute, String expected,
            boolean ignoreCase) {

        // 空字串與屬性不存在視為相同
        String expectedValue = StringUtils.trimToNull(expected);
        String actualValue = StringUtils.trimToNull(target.getAttributeValue(attribute));

        boolean equal = ignoreCase ? StringUtils.equalsIgnoreCase(expectedValue, actualValue)
                : StringUtils.equals(expectedValue, actualValue);

        if (!equal)
            diffAttrs.add(attribute);
    }

    private boolean isPasswordChanged(ConnectorSpaceAdPersonDetails source, SearchResultEntry target) {

        if (StringUtils.isBlank(source.getUnicodepwd()) || null == source.getPwdlastset())
            return false;

        // 匯整 AD 沒有密碼變更時間 (或為 0：下次登入須變更密碼) 一律覆寫
        Timestamp targetPwdlastset = getTargetPwdlastset(target);
        if (null == targetPwdlastset)
            return true;

        long bufferMillis = transferProperties.getPwdBufferMinutes() * 60_000L;

        return source.getPwdlastset().getTime() > targetPwdlastset.getTime() - bufferMillis;
    }

    private Timestamp getTargetPwdlastset(SearchResultEntry target) {

        String pwdLastSet = target.getAttributeValue("pwdLastSet");

        if (StringUtils.isBlank(pwdLastSet) || StringUtils.equals(pwdLastSet, "0"))
            return null;

        return DateTimeUtils.msADtoTimestamp(pwdLastSet);
    }

    private void addPersons(ActiveDirectoryService targetAdService, List<ConnectorSpaceAdPersonDetails> addList,
            String targetdn, String upndomain) {

        for (ConnectorSpaceAdPersonDetails source : addList) {

            String dn = null;

            try {
                dn = new DN(new RDN("CN", source.getCn()), new DN(targetdn)).toString();

                log.info("(Dryrun : {}) Add person <{}>", serviceParameters.isDryrun(), dn);

                if (serviceParameters.isDryrun())
                    continue;

                // pwd filter 攔截到的其實是 sAMAccountName
                byte[] unicodePwd = kmsClientService.decrypt(source.getSamaccountname(), source.getUnicodepwd());

                LDAPResult result = targetAdService.addOrganizationPerson(dn, source.getCn(),
                        source.getEmployeeid(), source.getSn(), source.getOu(), source.getExtensionattribute1(),
                        source.getExtensionattribute2(), source.getAccountexpires(), source.getCn() + upndomain,
                        source.getSamaccountname(), source.getTitle(), source.getDepartment(),
                        source.getExtensionattribute10(), source.getExtensionattribute11(),
                        source.getExtensionattribute12(), source.getExtensionattribute13(),
                        source.getExtensionattribute14(), source.getExtensionattribute15(),
                        source.getDisplayname(), unicodePwd, source.getUseraccountcontrol(),
                        source.getUserparameters(), source.getPager());

                checkResult(dn, "add", result);
            } catch (Exception ex) {

                recordError(dn, ex);
            }
        }
    }

    private void modifyPersons(ActiveDirectoryService targetAdService, List<Matched> modifyList,
            String upndomain) {

        for (Matched matched : modifyList) {

            ConnectorSpaceAdPersonDetails source = matched.source();
            String dn = matched.target().getDN();

            try {
                log.info("(Dryrun : {}) Modify person <{}>", serviceParameters.isDryrun(), dn);

                if (serviceParameters.isDryrun())
                    continue;

                LDAPResult result = targetAdService.modifyOrganizationPerson(dn, source.getCn(),
                        source.getEmployeeid(), source.getSn(), source.getOu(), source.getExtensionattribute1(),
                        source.getExtensionattribute2(), source.getAccountexpires(), source.getCn() + upndomain,
                        source.getSamaccountname(), source.getTitle(), source.getDepartment(),
                        source.getExtensionattribute10(), source.getExtensionattribute11(),
                        source.getExtensionattribute12(), source.getExtensionattribute13(),
                        source.getExtensionattribute14(), source.getExtensionattribute15(),
                        source.getDisplayname(), source.getUseraccountcontrol(), source.getUserparameters(),
                        source.getPager());

                checkResult(dn, "modify", result);
            } catch (Exception ex) {

                recordError(dn, ex);
            }
        }
    }

    private void changePasswords(ActiveDirectoryService targetAdService, List<Matched> pwdList) {

        for (Matched matched : pwdList) {

            ConnectorSpaceAdPersonDetails source = matched.source();
            String dn = matched.target().getDN();
            Timestamp targetPwdlastset = getTargetPwdlastset(matched.target());

            try {
                log.info("(Dryrun : {}) Change password <{}> source pwdlastset ({}), target pwdlastset ({})",
                        serviceParameters.isDryrun(), dn, source.getPwdlastset(), targetPwdlastset);

                if (serviceParameters.isDryrun())
                    continue;

                // pwd filter 攔截到的其實是 sAMAccountName
                byte[] unicodePwd = kmsClientService.decrypt(source.getSamaccountname(), source.getUnicodepwd());

                LDAPResult result = targetAdService.changeUserPassword(dn, unicodePwd,
                        source.getUnicodepwdHash(), source.getPwdlastset(), targetPwdlastset);
                checkResult(dn, "change password", result);

                result = targetAdService.unlockOrganizationPerson(dn);
                checkResult(dn, "unlock", result);
            } catch (Exception ex) {

                recordError(dn, ex);
            }
        }
    }

    private void deletePersons(ActiveDirectoryService targetAdService, List<Matched> deleteList) {

        if (deleteList.isEmpty())
            return;

        if (!serviceParameters.isRemoveAduserEnabled()) {

            log.info("activedirectory.service.removeuser.enabled is false, bypass deleting {} person(s)",
                    deleteList.size());
            return;
        }

        // 超過上限整批不刪，避免來源資料異常時誤刪
        if (deleteList.size() >= serviceParameters.getRemoveAduserMaxlimit()) {

            String message = "Person to be deleted (" + deleteList.size() + ") is over max limit ("
                    + serviceParameters.getRemoveAduserMaxlimit() + "), bypass deleting";
            log.warn(message);
            recordEvent(message);
            return;
        }

        for (Matched matched : deleteList) {

            String dn = matched.target().getDN();

            try {
                log.info("(Dryrun : {}) Delete person <{}>", serviceParameters.isDryrun(), dn);

                if (serviceParameters.isDryrun())
                    continue;

                LDAPResult result = targetAdService.removeOrganizationPerson(dn);
                checkResult(dn, "delete", result);
            } catch (Exception ex) {

                recordError(dn, ex);
            }
        }
    }

    private void checkResult(String dn, String action, LDAPResult result) {

        log.info("{} <{}> result = {}", action, dn, result);

        if (null == result || !ResultCode.SUCCESS.equals(result.getResultCode())) {

            String message = "dn: " + dn + "\n" + action + " failed : " + result;
            log.error(message);
            recordEvent(message);
        }
    }

    private void recordError(String dn, Exception ex) {

        String stackTrace = ExceptionUtils.getStackTrace(ex);
        if (null != dn)
            stackTrace = "dn: " + dn + "\n" + stackTrace;
        // 排除非 UTF-8 合法字元（尤其是 0x00 null byte）
        stackTrace = stackTrace.replace("\u0000", "").replaceAll("[\\p{Cntrl}&&[^\r\n\t]]", "");
        log.error("{}", stackTrace);
        recordEvent(stackTrace);
    }

    /**
     * 寫入 event_logs 並將 health 設為 N，寫入失敗不影響後續處理
     */
    private void recordEvent(String message) {

        health = "N";

        try {
            eventLogsService.record(JOB_NAME, serviceParameters.getBasedn(), message, DataUtils.hash(message));
        } catch (Exception ex) {

            log.error("record event log failed : {}", ExceptionUtils.getStackTrace(ex));
        }
    }

    /**
     * 建立匯整 AD 連線 (不註冊為 Spring bean，避免其他 job 啟動時連線)
     */
    private LDAPConnectionPool createTargetConnectionPool() throws Exception {

        TransferProperties.Ldap ldap = transferProperties.getLdap();

        if (StringUtils.isBlank(ldap.getHost()) || StringUtils.isBlank(ldap.getUsername()))
            throw new IllegalStateException(
                    "activedirectory.service.transfer.ldap.host / username is not configured");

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

    private ActiveDirectoryService createTargetActiveDirectoryService(LDAPConnectionPool connectionPool) {

        // 匯整 AD 不一定有 OU=MOF，mofdn 未設定時以整個匯整 AD domain 為 UPN 重複檢查範圍
        String domaindn = transferProperties.getDomaindn().trim();
        String mofdn = StringUtils.defaultIfBlank(transferProperties.getMofdn(), domaindn).trim();

        ActiveDirectoryService service = new ActiveDirectoryService(connectionPool, domaindn, mofdn);

        // 注入各台 AD 共用的 schema 設定 (objectclass / objectcategory) 與 auditLogsService
        beanFactory.autowireBean(service);

        log.info("Target ActiveDirectory domaindn : {}, mofdn : {}", domaindn, mofdn);

        return service;
    }

    private String getSource() {

        if (StringUtils.isNotBlank(transferProperties.getSource()))
            return transferProperties.getSource().trim();

        return StringUtils.equalsIgnoreCase(serviceParameters.getPlaceholder(), "external")
                ? SOURCE_EXTERNAL_DETAILS
                : SOURCE_DETAILS;
    }

    /**
     * 帳號放置位置：activedirectory.service.targetdn，可用 -targetdn 覆蓋
     */
    private String getTargetdn() {

        return serviceParameters.getTargetdn();
    }

    private String getTargetUpndomain() {

        return transferProperties.getUpndomain().trim();
    }
}

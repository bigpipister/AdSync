package com.cht.directory.connector.sync.service;

import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.exception.ExceptionUtils;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.cht.directory.connector.security.KmsClientService;
import com.cht.directory.connector.security.utils.DataUtils;
import com.cht.directory.connector.service.ActiveDirectoryService;
import com.cht.directory.connector.service.EventLogsService;
import com.cht.directory.connector.service.StatusLogsService;
import com.cht.directory.connector.sync.config.ServiceParameters;
import com.cht.directory.connector.sync.config.TransferProperties;
import com.cht.directory.connector.sync.support.TargetDirectorySupport;
import com.cht.directory.domain.ConnectorSpaceAdPersonDetails;
import com.cht.directory.repository.ConnectorSpaceAdPersonDetailsRepository;
import com.cht.directory.repository.ConnectorSpaceAdPersonExternalDetailsRepository;
import com.unboundid.ldap.sdk.DN;
import com.unboundid.ldap.sdk.LDAPConnectionPool;
import com.unboundid.ldap.sdk.LDAPResult;
import com.unboundid.ldap.sdk.RDN;
import com.unboundid.ldap.sdk.ResultCode;
import com.unboundid.ldap.sdk.SearchResult;
import com.unboundid.ldap.sdk.SearchResultEntry;

import lombok.extern.slf4j.Slf4j;

/**
 * ADWS205X 帳號匯整
 * <p>
 * 將來源資料表 (details / external_details) 的帳號同步到另一台匯整 AD 的 transfer.mofdn 底下 (不同步 group、ou)：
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
    private TargetDirectorySupport targetDirectorySupport;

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
                    || StringUtils.isBlank(transferProperties.getMofdn())
                    || StringUtils.isBlank(transferProperties.getUpndomain())) {
                throw new IllegalStateException(
                        "activedirectory.service.transfer.domaindn / mofdn / upndomain is not configured");
            }

            // 只在此 job 執行時建立匯整 AD 連線
            targetConnectionPool = targetDirectorySupport.createConnectionPool(transferProperties.getLdap(),
                    "activedirectory.service.transfer");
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

        String mofdn = getTargetMofdn();
        String upndomain = getTargetUpndomain();

        // 1. 讀取匯整 AD mofdn 底下所有帳號 (key: cn 小寫)
        log.info("Begin find all person under {} from target ActiveDirectory ...", mofdn);

        SearchResult searchResult = targetAdService.searchOrganizationPerson(mofdn, null,
                TargetDirectorySupport.PERSON_ATTRIBUTES);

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
                List<String> diffAttrs = targetDirectorySupport.diffPersonAttributes(source, target,
                        source.getCn() + upndomain);
                if (!diffAttrs.isEmpty()) {

                    log.info("Person <{}> attributes changed : {}", target.getDN(), diffAttrs);
                    modifyList.add(new Matched(source, target));
                }

                if (targetDirectorySupport.isPasswordChanged(source, target,
                        transferProperties.getPwdBufferMinutes()))
                    pwdList.add(new Matched(source, target));
            } catch (Exception ex) {

                recordError(target.getDN(), ex);
            }
        }

        log.info("Person to be added: {}, modified: {}, password changed: {}, deleted: {}",
                addList.size(), modifyList.size(), pwdList.size(), deleteList.size());

        // 4. 執行
        addPersons(targetAdService, addList, mofdn, upndomain);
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

    private void addPersons(ActiveDirectoryService targetAdService, List<ConnectorSpaceAdPersonDetails> addList,
            String mofdn, String upndomain) {

        for (ConnectorSpaceAdPersonDetails source : addList) {

            String dn = null;

            try {
                dn = new DN(new RDN("CN", source.getCn()), new DN(mofdn)).toString();

                log.info("(Dryrun : {}) Add person <{}>", serviceParameters.isDryrun(), dn);

                if (serviceParameters.isDryrun())
                    continue;

                // pwd filter 攔截到的其實是 sAMAccountName
                byte[] unicodePwd = kmsClientService.decrypt(source.getSamaccountname(), source.getUnicodepwd());

                LDAPResult result = targetAdService.addOrganizationPerson(dn, source.getCn(),
                        source.getEmployeeid(), source.getSn(), source.getOu(), source.getExtensionattribute1(),
                        source.getExtensionattribute2(), TargetDirectorySupport.accountExpiresToWrite(source.getAccountexpires()),
                        source.getCn() + upndomain,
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
                        source.getExtensionattribute2(), TargetDirectorySupport.accountExpiresToWrite(source.getAccountexpires()),
                        source.getCn() + upndomain,
                        source.getSamaccountname(), source.getTitle(), source.getDepartment(),
                        source.getExtensionattribute10(), source.getExtensionattribute11(),
                        source.getExtensionattribute12(), source.getExtensionattribute13(),
                        source.getExtensionattribute14(), source.getExtensionattribute15(),
                        source.getDisplayname(), source.getUseraccountcontrol(), source.getUserparameters(),
                        source.getPager());

                checkResult(dn, "modify", result);

                if (ResultCode.SUCCESS.equals(result.getResultCode())) {

                    result = targetDirectorySupport.modifyPersonExtras(targetAdService, dn, source);
                    if (null != result)
                        checkResult(dn, "modify extras", result);
                }
            } catch (Exception ex) {

                recordError(dn, ex);
            }
        }
    }

    private void changePasswords(ActiveDirectoryService targetAdService, List<Matched> pwdList) {

        for (Matched matched : pwdList) {

            ConnectorSpaceAdPersonDetails source = matched.source();
            String dn = matched.target().getDN();
            Timestamp targetPwdlastset = targetDirectorySupport.getPwdLastSet(matched.target());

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

            // 新增帳號衝突時，訊息已含衝突帳號位置
            String message = null != result && ResultCode.ENTRY_ALREADY_EXISTS.equals(result.getResultCode())
                    && StringUtils.isNotBlank(result.getDiagnosticMessage())
                            ? result.getDiagnosticMessage()
                            : "dn: " + dn + "\n" + action + " failed : " + result;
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

    private ActiveDirectoryService createTargetActiveDirectoryService(LDAPConnectionPool connectionPool) {

        String domaindn = transferProperties.getDomaindn().trim();

        return targetDirectorySupport.createActiveDirectoryService(connectionPool, domaindn, getTargetMofdn());
    }

    private String getSource() {

        if (StringUtils.isNotBlank(transferProperties.getSource()))
            return transferProperties.getSource().trim();

        return StringUtils.equalsIgnoreCase(serviceParameters.getPlaceholder(), "external")
                ? SOURCE_EXTERNAL_DETAILS
                : SOURCE_DETAILS;
    }

    /**
     * 匯整 AD 的帳號範圍：讀取比對、新增位置、刪除、UPN 重複檢查都在此範圍
     */
    private String getTargetMofdn() {

        return transferProperties.getMofdn().trim();
    }

    private String getTargetUpndomain() {

        return transferProperties.getUpndomain().trim();
    }
}

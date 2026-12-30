package com.cht.directory.connector.sync.service;

import com.cht.directory.connector.security.KmsClientService;
import com.cht.directory.connector.security.utils.DataUtils;
import com.cht.directory.connector.service.ActiveDirectoryService;
import com.cht.directory.connector.service.EventLogsService;
import com.cht.directory.connector.service.StatusLogsService;
import com.cht.directory.connector.sync.config.ServiceParameters;
import com.cht.directory.domain.ConnectorSpaceAdPersonDetails;
import com.cht.directory.domain.ConnectorSpaceAdPersonExternalDetails;
import com.cht.directory.connector.sync.support.TargetDirectorySupport;
import com.cht.directory.domain.ConnectorSpaceAdPersonMirrorPwd;
import com.cht.directory.repository.ConnectorSpaceAdPersonDetailsRepository;
import com.cht.directory.repository.ConnectorSpaceAdPersonExternalDetailsRepository;
import com.cht.directory.repository.ConnectorSpaceAdPersonMirrorPwdRepository;
import com.unboundid.ldap.sdk.LDAPResult;
import com.unboundid.ldap.sdk.SearchResultEntry;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.exception.ExceptionUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.util.ObjectUtils;

import java.sql.Timestamp;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Slf4j
@Component
public class ActivedirectoryPwdService {

    @Autowired
    private ServiceParameters serviceParameters;

    @Autowired
    private ActiveDirectoryService activeDirectoryService;

    @Autowired
    private KmsClientService kmsClientService;

    @Autowired
    private ConnectorSpaceAdPersonExternalDetailsRepository connectorSpaceAdPersonExternalDetailsRepository;

    @Autowired
    private ConnectorSpaceAdPersonDetailsRepository connectorSpaceAdPersonDetailsRepository;

    @Autowired
    private ConnectorSpaceAdPersonMirrorPwdRepository connectorSpaceAdPersonMirrorPwdRepository;

    @Autowired
    private TargetDirectorySupport targetDirectorySupport;

    @Autowired
    private StatusLogsService statusLogsService;

    @Autowired
    private EventLogsService eventLogsService;

    private String health = "Y";

    public void savePassWordChange() throws Exception {

        log.info("ServiceParameters : {}", serviceParameters);

        boolean external = StringUtils.equalsIgnoreCase("external", serviceParameters.getPlaceholder());

        // 內網帶 -mirror <名稱>：把該鏡像 AD 上攔截到的密碼回寫主 AD，作業名稱帶鏡像名稱 (各台分開記錄)
        String mirrorName = external ? null
                : TargetDirectorySupport.normalizeMirrorName(serviceParameters.getMirror());
        boolean writeback = TargetDirectorySupport.isValidMirrorName(mirrorName);
        String jobName = writeback ? "pwd-" + mirrorName : "pwd";
        String jobDesc = writeback ? "回寫AD密碼(" + mirrorName + ")" : "同步AD密碼";

        Boolean running = true;
        health = "Y";
        Date date = new Date();
        Timestamp startDateTime = new Timestamp(date.getTime());
        long startTime = System.currentTimeMillis(); // 取得開始時間 (毫秒)
        statusLogsService.record(jobName, serviceParameters.getBasedn(), jobDesc,
                startDateTime, running, health, 0);

        try {
            eventLogsService.del(jobName, serviceParameters.getBasedn());

            // 外網
            if (external) {

                performExternalPasswordChange();
            } else if (null != mirrorName) {

                if (!writeback)
                    throw new IllegalStateException("-mirror <" + mirrorName
                            + "> is invalid, only letters, digits and '-' are allowed (max 32)");

                performMirrorPasswordWriteback(mirrorName, jobName);
            }

            // HE: exception log 測試
            //throw new Exception("ActivedirectoryPwdService excpeiton test");
        } catch (Exception ex) {

            String stackTrace = ExceptionUtils.getStackTrace(ex);
            // 排除非 UTF-8 合法字元（尤其是 0x00 null byte）
            stackTrace = stackTrace.replace("\u0000", "").replaceAll("[\\p{Cntrl}&&[^\r\n\t]]", "");
            log.error("{}", stackTrace);
            eventLogsService.record(jobName, serviceParameters.getBasedn(), stackTrace, DataUtils.hash(stackTrace));
            health = "N";
        }

        running = false;
        long endTime = System.currentTimeMillis(); // 取得結束時間 (毫秒)
        long duration = (endTime - startTime) / 1000; // 轉換為秒數
        statusLogsService.record(jobName, serviceParameters.getBasedn(), jobDesc,
                startDateTime, running, health, duration);
    }

    /**
     * 內網密碼回寫：使用者在鏡像 AD (ex: PC 加入的網域) 上改的密碼寫回主 AD。
     * <p>
     * 鏡像 AD 上攔截到的密碼記在 connector_space_ad_person_mirror_pwd，details 的密碼代表主 AD，以 hash 比對：
     * 不同且鏡像 AD 的較新才回寫。回寫後主 AD 的 interceptor 會把 details 更新成同一組密碼，
     * 兩邊 hash 相同即停止；details 更新後也會照原流程同步到外網。
     * (反方向：details 較新，由 ADWS206X 寫入鏡像 AD)
     */
    private void performMirrorPasswordWriteback(String mirrorName, String jobName) throws Exception {

        String placeholder = serviceParameters.getPlaceholder();
        String basedn = serviceParameters.getBasedn();

        List<ConnectorSpaceAdPersonMirrorPwd> landedPwds = connectorSpaceAdPersonMirrorPwdRepository
                .findAllByMirror(mirrorName);
        log.info("Mirror <{}> landed password size: {}", mirrorName, landedPwds.size());

        if (landedPwds.isEmpty())
            return;

        // 主 AD 的帳號 (key: sAMAccountName 小寫)
        Map<String, ConnectorSpaceAdPersonDetails> persons = new HashMap<>();
        for (ConnectorSpaceAdPersonDetails details : connectorSpaceAdPersonDetailsRepository
                .findAllByPlaceholder(placeholder)) {
            if (StringUtils.isNotBlank(details.getSamaccountname()))
                persons.put(details.getSamaccountname().toLowerCase(), details);
        }

        int chgCount = 0;

        for (ConnectorSpaceAdPersonMirrorPwd landed : landedPwds) {

            ConnectorSpaceAdPersonDetails details = persons
                    .get(StringUtils.lowerCase(landed.getSamaccountname()));

            // 主 AD 沒有此帳號、已標記刪除 (-1)、排除清單 (-2)、不在本次範圍內：不處理
            if (null == details || StringUtils.equalsAny(details.getObjectguid(), "-1", "-2")
                    || (StringUtils.isNotBlank(basedn) && !StringUtils.endsWithIgnoreCase(details.getDn(), basedn)))
                continue;

            if (!TargetDirectorySupport.isSourcePasswordBehind(details, landed))
                continue;

            String dn = details.getDn();

            try {
                SearchResultEntry entry = activeDirectoryService.getEntry(dn, "pwdLastSet");

                if (null == entry) {

                    log.warn("user <{}> is not existed in ad, bypass password writeback", dn);
                    continue;
                }

                // 主 AD 的密碼已比鏡像 AD 攔截到的新 (剛回寫完或主 AD 上剛改過，interceptor 尚未更新 details)：不回寫，
                // 也避免主 AD 的 interceptor 異常時每輪重寫
                Timestamp adPwdlastset = targetDirectorySupport.getPwdLastSet(entry);
                if (null != adPwdlastset && !landed.getPwdlastset().after(adPwdlastset)) {

                    log.info("user <{}> ad password ({}) is newer than mirror password ({}), bypass", dn,
                            adPwdlastset, landed.getPwdlastset());
                    continue;
                }

                chgCount += 1;
                log.info("(Dryrun : {}) user <{}> mirror <{}> password ({}) is updated, write back ad password ({})",
                        serviceParameters.isDryrun(), dn, mirrorName, landed.getPwdlastset(), adPwdlastset);

                if (!serviceParameters.isDryrun()) {

                    // pwd filter 攔載到的其實是 samAccountName
                    byte[] unicodePwd = kmsClientService.decrypt(landed.getSamaccountname(),
                            landed.getUnicodepwd());

                    LDAPResult result = activeDirectoryService.changeUserPassword(dn, unicodePwd,
                            landed.getUnicodepwdHash(), landed.getPwdlastset(), adPwdlastset);

                    log.info("result = {}", result);

                    result = activeDirectoryService.unlockOrganizationPerson(dn);

                    log.info("result = {}", result);
                }
            } catch (Exception ex) {

                String stackTrace = ExceptionUtils.getStackTrace(ex);
                stackTrace = "dn: " + dn + "\n" + stackTrace;
                // 排除非 UTF-8 合法字元（尤其是 0x00 null byte）
                stackTrace = stackTrace.replace("\u0000", "").replaceAll("[\\p{Cntrl}&&[^\r\n\t]]", "");
                log.error("{}", stackTrace);
                eventLogsService.record(jobName, basedn, stackTrace, DataUtils.hash(stackTrace));
                health = "N";
            }
        }

        log.info("Mirror <{}> password writeback size: {}", mirrorName, chgCount);
    }

    /**
     * 外網密碼變更 (中心/五區)
     *
     * @throws Exception
     */
    private void performExternalPasswordChange() throws Exception {

        // 只對指定basedn下的檢查密碼不相等，來源端objectguid不得為-1且變更時間需大於目的端
        List<Object[]> chgPassList = connectorSpaceAdPersonExternalDetailsRepository
                .findAllPersonDetailsWhenPwdChanged(serviceParameters.getBasedn());

        // log.info("External password change list size: {}", chgPassList.size());
        int chgCount = 0;
        for (Object[] entrys : chgPassList) {

            ConnectorSpaceAdPersonExternalDetails connectorSpaceAdPersonExternalDetails = (ConnectorSpaceAdPersonExternalDetails) entrys[0];
            ConnectorSpaceAdPersonDetails connectorSpaceAdPersonDetails = (ConnectorSpaceAdPersonDetails) entrys[1];

            try {
                if (StringUtils.isNotBlank(connectorSpaceAdPersonExternalDetails.getUnicodepwd())) {

                    chgCount += 1;
                    log.info(
                            "(Dryrun : {}) user <{}> inner password ({}) is updated, change ad password ({}) to <{}>",
                            serviceParameters.isDryrun(),
                            connectorSpaceAdPersonExternalDetails.getDn(),
                            connectorSpaceAdPersonExternalDetails.getPwdlastset(),
                            connectorSpaceAdPersonDetails.getPwdlastset(),
                            connectorSpaceAdPersonExternalDetails.getUnicodepwd());

                    if (!serviceParameters.isDryrun()) {

//                        byte[] unicodePwd = kmsClientService.decrypt(connectorSpaceAdPersonSyncDetails.getCn(),
//                                connectorSpaceAdPersonSyncDetails.getUnicodepwd());
                        // pwd filter攔載到的其實是 samAccountName
                        byte[] unicodePwd = kmsClientService.decrypt(connectorSpaceAdPersonExternalDetails.getSamaccountname(),
                                connectorSpaceAdPersonExternalDetails.getUnicodepwd());

                        LDAPResult result = activeDirectoryService.changeUserPassword(
                                connectorSpaceAdPersonExternalDetails.getDn(), unicodePwd,
                                connectorSpaceAdPersonExternalDetails.getUnicodepwdHash(),
                                connectorSpaceAdPersonExternalDetails.getPwdlastset(),
                                connectorSpaceAdPersonDetails.getPwdlastset());

                        log.info("result = {}", result);

                        result = activeDirectoryService
                                .unlockOrganizationPerson(connectorSpaceAdPersonExternalDetails.getDn());

                        log.info("result = {}", result);
                    }
                }

                // 內外網都必須要有密碼變更時間才能進行後續處理
//                if (!ObjectUtils.isEmpty(connectorSpaceAdPersonExternalDetails.getPwdlastset())
//                        && !ObjectUtils.isEmpty(connectorSpaceAdPersonDetails.getPwdlastset())) {
//
//                    // 有可能在同步失效的時候使用者會直接改外網密碼，所以先不以內網密碼強制覆蓋
//                    if (connectorSpaceAdPersonExternalDetails.getPwdlastset()
//                            .after(connectorSpaceAdPersonDetails.getPwdlastset())) {
//                        chgCount += 1;
//                        log.info(
//                                "(Dryrun : {}) user <{}> inner password ({}) is updated, change ad password ({}) to <{}>",
//                                serviceParameters.isDryrun(),
//                                connectorSpaceAdPersonExternalDetails.getDn(),
//                                connectorSpaceAdPersonExternalDetails.getPwdlastset(),
//                                connectorSpaceAdPersonDetails.getPwdlastset(),
//                                connectorSpaceAdPersonExternalDetails.getUnicodepwd());
//
//                        if (!serviceParameters.isDryrun()) {
//
////                        byte[] unicodePwd = kmsClientService.decrypt(connectorSpaceAdPersonSyncDetails.getCn(),
////                                connectorSpaceAdPersonSyncDetails.getUnicodepwd());
//                            // pwd filter攔載到的其實是 samAccountName
//                            byte[] unicodePwd = kmsClientService.decrypt(connectorSpaceAdPersonExternalDetails.getSamaccountname(),
//                                    connectorSpaceAdPersonExternalDetails.getUnicodepwd());
//
//                            LDAPResult result = activeDirectoryService.changeUserPassword(
//                                    connectorSpaceAdPersonExternalDetails.getDn(), unicodePwd,
//                                    connectorSpaceAdPersonExternalDetails.getUnicodepwdHash(),
//                                    connectorSpaceAdPersonExternalDetails.getPwdlastset(),
//                                    connectorSpaceAdPersonDetails.getPwdlastset());
//
//                            log.info("result = {}", result);
//
//                            result = activeDirectoryService
//                                    .unlockOrganizationPerson(connectorSpaceAdPersonExternalDetails.getDn());
//
//                            log.info("result = {}", result);
//                        }
//                    }
//                } else {
//
//                    log.warn(
//                            "(Dryrun : {}) user <{}> edirectory password is updated, but password is blank <{}>",
//                            serviceParameters.isDryrun(), connectorSpaceAdPersonExternalDetails.getDn(),
//                            connectorSpaceAdPersonDetails.getUnicodepwd());
//                }
            } catch (Exception ex) {

                String stackTrace = ExceptionUtils.getStackTrace(ex);
                stackTrace = "dn: " + connectorSpaceAdPersonExternalDetails.getDn() + "\n" + stackTrace;
                // 排除非 UTF-8 合法字元（尤其是 0x00 null byte）
                stackTrace = stackTrace.replace("\u0000", "").replaceAll("[\\p{Cntrl}&&[^\r\n\t]]", "");
                log.error("{}", stackTrace);
                eventLogsService.record("pwd", serviceParameters.getBasedn(), stackTrace, DataUtils.hash(stackTrace));
                health = "N";
            }
        }
        log.info("External password change list size: {}", chgCount);
    }

    // sample
//    public void changeEdirUserPassword() throws Exception {
//
//        // 解密
//        byte[] unicodePwd = kmsClientService.decrypt("NA00299", "");
//
//        // 轉換 unicode password to utf-8 password
//        // DataUtils.fromQuoteUnicode(unicodePwd);
//
//        edirectoryService.changeUserPassword("CN=NA00299,OU=A030600,OU=A03,OU=A05ROOT,O=MOF",
//                "1qaz@WSX", "", null, null);
//    }

    // sample
    public void changeAdUserPassword() throws Exception {

        // 解密
        // byte[] unicodePwd = kmsClientService.decrypt("NA00299", "");

        // DB unicodePwd 欄位內解密後已經是 QuoteUnicode 形式，故不需做轉換的動作。
        // 以下僅為測試用
        String password = "!QAZ2wsx3edc";
        byte[] unicodePwd = DataUtils.toQuoteUnicode(password);

        activeDirectoryService.changeUserPassword(
                "CN=testtest,OU=B011A00,OU=B01,OU=B01ROOT,OU=MOF,DC=intbca,DC=gov,DC=tw", unicodePwd,
                "", null, null);
    }

}

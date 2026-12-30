package com.cht.directory.connector.sync.service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.exception.ExceptionUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import com.cht.directory.connector.security.KmsClientService;
import com.cht.directory.connector.security.utils.DataUtils;
import com.cht.directory.connector.service.ActiveDirectoryService;
import com.cht.directory.connector.service.EventLogsService;
import com.cht.directory.connector.service.StatusLogsService;
import com.cht.directory.connector.sync.config.MirrorProperties;
import com.cht.directory.connector.sync.config.ServiceParameters;
import com.cht.directory.connector.sync.support.TargetDirectorySupport;
import com.cht.directory.domain.ConnectorSpaceAdGroupDetails;
import com.cht.directory.domain.ConnectorSpaceAdOrganizationalUnitDetails;
import com.cht.directory.domain.ConnectorSpaceAdPersonDetails;
import com.cht.directory.domain.ConnectorSpaceAdPersonMirrorPwd;
import com.cht.directory.repository.ConnectorSpaceAdGroupDetailsRepository;
import com.cht.directory.repository.ConnectorSpaceAdOrganizationalUnitDetailsRepository;
import com.cht.directory.repository.ConnectorSpaceAdPersonDetailsRepository;
import com.cht.directory.repository.ConnectorSpaceAdPersonMirrorPwdRepository;
import com.unboundid.ldap.sdk.DN;
import com.unboundid.ldap.sdk.LDAPConnectionPool;
import com.unboundid.ldap.sdk.LDAPResult;
import com.unboundid.ldap.sdk.RDN;
import com.unboundid.ldap.sdk.ResultCode;
import com.unboundid.ldap.sdk.SearchResultEntry;

import lombok.extern.slf4j.Slf4j;

/**
 * ADWS206X 鏡像 AD 同步
 * <p>
 * 以目前 placeholder 的 details 資料表 (即主 AD 經 ADWS201X 掃描後的狀態，含 interceptor 寫回的密碼) 為來源，
 * 將 OU、群組、帳號、群組成員、密碼同步到另一台鏡像 AD，使鏡像 AD 的 MOF 範圍與主 AD 一致。
 * <ul>
 * <li>不套用 ADWS202X 的業務規則，來源有什麼就同步什麼</li>
 * <li>可設定多台鏡像 AD (activedirectory.service.mirrors.&lt;名稱&gt;)，以 -mirror &lt;名稱&gt; 指定，一次執行同步一台</li>
 * <li>鏡像 AD 與主 AD domain 不同時，DN 由 activedirectory.service.domaindn 轉為該鏡像的 domaindn，
 * UPN 後綴由 activedirectory.service.upndomain 轉為該鏡像的 upndomain</li>
 * <li>比對鍵：OU 以 DN、群組與帳號以 cn (cn 在 domain 內唯一，可處理跨 OU 搬移)</li>
 * <li>鏡像 AD 的狀態不落地，每次執行時直接讀取到記憶體比對</li>
 * <li>鏡像 AD 的連線只在此 job 執行時建立，不影響其他 job</li>
 * </ul>
 * 處理順序：OU (新增/搬移/修改) → 群組、帳號 (新增/搬移/修改/密碼) → 群組成員 → 刪除 (帳號 → 群組 → OU，需啟用 remove)
 */
@Component
@Slf4j
public class ActiveDirectoryMirrorService {

    // 作業名稱：實際寫入 status_logs / event_logs 時帶鏡像名稱 (mirror-<名稱>、鏡像AD同步(<名稱>))，各台分開記錄
    private static final String JOB_NAME = "mirror";
    private static final String JOB_DESC = "鏡像AD同步";
    // 鏡像設定位置：activedirectory.service.mirrors.<名稱>
    private static final String CONFIG_PREFIX = "activedirectory.service.mirrors";

    // 已標記刪除
    private static final String OBJECTGUID_DELETED = "-1";
    // 排除清單 (excludepersonfile)，不處理
    private static final String OBJECTGUID_EXCLUDED = "-2";

    private static final String[] OU_ATTRIBUTES = new String[] { "ou", "displayName" };

    private static final String[] GROUP_ATTRIBUTES = new String[] { "cn", "displayName", "groupType",
            "extensionAttribute10", "extensionAttribute11", "extensionAttribute12", "extensionAttribute13",
            "extensionAttribute14", "extensionAttribute15" };

    private static final String[] MEMBER_ATTRIBUTES = new String[] { "cn", "memberOf" };

    // 主 AD 的 domain 結構 (轉換來源)
    @Value("${activedirectory.service.domaindn}")
    private String sourceDomaindn;

    @Value("${activedirectory.service.mofdn:}")
    private String sourceMofdn;

    @Value("${activedirectory.service.upndomain:}")
    private String sourceUpndomain;

    // 特定 group 不塞 member (與 ADWS201X 相同設定)，鏡像時不處理這些群組的成員
    @Value("${activedirectory.service.excludegroupfile:}")
    private String excludeGroupFile;

    @Autowired
    private ServiceParameters serviceParameters;

    // 執行當下才從設定讀取 activedirectory.service.mirrors.<名稱>
    // (不做成啟動時就綁定的 bean：mirrors 區塊留空或寫錯時不影響其他 job)
    @Autowired
    private Environment environment;

    @Autowired
    private KmsClientService kmsClientService;

    @Autowired
    private ConnectorSpaceAdOrganizationalUnitDetailsRepository connectorSpaceAdOrganizationalUnitDetailsRepository;

    @Autowired
    private ConnectorSpaceAdGroupDetailsRepository connectorSpaceAdGroupDetailsRepository;

    @Autowired
    private ConnectorSpaceAdPersonDetailsRepository connectorSpaceAdPersonDetailsRepository;

    @Autowired
    private ConnectorSpaceAdPersonMirrorPwdRepository connectorSpaceAdPersonMirrorPwdRepository;

    @Autowired
    private StatusLogsService statusLogsService;

    @Autowired
    private EventLogsService eventLogsService;

    @Autowired
    private TargetDirectorySupport targetDirectorySupport;

    private String health = "Y";

    // 每次執行時計算
    // 本次同步的鏡像名稱 (-mirror，必填)
    private String mirrorName;
    private String jobName = JOB_NAME;
    private String jobDesc = JOB_DESC;
    private String configPrefix = CONFIG_PREFIX;
    private MirrorProperties mirrorProperties;
    private DN sourceDomain;
    private DN mirrorDomain;
    private DN mirrorMofdn;
    private DN mirrorScope;
    private String mirrorUpndomain;
    private Set<String> excludeGroups;

    private record SourceOu(ConnectorSpaceAdOrganizationalUnitDetails details, DN mirrorDn) {
    }

    private record SourceGroup(ConnectorSpaceAdGroupDetails details, DN mirrorDn) {
    }

    private record SourcePerson(ConnectorSpaceAdPersonDetails details, DN mirrorDn) {
    }

    /**
     * 來源資料：scope 內要同步的物件，與整個 placeholder 仍存在的物件 (刪除判斷用，避免跨區搬移時被誤刪)
     */
    private static class Source {

        final List<SourceOu> ous = new ArrayList<>();
        final List<SourceGroup> groups = new ArrayList<>();
        final List<SourcePerson> persons = new ArrayList<>();

        // 整個 placeholder 仍存在的 OU (鏡像 DN)、群組 cn、帳號 cn (含排除清單)
        final Set<DN> allOuDns = new HashSet<>();
        final Set<String> allGroupCns = new HashSet<>();
        final Set<String> allPersonCns = new HashSet<>();

        // 排除清單內的帳號 cn，完全不處理
        final Set<String> excludedPersonCns = new HashSet<>();
    }

    public void executeMirror() throws Exception {

        log.info("ServiceParameters : {}", serviceParameters);

        // 先決定作業名稱，設定有誤時錯誤才會記在這台鏡像自己的 status_logs / event_logs
        resolveJobName();

        Boolean running = true;
        health = "Y";
        Date date = new Date();
        Timestamp startDateTime = new Timestamp(date.getTime());
        long startTime = System.currentTimeMillis(); // 取得開始時間 (毫秒)
        statusLogsService.record(jobName, serviceParameters.getBasedn(), jobDesc, startDateTime, running,
                health, 0);

        LDAPConnectionPool mirrorConnectionPool = null;

        try {
            eventLogsService.del(jobName, serviceParameters.getBasedn());

            initialize();

            // 只在此 job 執行時建立鏡像 AD 連線
            mirrorConnectionPool = targetDirectorySupport.createConnectionPool(mirrorProperties.getLdap(),
                    configPrefix);
            ActiveDirectoryService mirrorAdService = targetDirectorySupport
                    .createActiveDirectoryService(mirrorConnectionPool, mirrorDomain.toString(),
                            mirrorMofdn.toString());

            // 這台鏡像 AD 的異動在 audit_logs.correlationid 記鏡像名稱 (檢測信依此分開統計)
            mirrorAdService.setCorrelationId(mirrorName);

            // MOF 根 OU 需事先在鏡像 AD 建好
            if (null == mirrorAdService.getEntry(mirrorMofdn.toString()))
                throw new IllegalStateException("Mirror mofdn <" + mirrorMofdn + "> is not existed in mirror AD");

            Source source = loadSource();
            log.info("Source in scope - ou: {}, group: {}, person: {}, excluded person: {}", source.ous.size(),
                    source.groups.size(), source.persons.size(), source.excludedPersonCns.size());

            syncOrganizationUnits(mirrorAdService, source);
            syncGroups(mirrorAdService, source);
            syncPersons(mirrorAdService, source);
            syncMembers(mirrorAdService, source);
            removeObjects(mirrorAdService, source);
        } catch (Exception ex) {

            recordError(null, ex);
        } finally {

            if (null != mirrorConnectionPool)
                mirrorConnectionPool.close();
        }

        running = false;
        long endTime = System.currentTimeMillis(); // 取得結束時間 (毫秒)
        long duration = (endTime - startTime) / 1000; // 轉換為秒數
        statusLogsService.record(jobName, serviceParameters.getBasedn(), jobDesc, startDateTime, running,
                health, duration);
    }

    /**
     * 依 -mirror 決定作業名稱與設定位置：mirror-<名稱> / activedirectory.service.mirrors.<名稱>
     */
    private void resolveJobName() {

        mirrorName = TargetDirectorySupport.normalizeMirrorName(serviceParameters.getMirror());
        mirrorProperties = null;

        if (TargetDirectorySupport.isValidMirrorName(mirrorName)) {

            jobName = JOB_NAME + "-" + mirrorName;
            jobDesc = JOB_DESC + "(" + mirrorName + ")";
            configPrefix = CONFIG_PREFIX + "." + mirrorName;
        } else {

            // 未指定或名稱不合法時不拿來組作業名稱，錯誤記在 mirror 底下
            jobName = JOB_NAME;
            jobDesc = JOB_DESC;
            configPrefix = CONFIG_PREFIX;
        }
    }

    /**
     * 檢查設定並計算主 AD 與鏡像 AD 的 domain 結構
     */
    private void initialize() throws Exception {

        if (null == mirrorName)
            throw new IllegalStateException("-mirror <name> is required, name of " + CONFIG_PREFIX + ".<name>");

        if (!TargetDirectorySupport.isValidMirrorName(mirrorName))
            throw new IllegalStateException("-mirror <" + mirrorName
                    + "> is invalid, only letters, digits and '-' are allowed (max 32)");

        mirrorProperties = Binder.get(environment).bind(configPrefix, Bindable.of(MirrorProperties.class))
                .orElse(null);

        if (null == mirrorProperties)
            throw new IllegalStateException(configPrefix + " is not configured");

        log.info("Mirror : {}, MirrorProperties : {}", mirrorName, mirrorProperties);

        if (!mirrorProperties.isEnabled())
            throw new IllegalStateException(configPrefix + ".enabled is not true, mirror is not executed");

        // 鏡像 AD 的 domain 結構需明確設定，不沿用主 AD 的值
        if (StringUtils.isBlank(mirrorProperties.getDomaindn())
                || StringUtils.isBlank(mirrorProperties.getUpndomain()))
            throw new IllegalStateException(configPrefix + ".domaindn / upndomain is not configured");

        sourceDomain = new DN(sourceDomaindn.trim());
        mirrorDomain = new DN(mirrorProperties.getDomaindn().trim());
        mirrorUpndomain = mirrorProperties.getUpndomain().trim();

        // 主 AD 的 MOF 範圍，未設定時為整個主 AD domain
        DN sourceMof = StringUtils.isBlank(sourceMofdn) ? sourceDomain : new DN(sourceMofdn.trim());

        // 鏡像 AD 的 MOF 範圍，未設定時由主 AD mofdn 轉換 domain 得到
        mirrorMofdn = StringUtils.isNotBlank(mirrorProperties.getMofdn())
                ? new DN(mirrorProperties.getMofdn().trim())
                : toMirrorDn(sourceMof);

        if (null == mirrorMofdn || !mirrorMofdn.isDescendantOf(mirrorDomain, true))
            throw new IllegalStateException("Mirror mofdn <" + mirrorMofdn + "> is not under mirror domaindn <"
                    + mirrorDomain + ">");

        // 本次同步範圍：-basedn，未指定則為主 AD MOF 範圍
        DN sourceScope = StringUtils.isNotBlank(serviceParameters.getBasedn())
                ? new DN(serviceParameters.getBasedn().trim())
                : sourceMof;

        mirrorScope = toMirrorDn(sourceScope);

        if (null == mirrorScope || !mirrorScope.isDescendantOf(mirrorMofdn, true))
            throw new IllegalStateException("Scope <" + sourceScope + "> (mirror: " + mirrorScope
                    + ") is not under mirror mofdn <" + mirrorMofdn + ">");

        excludeGroups = loadExcludeGroups();

        log.info("Source domaindn : {}, upndomain : {}", sourceDomain, sourceUpndomain);
        log.info("Mirror domaindn : {}, mofdn : {}, upndomain : {}, scope : {}", mirrorDomain, mirrorMofdn,
                mirrorUpndomain, mirrorScope);
        log.info("Exclude group list : {}", excludeGroups);
    }

    private Set<String> loadExcludeGroups() throws Exception {

        Set<String> groups = new HashSet<>();

        if (StringUtils.isNotBlank(excludeGroupFile)) {

            Path file = Path.of(excludeGroupFile);
            if (Files.exists(file)) {

                for (String line : Files.readAllLines(file)) {
                    if (StringUtils.isNotBlank(line))
                        groups.add(line.trim().toLowerCase());
                }
            }
        }

        return groups;
    }

    // ------------------------------------------------------------------------
    // 來源資料
    // ------------------------------------------------------------------------

    private Source loadSource() {

        String placeholder = serviceParameters.getPlaceholder();
        log.info("Load source from details (placeholder: {})", placeholder);

        Source source = new Source();

        for (ConnectorSpaceAdOrganizationalUnitDetails details : connectorSpaceAdOrganizationalUnitDetailsRepository
                .findAllByPlaceholder(placeholder)) {

            if (StringUtils.equals(details.getObjectguid(), OBJECTGUID_DELETED))
                continue;

            DN mirrorDn = toMirrorDn(details.getDn());
            if (null == mirrorDn)
                continue;

            source.allOuDns.add(mirrorDn);

            if (mirrorDn.isDescendantOf(mirrorScope, true))
                source.ous.add(new SourceOu(details, mirrorDn));
        }

        for (ConnectorSpaceAdGroupDetails details : connectorSpaceAdGroupDetailsRepository
                .findAllByPlaceholder(placeholder)) {

            if (StringUtils.equals(details.getObjectguid(), OBJECTGUID_DELETED) || StringUtils.isBlank(details.getCn()))
                continue;

            DN mirrorDn = toMirrorDn(details.getDn());
            if (null == mirrorDn)
                continue;

            source.allGroupCns.add(details.getCn().toLowerCase());

            if (mirrorDn.isDescendantOf(mirrorScope, false))
                source.groups.add(new SourceGroup(details, mirrorDn));
        }

        for (ConnectorSpaceAdPersonDetails details : connectorSpaceAdPersonDetailsRepository
                .findAllByPlaceholder(placeholder)) {

            if (StringUtils.equals(details.getObjectguid(), OBJECTGUID_DELETED) || StringUtils.isBlank(details.getCn()))
                continue;

            String cn = details.getCn().toLowerCase();
            source.allPersonCns.add(cn);

            if (StringUtils.equals(details.getObjectguid(), OBJECTGUID_EXCLUDED)) {

                source.excludedPersonCns.add(cn);
                continue;
            }

            DN mirrorDn = toMirrorDn(details.getDn());
            if (null == mirrorDn)
                continue;

            if (mirrorDn.isDescendantOf(mirrorScope, false))
                source.persons.add(new SourcePerson(details, mirrorDn));
        }

        // 排除清單內的帳號不同步
        source.persons.removeIf(person -> source.excludedPersonCns.contains(person.details().getCn().toLowerCase()));

        return source;
    }

    // ------------------------------------------------------------------------
    // OU
    // ------------------------------------------------------------------------

    private void syncOrganizationUnits(ActiveDirectoryService mirrorAdService, Source source) throws Exception {

        Map<DN, SearchResultEntry> targetOus = readOrganizationUnits(mirrorAdService);
        log.info("Mirror ActiveDirectory ou size: {}", targetOus.size());

        // 上層先處理
        List<SourceOu> ous = new ArrayList<>(source.ous);
        ous.sort(Comparator.comparingInt(ou -> ou.mirrorDn().getRDNs().length));

        for (SourceOu sourceOu : ous) {

            DN mirrorDn = sourceOu.mirrorDn();

            // MOF 根 OU 需事先建立，不處理
            if (mirrorDn.equals(mirrorMofdn))
                continue;

            try {
                SearchResultEntry target = targetOus.get(mirrorDn);

                if (null == target) {

                    // 鏡像 AD 上有同名、但來源已不存在的 OU：視為來源搬移，以 modifyDN 搬移 (保留底下物件)
                    SearchResultEntry movable = findMovableOrganizationUnit(targetOus, source, mirrorDn);

                    if (null != movable) {

                        moveOrganizationUnit(mirrorAdService, movable.getDN(), mirrorDn);

                        // 搬移會連帶改變底下 OU 的 DN，重新讀取
                        if (!serviceParameters.isDryrun()) {
                            targetOus = readOrganizationUnits(mirrorAdService);
                            target = targetOus.get(mirrorDn);
                        }
                    } else {

                        addOrganizationUnit(mirrorAdService, sourceOu);
                        continue;
                    }
                }

                if (null != target && !equalsValue(target.getAttributeValue("displayName"),
                        sourceOu.details().getDisplayname())) {

                    String dn = target.getDN();
                    log.info("(Dryrun : {}) Modify ou <{}>", serviceParameters.isDryrun(), dn);

                    if (!serviceParameters.isDryrun())
                        checkResult(dn, "modify ou",
                                mirrorAdService.modifyOrganizationUnit(dn, sourceOu.details().getDisplayname()));
                }
            } catch (Exception ex) {

                recordError(mirrorDn.toString(), ex);
            }
        }
    }

    private Map<DN, SearchResultEntry> readOrganizationUnits(ActiveDirectoryService mirrorAdService)
            throws Exception {

        Map<DN, SearchResultEntry> targetOus = new HashMap<>();

        for (SearchResultEntry entry : mirrorAdService
                .searchOrganizationUnit(mirrorMofdn.toString(), null, OU_ATTRIBUTES).getSearchEntries())
            targetOus.put(entry.getParsedDN(), entry);

        return targetOus;
    }

    /**
     * 找出鏡像 AD 上與 mirrorDn 同名、在同步範圍內、但來源已不存在的 OU，只有唯一一個時才回傳
     */
    private SearchResultEntry findMovableOrganizationUnit(Map<DN, SearchResultEntry> targetOus, Source source,
            DN mirrorDn) {

        String ou = rdnValue(mirrorDn);
        SearchResultEntry found = null;

        for (Map.Entry<DN, SearchResultEntry> entry : targetOus.entrySet()) {

            DN dn = entry.getKey();

            if (!dn.isDescendantOf(mirrorScope, false) || source.allOuDns.contains(dn)
                    || !StringUtils.equalsIgnoreCase(rdnValue(dn), ou))
                continue;

            // 不可搬到自己底下
            if (mirrorDn.isDescendantOf(dn, false))
                continue;

            if (null != found) {

                log.info("More than one movable ou named <{}>, create new ou <{}> instead", ou, mirrorDn);
                return null;
            }

            found = entry.getValue();
        }

        return found;
    }

    private void moveOrganizationUnit(ActiveDirectoryService mirrorAdService, String oldDn, DN mirrorDn)
            throws Exception {

        log.info("(Dryrun : {}) Move ou <{}> to <{}>", serviceParameters.isDryrun(), oldDn, mirrorDn);

        if (serviceParameters.isDryrun())
            return;

        LDAPResult result = mirrorAdService.changeOrganizationUnit(oldDn, mirrorDn.getRDNString(),
                mirrorDn.getParentString());
        checkResult(oldDn, "move ou", result);
    }

    private void addOrganizationUnit(ActiveDirectoryService mirrorAdService, SourceOu sourceOu) throws Exception {

        String dn = sourceOu.mirrorDn().toString();
        log.info("(Dryrun : {}) Add ou <{}>", serviceParameters.isDryrun(), dn);

        if (serviceParameters.isDryrun())
            return;

        LDAPResult result = mirrorAdService.addOrganizationUnit(dn, rdnValue(sourceOu.mirrorDn()),
                sourceOu.details().getDisplayname());
        checkResult(dn, "add ou", result);
    }

    // ------------------------------------------------------------------------
    // 群組
    // ------------------------------------------------------------------------

    private void syncGroups(ActiveDirectoryService mirrorAdService, Source source) throws Exception {

        Map<String, SearchResultEntry> targetGroups = mapByCn(
                mirrorAdService.searchOrganizationGroup(mirrorMofdn.toString(), null, GROUP_ATTRIBUTES)
                        .getSearchEntries());
        log.info("Mirror ActiveDirectory group size: {}", targetGroups.size());

        for (SourceGroup sourceGroup : source.groups) {

            ConnectorSpaceAdGroupDetails details = sourceGroup.details();
            DN mirrorDn = sourceGroup.mirrorDn();
            String dn = mirrorDn.toString();

            try {
                SearchResultEntry target = targetGroups.get(details.getCn().toLowerCase());

                if (null == target) {

                    log.info("(Dryrun : {}) Add group <{}>", serviceParameters.isDryrun(), dn);

                    if (!serviceParameters.isDryrun())
                        checkResult(dn, "add group",
                                mirrorAdService.addGroup(dn, details.getCn(), String.valueOf(details.getGroupType()),
                                        details.getDisplayname(), details.getExtensionattribute10(),
                                        details.getExtensionattribute11(), details.getExtensionattribute12(),
                                        details.getExtensionattribute13(), details.getExtensionattribute14(),
                                        details.getExtensionattribute15()));
                    continue;
                }

                String currentDn = target.getDN();

                // 搬移
                if (!target.getParsedDN().equals(mirrorDn)) {

                    log.info("(Dryrun : {}) Move group <{}> to <{}>", serviceParameters.isDryrun(), currentDn, dn);

                    if (!serviceParameters.isDryrun()) {

                        LDAPResult result = mirrorAdService.changeGroup(currentDn, mirrorDn.getRDNString(),
                                mirrorDn.getParentString());
                        checkResult(currentDn, "move group", result);

                        if (ResultCode.SUCCESS.equals(result.getResultCode()))
                            currentDn = dn;
                    }
                }

                if (!StringUtils.equals(target.getAttributeValue("groupType"), String.valueOf(details.getGroupType())))
                    log.warn("Group <{}> groupType is different (source: {}, mirror: {}), groupType is not modified",
                            currentDn, details.getGroupType(), target.getAttributeValue("groupType"));

                List<String> diffAttrs = new ArrayList<>();
                targetDirectorySupport.compare(diffAttrs, target, "displayName", details.getDisplayname(), false);
                targetDirectorySupport.compare(diffAttrs, target, "extensionAttribute10", details.getExtensionattribute10(), false);
                targetDirectorySupport.compare(diffAttrs, target, "extensionAttribute11", details.getExtensionattribute11(), false);
                targetDirectorySupport.compare(diffAttrs, target, "extensionAttribute12", details.getExtensionattribute12(), false);
                targetDirectorySupport.compare(diffAttrs, target, "extensionAttribute13", details.getExtensionattribute13(), false);
                targetDirectorySupport.compare(diffAttrs, target, "extensionAttribute14", details.getExtensionattribute14(), false);
                targetDirectorySupport.compare(diffAttrs, target, "extensionAttribute15", details.getExtensionattribute15(), false);

                if (!diffAttrs.isEmpty()) {

                    log.info("(Dryrun : {}) Modify group <{}> attributes changed : {}", serviceParameters.isDryrun(),
                            currentDn, diffAttrs);

                    if (!serviceParameters.isDryrun())
                        checkResult(currentDn, "modify group",
                                mirrorAdService.modifyGroup(currentDn, details.getDisplayname(),
                                        details.getExtensionattribute10(), details.getExtensionattribute11(),
                                        details.getExtensionattribute12(), details.getExtensionattribute13(),
                                        details.getExtensionattribute14(), details.getExtensionattribute15()));
                }
            } catch (Exception ex) {

                recordError(dn, ex);
            }
        }
    }

    // ------------------------------------------------------------------------
    // 帳號
    // ------------------------------------------------------------------------

    private void syncPersons(ActiveDirectoryService mirrorAdService, Source source) throws Exception {

        Map<String, SearchResultEntry> targetPersons = mapByCn(mirrorAdService
                .searchOrganizationPerson(mirrorMofdn.toString(), null, TargetDirectorySupport.PERSON_ATTRIBUTES)
                .getSearchEntries());
        log.info("Mirror ActiveDirectory person size: {}", targetPersons.size());

        // 密碼落地：鏡像 AD 上攔截到的密碼 (key: sAMAccountName 小寫)，未啟用為 null
        Map<String, ConnectorSpaceAdPersonMirrorPwd> landedPwds = loadLandedPasswords();

        for (SourcePerson sourcePerson : source.persons) {

            ConnectorSpaceAdPersonDetails details = sourcePerson.details();
            DN mirrorDn = sourcePerson.mirrorDn();
            String dn = mirrorDn.toString();
            String upn = toMirrorUpn(details);

            try {
                SearchResultEntry target = targetPersons.get(details.getCn().toLowerCase());

                if (null == target) {

                    addPerson(mirrorAdService, details, dn, upn);
                    continue;
                }

                String currentDn = target.getDN();

                // 搬移
                if (!target.getParsedDN().equals(mirrorDn)) {

                    log.info("(Dryrun : {}) Move person <{}> to <{}>", serviceParameters.isDryrun(), currentDn, dn);

                    if (!serviceParameters.isDryrun()) {

                        LDAPResult result = mirrorAdService.changeOrganizationPerson(currentDn,
                                mirrorDn.getRDNString(), mirrorDn.getParentString());
                        checkResult(currentDn, "move person", result);

                        if (ResultCode.SUCCESS.equals(result.getResultCode()))
                            currentDn = dn;
                    }
                }

                List<String> diffAttrs = targetDirectorySupport.diffPersonAttributes(details, target, upn);
                if (!diffAttrs.isEmpty()) {

                    log.info("(Dryrun : {}) Modify person <{}> attributes changed : {}", serviceParameters.isDryrun(),
                            currentDn, diffAttrs);

                    if (!serviceParameters.isDryrun()) {

                        LDAPResult result = mirrorAdService.modifyOrganizationPerson(currentDn,
                                details.getCn(), details.getEmployeeid(), details.getSn(), details.getOu(),
                                details.getExtensionattribute1(), details.getExtensionattribute2(),
                                TargetDirectorySupport.accountExpiresToWrite(details.getAccountexpires()), upn,
                                details.getSamaccountname(), details.getTitle(),
                                details.getDepartment(), details.getExtensionattribute10(),
                                details.getExtensionattribute11(), details.getExtensionattribute12(),
                                details.getExtensionattribute13(), details.getExtensionattribute14(),
                                details.getExtensionattribute15(), details.getDisplayname(),
                                details.getUseraccountcontrol(), details.getUserparameters(), details.getPager());
                        checkResult(currentDn, "modify person", result);

                        if (ResultCode.SUCCESS.equals(result.getResultCode())) {

                            result = targetDirectorySupport.modifyPersonExtras(mirrorAdService, currentDn, details);
                            if (null != result)
                                checkResult(currentDn, "modify person extras", result);
                        }
                    }
                }

                if (isPasswordToWrite(details, target, landedPwds))
                    changePassword(mirrorAdService, details, currentDn, targetDirectorySupport.getPwdLastSet(target));
            } catch (Exception ex) {

                recordError(dn, ex);
            }
        }
    }

    /**
     * 密碼落地 (pwd-landed) 時，讀取這台鏡像 AD 上攔截到的密碼
     */
    private Map<String, ConnectorSpaceAdPersonMirrorPwd> loadLandedPasswords() {

        if (!mirrorProperties.isPwdLanded())
            return null;

        Map<String, ConnectorSpaceAdPersonMirrorPwd> landedPwds = new HashMap<>();

        for (ConnectorSpaceAdPersonMirrorPwd landed : connectorSpaceAdPersonMirrorPwdRepository
                .findAllByMirror(mirrorName)) {
            if (StringUtils.isNotBlank(landed.getSamaccountname()))
                landedPwds.put(landed.getSamaccountname().toLowerCase(), landed);
        }

        log.info("Mirror landed password size: {}", landedPwds.size());

        return landedPwds;
    }

    /**
     * 是否要把來源 (details) 的密碼寫入鏡像 AD。
     * <ul>
     * <li>未落地：來源 pwdlastset 比鏡像 AD 的 pwdLastSet 新即寫入</li>
     * <li>已落地：再加上 hash 比對，鏡像 AD 上攔截到的密碼與來源相同、或鏡像 AD 上的比較新 (使用者在鏡像 AD 改密碼，
     * 由 ADWS203X 回寫主 AD) 時不寫入。仍保留時間條件：寫入後鏡像 AD 的 pwdLastSet 已較新，
     * 即使 interceptor 暫時沒有回寫落地資料也不會每輪重寫</li>
     * </ul>
     */
    private boolean isPasswordToWrite(ConnectorSpaceAdPersonDetails details, SearchResultEntry target,
            Map<String, ConnectorSpaceAdPersonMirrorPwd> landedPwds) {

        if (!targetDirectorySupport.isPasswordChanged(details, target, mirrorProperties.getPwdBufferMinutes()))
            return false;

        if (null == landedPwds)
            return true;

        return TargetDirectorySupport.isMirrorPasswordBehind(details,
                landedPwds.get(StringUtils.lowerCase(details.getSamaccountname())));
    }

    private void addPerson(ActiveDirectoryService mirrorAdService, ConnectorSpaceAdPersonDetails details, String dn,
            String upn) throws Exception {

        // 沒有密碼不新增，等 interceptor 寫回密碼後再建立
        if (StringUtils.isBlank(details.getUnicodepwd())) {

            log.info("Bypass adding person <{}> : password is blank", dn);
            return;
        }

        log.info("(Dryrun : {}) Add person <{}>", serviceParameters.isDryrun(), dn);

        if (serviceParameters.isDryrun())
            return;

        // pwd filter 攔截到的其實是 sAMAccountName
        byte[] unicodePwd = kmsClientService.decrypt(details.getSamaccountname(), details.getUnicodepwd());

        LDAPResult result = mirrorAdService.addOrganizationPerson(dn, details.getCn(), details.getEmployeeid(),
                details.getSn(), details.getOu(), details.getExtensionattribute1(), details.getExtensionattribute2(),
                TargetDirectorySupport.accountExpiresToWrite(details.getAccountexpires()), upn,
                details.getSamaccountname(), details.getTitle(),
                details.getDepartment(), details.getExtensionattribute10(), details.getExtensionattribute11(),
                details.getExtensionattribute12(), details.getExtensionattribute13(),
                details.getExtensionattribute14(), details.getExtensionattribute15(), details.getDisplayname(),
                unicodePwd, details.getUseraccountcontrol(), details.getUserparameters(), details.getPager());

        checkResult(dn, "add person", result);
    }

    private void changePassword(ActiveDirectoryService mirrorAdService, ConnectorSpaceAdPersonDetails details,
            String dn, Timestamp targetPwdlastset) throws Exception {

        log.info("(Dryrun : {}) Change password <{}> source pwdlastset ({}), mirror pwdlastset ({})",
                serviceParameters.isDryrun(), dn, details.getPwdlastset(), targetPwdlastset);

        if (serviceParameters.isDryrun())
            return;

        // pwd filter 攔截到的其實是 sAMAccountName
        byte[] unicodePwd = kmsClientService.decrypt(details.getSamaccountname(), details.getUnicodepwd());

        LDAPResult result = mirrorAdService.changeUserPassword(dn, unicodePwd, details.getUnicodepwdHash(),
                details.getPwdlastset(), targetPwdlastset);
        checkResult(dn, "change password", result);

        result = mirrorAdService.unlockOrganizationPerson(dn);
        checkResult(dn, "unlock", result);
    }

    // ------------------------------------------------------------------------
    // 群組成員
    // ------------------------------------------------------------------------

    /**
     * 以 memberOf 比對群組成員 (群組 member 屬性超過 1500 筆時 AD 會分段回傳，故不讀 member)。
     * 只處理來源 scope 內的帳號、群組作為成員，且只處理鏡像 scope 內、來源存在、不在 excludegroupfile 的群組。
     */
    private void syncMembers(ActiveDirectoryService mirrorAdService, Source source) throws Exception {

        // 重新讀取 (前面步驟可能新增或搬移)
        Map<String, SearchResultEntry> targetGroups = mapByCn(mirrorAdService
                .searchOrganizationGroup(mirrorMofdn.toString(), null, MEMBER_ATTRIBUTES).getSearchEntries());
        Map<String, SearchResultEntry> targetPersons = mapByCn(mirrorAdService
                .searchOrganizationPerson(mirrorMofdn.toString(), null, MEMBER_ATTRIBUTES).getSearchEntries());

        // 受管理的群組：cn -> 鏡像 AD 上的 DN
        Map<String, DN> managedGroups = new HashMap<>();
        for (SourceGroup sourceGroup : source.groups) {

            String cn = sourceGroup.details().getCn().toLowerCase();
            SearchResultEntry target = targetGroups.get(cn);

            if (null != target && !excludeGroups.contains(cn)) {

                DN dn = target.getParsedDN();
                if (dn.isDescendantOf(mirrorScope, false))
                    managedGroups.put(cn, dn);
            }
        }
        Set<DN> managedGroupDns = new HashSet<>(managedGroups.values());

        // 成員：來源 memberOf <-> 鏡像 AD 上的物件
        Map<SearchResultEntry, String> members = new LinkedHashMap<>();
        for (SourceGroup sourceGroup : source.groups) {

            SearchResultEntry target = targetGroups.get(sourceGroup.details().getCn().toLowerCase());
            if (null != target)
                members.put(target, sourceGroup.details().getMemberOf());
        }
        for (SourcePerson sourcePerson : source.persons) {

            SearchResultEntry target = targetPersons.get(sourcePerson.details().getCn().toLowerCase());
            if (null != target)
                members.put(target, sourcePerson.details().getMemberOf());
        }

        int added = 0;
        int removed = 0;

        for (Map.Entry<SearchResultEntry, String> member : members.entrySet()) {

            String memberDn = member.getKey().getDN();

            try {
                // 來源應屬的群組
                Set<DN> expected = new HashSet<>();
                for (String groupDn : StringUtils.split(StringUtils.defaultString(member.getValue()), ";")) {

                    DN dn = parseDn(groupDn);
                    if (null == dn)
                        continue;

                    DN mirrorGroupDn = managedGroups.get(rdnValue(dn).toLowerCase());
                    if (null != mirrorGroupDn)
                        expected.add(mirrorGroupDn);
                }

                // 鏡像 AD 目前所屬的受管理群組
                Set<DN> actual = new HashSet<>();
                String[] memberOfs = member.getKey().getAttributeValues("memberOf");
                if (null != memberOfs) {

                    for (String groupDn : memberOfs) {

                        DN dn = parseDn(groupDn);
                        if (null != dn && managedGroupDns.contains(dn))
                            actual.add(dn);
                    }
                }

                for (DN groupDn : expected) {

                    if (actual.contains(groupDn))
                        continue;

                    added++;
                    log.info("(Dryrun : {}) Add member <{}> to group <{}>", serviceParameters.isDryrun(), memberDn,
                            groupDn);

                    if (!serviceParameters.isDryrun())
                        checkResult(memberDn, "add member to " + groupDn,
                                mirrorAdService.addOrganizationUnitGroupMember(groupDn.toString(), memberDn));
                }

                for (DN groupDn : actual) {

                    if (expected.contains(groupDn))
                        continue;

                    removed++;
                    log.info("(Dryrun : {}) Remove member <{}> from group <{}>", serviceParameters.isDryrun(),
                            memberDn, groupDn);

                    if (!serviceParameters.isDryrun())
                        checkResult(memberDn, "remove member from " + groupDn,
                                mirrorAdService.removeOrganizationUnitGroupMember(groupDn.toString(), memberDn));
                }
            } catch (Exception ex) {

                recordError(memberDn, ex);
            }
        }

        log.info("Member added: {}, removed: {}", added, removed);
    }

    // ------------------------------------------------------------------------
    // 刪除
    // ------------------------------------------------------------------------

    /**
     * 刪除鏡像 scope 內、整個來源 (同 placeholder) 都已不存在的物件。
     * 以整個來源判斷，避免跨區搬移時，先執行舊區時把尚未搬過去的物件刪掉。
     * 開關與上限沿用 ADWS204X 的 activedirectory.service.removeuser (-removeaduser)，與主 AD 刪除原則一致。
     */
    private void removeObjects(ActiveDirectoryService mirrorAdService, Source source) throws Exception {

        if (!serviceParameters.isRemoveAduserEnabled()) {

            log.info("activedirectory.service.removeuser.enabled is false, bypass deleting");
            return;
        }

        // 帳號
        List<String> personDns = new ArrayList<>();
        for (SearchResultEntry entry : mirrorAdService
                .searchOrganizationPerson(mirrorScope.toString(), null, MEMBER_ATTRIBUTES).getSearchEntries()) {

            String cn = entry.getAttributeValue("cn");
            if (StringUtils.isNotBlank(cn) && !source.allPersonCns.contains(cn.toLowerCase()))
                personDns.add(entry.getDN());
        }
        removeEntries("person", personDns, mirrorAdService::removeOrganizationPerson);

        // 群組
        List<String> groupDns = new ArrayList<>();
        for (SearchResultEntry entry : mirrorAdService
                .searchOrganizationGroup(mirrorScope.toString(), null, MEMBER_ATTRIBUTES).getSearchEntries()) {

            String cn = entry.getAttributeValue("cn");
            if (StringUtils.isNotBlank(cn) && !source.allGroupCns.contains(cn.toLowerCase()))
                groupDns.add(entry.getDN());
        }
        removeEntries("group", groupDns, mirrorAdService::removeGroup);

        // OU：深的先刪，MOF 根 OU 與 scope 根 OU 不刪
        List<DN> ouDns = new ArrayList<>();
        for (DN dn : readOrganizationUnits(mirrorAdService).keySet()) {

            if (dn.isDescendantOf(mirrorScope, false) && !source.allOuDns.contains(dn))
                ouDns.add(dn);
        }
        ouDns.sort(Comparator.comparingInt((DN dn) -> dn.getRDNs().length).reversed());
        removeEntries("ou", ouDns.stream().map(DN::toString).toList(), mirrorAdService::removeOrganizationUnit);
    }

    @FunctionalInterface
    private interface Remover {
        LDAPResult remove(String dn) throws Exception;
    }

    private void removeEntries(String type, List<String> dns, Remover remover) {

        if (dns.isEmpty())
            return;

        int maxlimit = serviceParameters.getRemoveAduserMaxlimit();

        // 超過上限整批不刪，避免來源資料異常時誤刪
        if (dns.size() >= maxlimit) {

            String message = "Mirror " + type + " to be deleted (" + dns.size() + ") is over max limit (" + maxlimit
                    + "), bypass deleting";
            log.warn(message);
            recordEvent(message);
            return;
        }

        for (String dn : dns) {

            try {
                log.info("(Dryrun : {}) Delete {} <{}>", serviceParameters.isDryrun(), type, dn);

                if (!serviceParameters.isDryrun())
                    checkResult(dn, "delete " + type, remover.remove(dn));
            } catch (Exception ex) {

                recordError(dn, ex);
            }
        }
    }

    // ------------------------------------------------------------------------
    // 轉換與工具
    // ------------------------------------------------------------------------

    /**
     * 主 AD DN 轉為鏡像 AD DN：domain 後綴由 sourceDomain 換成 mirrorDomain，不在主 AD domain 底下則回傳 null
     */
    private DN toMirrorDn(String dn) {

        DN parsed = parseDn(dn);

        return null == parsed ? null : toMirrorDn(parsed);
    }

    private DN toMirrorDn(DN dn) {

        if (!dn.isDescendantOf(sourceDomain, true)) {

            log.warn("DN <{}> is not under source domaindn <{}>, bypass", dn, sourceDomain);
            return null;
        }

        RDN[] rdns = dn.getRDNs();
        RDN[] mirrorRdns = mirrorDomain.getRDNs();
        int keep = rdns.length - sourceDomain.getRDNs().length;

        RDN[] result = new RDN[keep + mirrorRdns.length];
        System.arraycopy(rdns, 0, result, 0, keep);
        System.arraycopy(mirrorRdns, 0, result, keep, mirrorRdns.length);

        return new DN(result);
    }

    /**
     * 主 AD UPN 轉為鏡像 AD UPN：後綴由 activedirectory.service.upndomain 換成 mirror.upndomain，
     * 來源沒有 UPN 時以 cn + mirror.upndomain
     */
    private String toMirrorUpn(ConnectorSpaceAdPersonDetails details) {

        String upn = StringUtils.trimToNull(details.getUserprincipalname());

        if (null == upn)
            return details.getCn() + mirrorUpndomain;

        if (StringUtils.isNotBlank(sourceUpndomain) && StringUtils.endsWithIgnoreCase(upn, sourceUpndomain.trim()))
            return upn.substring(0, upn.length() - sourceUpndomain.trim().length()) + mirrorUpndomain;

        return upn;
    }

    private DN parseDn(String dn) {

        if (StringUtils.isBlank(dn))
            return null;

        try {
            return new DN(dn.trim());
        } catch (Exception ex) {

            log.warn("Invalid DN <{}> : {}", dn, ex.getMessage());
            return null;
        }
    }

    private static String rdnValue(DN dn) {

        return dn.getRDN().getAttributeValues()[0];
    }

    private static Map<String, SearchResultEntry> mapByCn(List<SearchResultEntry> entries) {

        Map<String, SearchResultEntry> map = new HashMap<>();

        for (SearchResultEntry entry : entries) {

            String cn = entry.getAttributeValue("cn");
            if (StringUtils.isNotBlank(cn))
                map.put(cn.toLowerCase(), entry);
        }

        return map;
    }

    private static boolean equalsValue(String actual, String expected) {

        return StringUtils.equals(StringUtils.trimToNull(actual), StringUtils.trimToNull(expected));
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
            eventLogsService.record(jobName, serviceParameters.getBasedn(), message, DataUtils.hash(message));
        } catch (Exception ex) {

            log.error("record event log failed : {}", ExceptionUtils.getStackTrace(ex));
        }
    }
}

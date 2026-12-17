package com.cht.directory.connector.sync.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import lombok.Data;

/**
 * ADWS206X 鏡像 AD 設定 (activedirectory.service.mirror)
 * <p>
 * 將主 AD (外網) 的 OU、群組、帳號、群組成員、密碼同步到另一台鏡像 AD。
 * 鏡像 AD 的連線 (ldap) 與 domain 結構 (domaindn / mofdn / upndomain) 都在此區塊設定；
 * 主 AD 的 domain 結構沿用 activedirectory.service (domaindn / mofdn / upndomain) 作為轉換來源。
 */
@Data
@Component
@ConfigurationProperties(prefix = "activedirectory.service.mirror")
public class MirrorProperties {

    // 是否啟用鏡像
    private boolean enabled = false;

    // 鏡像 AD 的 domain dn (必填)，與主 AD 不同時，DN 由 activedirectory.service.domaindn 轉換為此值
    private String domaindn;

    // 鏡像 AD 的 MOF 範圍，留空則由 activedirectory.service.mofdn 轉換 domain 得到
    // 同步比對以此範圍為準；此 OU 本身不會被刪除
    private String mofdn;

    // 鏡像 AD 帳號的 UPN 後綴 (必填)，與主 AD 不同時，UPN 由 activedirectory.service.upndomain 轉換為此值
    private String upndomain;

    // 密碼比對緩衝 (分鐘)：來源 pwdlastset > 鏡像 AD pwdLastSet - 緩衝 即覆寫密碼
    private int pwdBufferMinutes = 0;

    // 刪除鏡像 AD 上來源已不存在的物件 (帳號、群組、OU)
    private Remove remove = new Remove();

    // 鏡像 AD 連線
    private TargetLdapProperties ldap = new TargetLdapProperties();

    @Data
    public static class Remove {

        // 是否刪除
        private boolean enabled = false;

        // 各類物件 (帳號、群組、OU) 待刪除數量達此上限時，該類整批不刪
        private int maxlimit = 10;
    }
}

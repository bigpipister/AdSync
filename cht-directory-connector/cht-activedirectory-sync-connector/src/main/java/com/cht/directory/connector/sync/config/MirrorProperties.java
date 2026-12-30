package com.cht.directory.connector.sync.config;

import lombok.Data;

/**
 * ADWS206X 一台鏡像 AD 的設定 (activedirectory.service.mirrors.&lt;名稱&gt;)
 * <p>
 * 可設定多組，執行時以 -mirror &lt;名稱&gt; 指定要同步哪一台。
 * 不是啟動時就綁定的 bean，只在執行 ADWS206X 時讀取指定的那一組，其他 job 不受影響。
 * <p>
 * 將主 AD 的 OU、群組、帳號、群組成員、密碼同步到另一台鏡像 AD。
 * 鏡像 AD 的連線 (ldap) 與 domain 結構 (domaindn / mofdn / upndomain) 都在此區塊設定；
 * 主 AD 的 domain 結構沿用 activedirectory.service (domaindn / mofdn / upndomain) 作為轉換來源。
 */
@Data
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

    // 鏡像 AD 的密碼是否落地：鏡像 AD 的 DC 有裝 password filter (interceptor 設定 server.mirrorName) 時設為 true，
    // 攔截到的密碼記在 connector_space_ad_person_mirror_pwd，密碼改以 hash 比對 (使用者可在鏡像 AD 上改密碼的情境)；
    // false 則只比對時間 (鏡像 AD 的密碼只由本程式寫入)
    private boolean pwdLanded = false;

    // 密碼比對緩衝 (分鐘)：來源 pwdlastset > 鏡像 AD pwdLastSet - 緩衝 即覆寫密碼
    private int pwdBufferMinutes = 0;

    // 刪除鏡像 AD 上來源已不存在的物件 (帳號、群組、OU)：不另設開關，與 ADWS204X 共用
    // activedirectory.service.removeuser.enabled (-removeaduser) / removeuser.maxlimit，鏡像與主 AD 刪除原則一致

    // 鏡像 AD 連線
    private TargetLdapProperties ldap = new TargetLdapProperties();
}

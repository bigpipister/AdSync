package com.cht.directory.connector.sync.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import lombok.Data;
import lombok.ToString;

/**
 * ADWS205X 帳號匯整設定 (activedirectory.service.transfer)
 * <p>
 * 匯整 AD 的連線 (ldap) 與 domain 結構 (domaindn / mofdn / upndomain) 都在此區塊設定，
 * 不沿用主 AD (spring.ldap / activedirectory.service) 的值。
 */
@Data
@Component
@ConfigurationProperties(prefix = "activedirectory.service.transfer")
public class TransferProperties {

    // 是否啟用匯整
    private boolean enabled = false;

    // 來源資料表：details / external_details，留空依 placeholder 決定
    private String source;

    // 匯整 AD 的 domain dn (必填)
    private String domaindn;

    // 匯整 AD 的 MOF 範圍：新增帳號前 UPN 重複檢查的搜尋範圍，留空則為整個匯整 AD domain (domaindn)
    private String mofdn;

    // 匯整 AD 帳號的 UPN 後綴 (必填)
    private String upndomain;

    // 密碼比對緩衝 (分鐘)
    private int pwdBufferMinutes = 0;

    private Ldap ldap = new Ldap();

    @Data
    public static class Ldap {

        // 可設定多台，以逗號分隔，排前面的優先
        private String host;

        private int port = 636;

        private boolean secure = true;

        private String username;

        @ToString.Exclude
        private String password;

        private int poolSize = 2;

        // 連線逾時 (毫秒)，逾時即換下一台
        private int connectTimeoutMs = 5000;
    }
}

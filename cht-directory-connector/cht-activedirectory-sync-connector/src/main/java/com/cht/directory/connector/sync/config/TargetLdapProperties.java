package com.cht.directory.connector.sync.config;

import lombok.Data;
import lombok.ToString;

/**
 * 另一台目標 AD (ADWS205X 匯整 AD、ADWS206X 鏡像 AD) 的連線設定
 */
@Data
public class TargetLdapProperties {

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

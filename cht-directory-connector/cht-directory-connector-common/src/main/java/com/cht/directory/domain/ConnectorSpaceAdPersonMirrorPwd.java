package com.cht.directory.domain;

import jakarta.persistence.*;
import lombok.Data;
import lombok.ToString;

/**
 * 鏡像 AD 上攔截到的密碼 (有裝 password filter 的鏡像 AD 才有資料)
 * <p>
 * details 的密碼欄位代表主 AD 目前的密碼，這張表代表鏡像 AD 目前的密碼，兩邊各記各的，以 hash 比對：
 * details 較新由 ADWS206X 寫入鏡像 AD，這張表較新由 ADWS203X 回寫主 AD。
 * 只存在於該場域自己的資料庫，不經中介交換。
 */
@Entity
@Data
@IdClass(ConnectorSpaceAdPersonMirrorPwdId.class)
@Table(name = "connector_space_ad_person_mirror_pwd")
public class ConnectorSpaceAdPersonMirrorPwd {

    // 鏡像名稱 (activedirectory.service.mirrors.<名稱>)
    @Id
    @Column(name = "mirror", length = 256, nullable = false)
    private String mirror;

    @Id
    @Column(name = "samaccountname", length = 256, nullable = false)
    private String samaccountname;

    @ToString.Exclude
    @Column(name = "unicodepwd", length = 256)
    private String unicodepwd;

    @Column(name = "unicodepwd_hash", length = 256)
    private String unicodepwdHash;

    @Column(name = "pwdlastset")
    private java.sql.Timestamp pwdlastset;
}

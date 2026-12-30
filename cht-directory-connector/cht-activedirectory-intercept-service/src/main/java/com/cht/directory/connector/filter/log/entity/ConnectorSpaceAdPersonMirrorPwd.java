package com.cht.directory.connector.filter.log.entity;

import jakarta.persistence.*;
import lombok.Data;
import lombok.ToString;

import java.io.Serializable;

/**
 * 鏡像 AD 上攔截到的密碼 (server.mirrorName 有設定時寫入，不寫 connector_space_ad_person_details)
 */
@Entity
@Data
@IdClass(ConnectorSpaceAdPersonMirrorPwdId.class)
@Table(name = "connector_space_ad_person_mirror_pwd")
public class ConnectorSpaceAdPersonMirrorPwd implements Serializable {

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

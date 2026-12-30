package com.cht.directory.connector.filter.log.entity;

import lombok.Data;

import java.io.Serializable;

@Data
public class ConnectorSpaceAdPersonMirrorPwdId implements Serializable {

    private String mirror;
    private String samaccountname;
}

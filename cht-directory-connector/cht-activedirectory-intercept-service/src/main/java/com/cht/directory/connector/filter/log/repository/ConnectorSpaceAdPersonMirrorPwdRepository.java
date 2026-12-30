package com.cht.directory.connector.filter.log.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import com.cht.directory.connector.filter.log.entity.ConnectorSpaceAdPersonMirrorPwd;
import com.cht.directory.connector.filter.log.entity.ConnectorSpaceAdPersonMirrorPwdId;

@Repository
public interface ConnectorSpaceAdPersonMirrorPwdRepository
        extends JpaRepository<ConnectorSpaceAdPersonMirrorPwd, ConnectorSpaceAdPersonMirrorPwdId> {
}

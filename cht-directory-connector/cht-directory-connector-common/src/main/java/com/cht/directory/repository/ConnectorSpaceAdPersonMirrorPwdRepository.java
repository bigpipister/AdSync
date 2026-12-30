package com.cht.directory.repository;

import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import com.cht.directory.domain.ConnectorSpaceAdPersonMirrorPwd;
import com.cht.directory.domain.ConnectorSpaceAdPersonMirrorPwdId;

@SuppressWarnings("unused")
@Repository
public interface ConnectorSpaceAdPersonMirrorPwdRepository
        extends JpaRepository<ConnectorSpaceAdPersonMirrorPwd, ConnectorSpaceAdPersonMirrorPwdId> {

    // 某一台鏡像 AD 攔截到的全部密碼
    List<ConnectorSpaceAdPersonMirrorPwd> findAllByMirror(String mirror);
}

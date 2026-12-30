--liquibase formatted sql

--changeset tsunghsien:004

-- 鏡像 AD 上攔截到的密碼 (ADWS206X 密碼落地、ADWS203X 內網回寫用)
-- 只建在有「裝了 password filter 的鏡像 AD」的場域資料庫，不經中介交換
create table if not exists connector_space_ad_person_mirror_pwd
(
    mirror          varchar(256) not null,
    samaccountname  varchar(256) not null,
    unicodepwd      varchar(256),
    unicodepwd_hash varchar(256),
    pwdlastset      timestamp with time zone,
    constraint connector_space_ad_person_mirror_pwd_pkey
        primary key (mirror, samaccountname)
);

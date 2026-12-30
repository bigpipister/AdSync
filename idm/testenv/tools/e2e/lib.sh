#!/bin/bash
# e2e 共用函式：內網異動、整段流程、傾印、bind（由 e2e.sh source）

# ---------- 各台 AD ----------
IN='DC=intbca,DC=gov,DC=tw'
EX='DC=entbca,DC=gov,DC=tw'
MI='DC=mirror,DC=gov,DC=tw'
TR='DC=fia,DC=gov,DC=tw'
PROXY=10.22.242.41
IN_ADMIN='Administrator@INTBCA.GOV.TW'; IN_ADMIN_PW='1qaz@WSX'
EX_U="CN=CHTIDMAdmin,OU=ap,$EX"; EX_PW='1qaz@WSX3edc'
MI_U="CN=MIRRORIDMAdmin,OU=AP,$MI"; MI_PW='1qaz@WSX3edc'
TR_U="CN=TRANSIDMAdmin,OU=AP,$TR"; TR_PW='1qaz@WSX3edc'
TR_MOF="OU=AHBDE,$TR"
BASEDN_EX="OU=MOF,$EX"
# 內網 PC 用新 AD（E2E_PC=1 才啟用）：密碼落地 (206 -mirror pc1, pwd-landed) 與回寫 (203 -mirror pc1)
PC='DC=pc,DC=gov,DC=tw'
PROXY_IN=10.23.88.41
PC_U="CN=PCIDMAdmin,OU=AP,$PC"; PC_PW='1qaz@WSX3edc'
PC_MIRROR=pc1
BASEDN_IN="OU=MOF,$IN"
pc_on() { [ "${E2E_PC:-}" = 1 ]; }
APPDIR=app/activedirectory_sync
EXCLUDE_FILE=$APPDIR/excludepersonfile
DUMP_ATTRS='objectClass cn ou displayName sAMAccountName groupType memberOf employeeID sn extensionAttribute1
  extensionAttribute2 extensionAttribute10 extensionAttribute11 extensionAttribute12 extensionAttribute13
  extensionAttribute14 extensionAttribute15 accountExpires userPrincipalName title department userAccountControl
  userParameters pager'
DUMP_FILTER='(|(objectClass=organizationalUnit)(objectClass=group)(&(objectClass=user)(!(objectClass=computer))))'

log() { echo "[$(date +%T)] $*"; }

# ---------- 內網異動（直接改 samba-in，相當於管理者在內網 AD 操作）----------
# 動作輸出記到 $RD/action.log；失敗時記 action-failed，該輪判定失敗
act_fail() { echo "$*" >> "$RD/action-failed"; echo "   !! $*"; }
inldif() {  # stdin = LDIF（ldapmodify，可 add/modify/delete/modrdn）
  local f; f=$(mktemp); cat > "$f"
  { echo "--- ldapmodify"; cat "$f"; } >> "$RD/action.log"
  docker exec -i -e LDAPTLS_REQCERT=never adsync-samba-in-1 ldapmodify -H ldaps://127.0.0.1 \
    -D "$IN_ADMIN" -w "$IN_ADMIN_PW" < "$f" >> "$RD/action.log" 2>&1 || act_fail "ldapmodify failed: $(head -2 "$f" | tr '\n' ' ')"
  rm -f "$f"
}
inldb() {   # stdin = LDIF（直接寫 sam.ldb：Samba 不允許經 LDAP 寫 userParameters）
  local f; f=$(mktemp); cat > "$f"
  { echo "--- ldbmodify"; cat "$f"; } >> "$RD/action.log"
  docker exec -i adsync-samba-in-1 sh -c 'cat > /tmp/e2e.ldif && ldbmodify -H /var/lib/samba/private/sam.ldb /tmp/e2e.ldif' \
    < "$f" >> "$RD/action.log" 2>&1 || act_fail "ldbmodify failed: $(head -2 "$f" | tr '\n' ' ')"
  rm -f "$f"
}
intool() {  # samba-tool ...
  echo "--- samba-tool $*" >> "$RD/action.log"
  docker exec adsync-samba-in-1 samba-tool "$@" >> "$RD/action.log" 2>&1 || act_fail "samba-tool $* failed"
}
inset() {   # $1=DN $2=屬性 $3=值：replace
  printf 'dn: %s\nchangetype: modify\nreplace: %s\n%s: %s\n' "$1" "$2" "$2" "$3" | inldif
}
indel() {   # $1=DN $2=屬性：刪除整個屬性
  printf 'dn: %s\nchangetype: modify\ndelete: %s\n' "$1" "$2" | inldif
}
inmember() {  # $1=add|delete $2=群組 DN $3=成員 DN
  printf 'dn: %s\nchangetype: modify\n%s: member\nmember: %s\n' "$2" "$1" "$3" | inldif
}
inmove() {  # $1=DN $2=新 RDN $3=新上層（空白 = 不換上層，只改名）
  if [ -n "$3" ]; then
    printf 'dn: %s\nchangetype: modrdn\nnewrdn: %s\ndeleteoldrdn: 1\nnewsuperior: %s\n' "$1" "$2" "$3" | inldif
  else
    printf 'dn: %s\nchangetype: modrdn\nnewrdn: %s\ndeleteoldrdn: 1\n' "$1" "$2" | inldif
  fi
}
indelete() { printf 'dn: %s\nchangetype: delete\n' "$1" | inldif; }

# 內網密碼：改 samba-in 的密碼，再模擬 DC 上的 adpwdfilter.dll POST 給 interceptor-in
# （攔截服務以 sAMAccountName 找 DB 資料列：帳號需已被內網 201 掃描進 DB）
inpwd() {  # $1=sAMAccountName $2=新密碼
  intool user setpassword "$1" --newpassword="$2"
  local body resp
  body=$(printf '{"name":"%s","password":"%s"}' "$1" "$2")
  resp=$(docker exec adsync-interceptor-in-1 curl -s -X POST http://127.0.0.1:3888/adws/ \
    -H 'Content-type:application/json' --data-binary "$body" 2>&1)
  echo "--- interceptor-in POST $1 -> $resp" >> "$RD/action.log"
  sleep 1
  local h
  h=$(docker exec adsync-pg-in-1 psql -U inidm -d idmdb -Atc "select left(coalesce(unicodepwd_hash,''),12) from inidm.connector_space_ad_person_details where placeholder='inner' and samaccountname='$1'" 2>/dev/null)
  [ -n "$h" ] || act_fail "interceptor-in 沒有寫入 $1 的密碼"
  pw_set "$1" "$2"
}

# 新 AD 上改密碼：改 samba-pc 的密碼，再模擬該 DC 上的 adpwdfilter.dll POST 給 interceptor-pc（鏡像模式）
# （相當於使用者在 PC 上按 Ctrl+Alt+Del 變更密碼；帳號需已由 206 建立在新 AD）
pcpwd() {  # $1=sAMAccountName $2=新密碼
  echo "--- samba-pc setpassword $1" >> "$RD/action.log"
  docker exec adsync-samba-pc-1 samba-tool user setpassword "$1" --newpassword="$2" >> "$RD/action.log" 2>&1 \
    || act_fail "samba-pc setpassword $1 failed"
  local body resp h
  body=$(printf '{"name":"%s","password":"%s"}' "$1" "$2")
  resp=$(docker exec adsync-interceptor-pc-1 curl -s -X POST http://127.0.0.1:3888/adws/ \
    -H 'Content-type:application/json' --data-binary "$body" 2>&1)
  echo "--- interceptor-pc POST $1 -> $resp" >> "$RD/action.log"
  sleep 1
  h=$(pc_landed_hash "$1")
  [ -n "$h" ] || act_fail "interceptor-pc 沒有寫入 $1 的密碼"
  echo "--- mirror pwd $1 hash=$h" >> "$RD/action.log"
  pw_set "$1" "$2"
}
pc_landed_hash() {  # $1=sAMAccountName → 鏡像密碼表的 hash 前 12 碼
  docker exec adsync-pg-in-1 psql -U inidm -d idmdb -Atc "select left(coalesce(unicodepwd_hash,''),12) from inidm.connector_space_ad_person_mirror_pwd where mirror='$PC_MIRROR' and lower(samaccountname)=lower('$1')" 2>/dev/null
}

# ---------- 密碼紀錄（bind 驗證用，跨輪保存）----------
pw_set() { touch "$RUN/passwords.tsv"; grep -v "^$1	" "$RUN/passwords.tsv" > "$RUN/pw.tmp"; printf '%s\t%s\n' "$1" "$2" >> "$RUN/pw.tmp"; mv "$RUN/pw.tmp" "$RUN/passwords.tsv"; }
pw_get() { awk -F'\t' -v u="$1" '$1==u {print $2}' "$RUN/passwords.tsv" 2>/dev/null; }

# ---------- 情境描述 ----------
desc() { echo "$*" > "$RD/desc.txt"; }
key() { local k; for k; do echo "$k" >> "$RD/keys.txt"; done; }
exp() { echo "$*" >> "$RD/expects.txt"; }          # <ad> <ou|group|person> <key> <屬性|@present|@absent> [值]
chkp() {  # 帳號欄位：$1=cn $2=屬性 $3=值 $4=AD 清單（預設 ex mirror trans）
  local s; for s in ${4:-ex mirror trans}; do exp "$s" person "$1" "$2" "$3"; done
}
chkg() { local s; for s in ${4:-ex mirror}; do exp "$s" group "$1" "$2" "$3"; done; }
chko() { local s; for s in ${4:-ex mirror}; do exp "$s" ou "$1" "$2" "$3"; done; }
present() { local s; for s in ${3:-ex mirror}; do exp "$s" "$1" "$2" @present; done; }
absent() { local s; for s in ${3:-ex mirror}; do exp "$s" "$1" "$2" @absent; done; }
bindchk() {  # $1=sAMAccountName $2=AD 清單（預設 ex mirror trans）$3=預期 ok|fail
  local s; for s in ${2:-ex mirror trans}; do echo "$s $1 ${3:-ok}" >> "$RD/bind-req.txt"; done
}
pwd_after_scan() { printf '%s\t%s\n' "$1" "$2" >> "$RD/pwd-after-scan"; }  # 新帳號：等內網 201 掃描進 DB 後才攔截得到密碼
allow_errors() { touch "$RD/allow-errors"; }
exclude_add() { touch "$EXCLUDE_FILE"; echo "$1" >> "$EXCLUDE_FILE"; echo "--- exclude add $1" >> "$RD/action.log"; }
exclude_del() { [ -f "$EXCLUDE_FILE" ] && { grep -vx "$1" "$EXCLUDE_FILE" > "$EXCLUDE_FILE.tmp"; mv "$EXCLUDE_FILE.tmp" "$EXCLUDE_FILE"; }; echo "--- exclude del $1" >> "$RD/action.log"; }

# ---------- job 執行 ----------
run_job() {  # $1=區 $2=job 名稱（Jenkins job 的原始指令；外網經 ldap-proxy）
  local out rc lg
  out=$(LDAP_PROXY=$PROXY tools/run-job.sh B01 "$1" "$2" 2>&1); rc=$?
  lg=$(echo "$out" | grep -o 'log=.*' | head -1 | cut -d= -f2)
  printf '%s/%s\t%s\t%s\n' "$1" "$2" "$rc" "$lg" >> "$RD/jobs.txt"
  printf '   %-4s %-34s exit=%s\n' "$1" "$2" "$rc"
}
run_java() {  # $1=in|ex $2=標籤 $3=job -name $4=basedn $5...=額外 -D
  local side=$1 tag=$2 name=$3 basedn=$4; shift 4
  local lg="logs/$(date +%Y%m%d-%H%M%S)_e2e_${side}_${tag}.log" proxyopt=()
  [ "$side" = ex ] && proxyopt=(-e "JAVA_TOOL_OPTIONS=-Dspring.ldap.host=$PROXY")
  docker exec "${proxyopt[@]}" -u jenkins -w /var/jenkins_home adsync-jenkins-1 java -jar \
    -Dspring.config.additional-location=/var/jenkins_home/activedirectory_sync/application-B01$side.yml \
    -Dkms.client.jceks.name=/var/jenkins_home/activedirectory_sync/adws.jceks \
    "$@" /var/jenkins_home/activedirectory_sync/cht-activedirectory-sync-connector-1.0.jar \
    -name "$name" -basedn "$basedn" $JOB_ARGS > "$lg" 2>&1
  local rc=$?
  printf '%s/%s\t%s\t%s\n' "$side" "$tag" "$rc" "$lg" >> "$RD/jobs.txt"
  printf '   %-4s %-34s exit=%s\n' "$side" "$tag" "$rc"
}
run206() {
  JOB_ARGS="-mirror m1" run_java ex ADWS206X ADWS206X "$BASEDN_EX" \
    -Dactivedirectory.service.mirrors.m1.enabled=true \
    -Dactivedirectory.service.mirrors.m1.domaindn="$MI" \
    -Dactivedirectory.service.mirrors.m1.upndomain=@mirror.gov.tw \
    -Dactivedirectory.service.mirrors.m1.ldap.host=$PROXY \
    -Dactivedirectory.service.mirrors.m1.ldap.port=2636 \
    -Dactivedirectory.service.mirrors.m1.ldap.username="$MI_U" \
    -Dactivedirectory.service.mirrors.m1.ldap.password="$MI_PW"
}
# 內網 206：內網主 AD → 新 AD（密碼落地，以 hash 比對）；經 ldap-proxy-in 寫入，代理模擬新 AD 的 DLL
run206in() {
  JOB_ARGS="-mirror $PC_MIRROR" run_java in ADWS206X-pc ADWS206X "$BASEDN_IN" \
    -Dactivedirectory.service.mirrors.$PC_MIRROR.enabled=true \
    -Dactivedirectory.service.mirrors.$PC_MIRROR.domaindn="$PC" \
    -Dactivedirectory.service.mirrors.$PC_MIRROR.upndomain=@pc.gov.tw \
    -Dactivedirectory.service.mirrors.$PC_MIRROR.pwd-landed=true \
    -Dactivedirectory.service.mirrors.$PC_MIRROR.ldap.host=$PROXY_IN \
    -Dactivedirectory.service.mirrors.$PC_MIRROR.ldap.port=2636 \
    -Dactivedirectory.service.mirrors.$PC_MIRROR.ldap.username="$PC_U" \
    -Dactivedirectory.service.mirrors.$PC_MIRROR.ldap.password="$PC_PW"
}
# 內網 203 回寫：新 AD 上改的密碼寫回內網主 AD；主 AD 連線改經 ldap-proxy-in，代理模擬主 AD 的 DLL 通知 interceptor-in
run203wb() {
  JOB_ARGS="-mirror $PC_MIRROR" run_java in ADWS203X-wb ADWS203X "$BASEDN_IN" -Dspring.ldap.host=$PROXY_IN
}
run205() {
  run_java ex ADWS205X ADWS205X "$BASEDN_EX" \
    -Dactivedirectory.service.transfer.enabled=true \
    -Dactivedirectory.service.transfer.domaindn="$TR" \
    -Dactivedirectory.service.transfer.mofdn="$TR_MOF" \
    -Dactivedirectory.service.transfer.upndomain=@fia.gov.tw \
    -Dactivedirectory.service.transfer.ldap.host=$PROXY \
    -Dactivedirectory.service.transfer.ldap.port=1636 \
    -Dactivedirectory.service.transfer.ldap.username="$TR_U" \
    -Dactivedirectory.service.transfer.ldap.password="$TR_PW"
}

# 一輪完整流程：內網 → 中介 → 外網 → 外網重新掃描 → 鏡像 → 匯整（順序同 tools/run-flow.sh）
pipeline() {
  run_job 內網 '擷取內網AD資料(B01ROOT)'
  run_job 內網 '擷取內網AD資料(BELROOT)'
  if [ -f "$RD/pwd-after-scan" ]; then   # 新帳號掃描進 DB 後，DLL 才攔截得到密碼
    while IFS=$'\t' read -r u p; do inpwd "$u" "$p"; done < "$RD/pwd-after-scan"
  fi
  run_job 內網 '標記內網資料庫中已不在AD中的人員'
  if pc_on; then
    # 新 AD 上改的密碼先回寫主 AD（主 AD 的攔截更新 details），之後才交換到外網；再把主 AD 鏡像到新 AD
    run203wb
    sleep 5   # 等 ldap-proxy-in 通知 interceptor-in、details 更新
    run206in
    sleep 5   # 等 ldap-proxy-in 通知 interceptor-pc、鏡像密碼表更新
  fi
  run_job 中介 '同步內網資料庫到中介(psql)'
  run_job 中介 '同步中介資料庫到外網(psql)'
  run_job 外網 '擷取外網AD資料(B01ROOT)'
  run_job 外網 '擷取外網AD資料(BELROOT)'
  run_job 外網 '比對內外網AD資料差異並同步至外網AD'
  run_job 外網 '比對內外網AD密碼差異並同步至外網AD'
  run_job 外網 '比對資料刪除外網資料庫與AD中已不存在的人員'
  run_job 中介 '同步外網資料庫到中介(psql)'
  run_job 中介 '同步中介資料庫到內網(psql)'
  # 901/902（群組成員校正）正式環境沒有排程，不跑；內網 AD 只由內網管理程式異動
  # 206 的來源是外網 details：重新掃描外網 AD，讓 details 反映 202/203 剛寫入的結果
  run_job 外網 '擷取外網AD資料(B01ROOT)'
  run_job 外網 '擷取外網AD資料(BELROOT)'
  run206
  run205
}

# ---------- 傾印 ----------
ldump() {  # $1=容器 $2=URI $3=bind DN $4=密碼 $5=base $6=輸出
  # shellcheck disable=SC2086
  docker exec -e LDAPTLS_REQCERT=never "$1" ldapsearch -LLL -o ldif-wrap=no -E pr=500/noprompt -H "$2" \
    -D "$3" -w "$4" -b "$5" "$DUMP_FILTER" $DUMP_ATTRS > "$6" 2> "$6.err"
}
dump_all() {
  ldump adsync-samba-in-1 ldaps://127.0.0.1 "$IN_ADMIN" "$IN_ADMIN_PW" "OU=MOF,$IN" "$RD/in.ldif"
  ldump adsync-samba-ex-1 "ldaps://$PROXY:636" "$EX_U" "$EX_PW" "OU=MOF,$EX" "$RD/ex.ldif"
  ldump adsync-samba-mirror-1 "ldaps://$PROXY:2636" "$MI_U" "$MI_PW" "OU=MOF,$MI" "$RD/mirror.ldif"
  ldump adsync-samba-trans-1 "ldaps://$PROXY:1636" "$TR_U" "$TR_PW" "$TR_MOF" "$RD/trans.ldif"
  if pc_on; then
    ldump adsync-samba-pc-1 "ldaps://$PROXY_IN:2636" "$PC_U" "$PC_PW" "OU=MOF,$PC" "$RD/pc.ldif"
    docker exec adsync-pg-in-1 psql -U inidm -d idmdb -At -F'|' -c "select mirror, samaccountname, left(coalesce(unicodepwd_hash,''),12), pwdlastset
        from inidm.connector_space_ad_person_mirror_pwd order by 1, 2" > "$RD/db_mirror_pwd.tsv" 2>/dev/null
  fi
  docker exec adsync-pg-in-1 psql -U inidm -d idmdb -At -F'|' -c "select cn, coalesce(extensionattribute1,''), coalesce(objectguid,''),
      case when coalesce(unicodepwd,'')='' then 0 else 1 end from inidm.connector_space_ad_person_details where placeholder='inner'" > "$RD/db_in.tsv" 2>/dev/null
  docker exec adsync-pg-ex-1 psql -U exidm -d idmdb -At -F'|' -c "select cn, coalesce(extensionattribute1,''), coalesce(objectguid,''),
      case when coalesce(unicodepwd,'')='' then 0 else 1 end, dn from exidm.connector_space_ad_person_external_details where placeholder='external'" > "$RD/db_ext.tsv" 2>/dev/null
  docker exec adsync-pg-ex-1 psql -U exidm -d idmdb -At -F'|' -c "select cn, coalesce(objectguid,''),
      case when coalesce(unicodepwd,'')='' then 0 else 1 end from exidm.connector_space_ad_person_details where placeholder='external'" > "$RD/db_det.tsv" 2>/dev/null
  cp -f "$EXCLUDE_FILE" "$RD/exclude.txt" 2>/dev/null || : > "$RD/exclude.txt"
}

# ---------- bind（以 sAMAccountName@網域 登入，各台 AD 都在自己的容器內連 127.0.0.1）----------
do_binds() {
  [ -f "$RD/bind-req.txt" ] || return 0
  local side u want pw c realm got
  while read -r side u want; do
    pw=$(pw_get "$u")
    case $side in
      in) c=adsync-samba-in-1; realm=INTBCA.GOV.TW ;;
      ex) c=adsync-samba-ex-1; realm=ENTBCA.GOV.TW ;;
      mirror) c=adsync-samba-mirror-1; realm=MIRROR.GOV.TW ;;
      trans) c=adsync-samba-trans-1; realm=FIA.GOV.TW ;;
      pc) c=adsync-samba-pc-1; realm=PC.GOV.TW ;;
    esac
    if [ -n "$pw" ] && docker exec -e LDAPTLS_REQCERT=never "$c" ldapwhoami -H ldaps://127.0.0.1 \
        -D "$u@$realm" -w "$pw" >/dev/null 2>&1; then got=ok; else got=fail; fi
    echo "$side $u $got $want" >> "$RD/binds.txt"
  done < "$RD/bind-req.txt"
}

# ---------- 環境準備 ----------
wait_ldap() {  # $1=容器 $2=bind DN $3=密碼
  local i
  for i in $(seq 1 60); do
    docker exec -e LDAPTLS_REQCERT=never "$1" ldapwhoami -H ldaps://127.0.0.1 -D "$2" -w "$3" >/dev/null 2>&1 && return 0
    sleep 5
  done
  echo "timeout: $1"; return 1
}
reset_samba() {  # $1=服務 $2=要建立的 OU（不含 domain 的寫法給 samba-tool）
  docker compose rm -sf "$1" >/dev/null 2>&1
  docker run --rm -v "$PWD:/w" -w /w docker.io/library/alpine:3.20 sh -c "mkdir -p volumes/$1 && find volumes/$1 -mindepth 1 -delete"
  tools/wait-samba.sh "$1" | head -3
  docker exec "adsync-$1-1" samba-tool ou create "$2" 2>&1 | tail -1
}
up_interceptor_in() {
  docker compose --profile pwd up -d interceptor-in >/dev/null 2>&1
  local i code
  for i in $(seq 1 60); do
    code=$(docker exec adsync-interceptor-in-1 curl -s -o /dev/null -w '%{http_code}' http://127.0.0.1:3888/adws/status 2>/dev/null)
    [ -n "$code" ] && [ "$code" != 000 ] && { echo "interceptor-in http $code"; return 0; }
    sleep 3
  done
  echo "interceptor-in timeout"; return 1
}
# 內網 PC 用新 AD 的周邊：鏡像密碼表、ldap-proxy-in、interceptor-pc（samba-pc 需已啟動）
up_pc() {
  # pg-in 由快照還原：每次重建鏡像密碼表（正式環境為 production/sql/idm_in.ddl 最後一段）
  docker exec adsync-pg-in-1 psql -U inidm -d idmdb -q -v ON_ERROR_STOP=1 -c "
    create table if not exists inidm.connector_space_ad_person_mirror_pwd (
      mirror varchar(256) not null, samaccountname varchar(256) not null, unicodepwd varchar(256),
      unicodepwd_hash varchar(256), pwdlastset timestamptz,
      constraint connector_space_ad_person_mirror_pwd_pk primary key (mirror, samaccountname));
    truncate inidm.connector_space_ad_person_mirror_pwd;" || return 1
  docker run --rm -v "$PWD/volumes:/v" docker.io/library/alpine:3.20 sh -c \
    "mkdir -p /v/interceptor-pc && find /v/interceptor-pc -mindepth 1 -delete && chown 1000:1000 /v/interceptor-pc"
  docker compose --profile pc up -d ldap-proxy-in > /dev/null 2>&1
  docker compose --profile pc up -d --force-recreate interceptor-pc > /dev/null 2>&1
  local i p code
  for i in $(seq 1 60); do
    p=$(docker logs adsync-ldap-proxy-in-1 2>&1 | grep -c '^listening')
    code=$(docker exec adsync-interceptor-pc-1 curl -s -o /dev/null -w '%{http_code}' http://127.0.0.1:3888/adws/status 2>/dev/null)
    [ "$p" -ge 2 ] && [ -n "$code" ] && [ "$code" != 000 ] && { echo "ldap-proxy-in ready, interceptor-pc http $code"; return 0; }
    sleep 3
  done
  echo "timeout: ldap-proxy-in listeners=$p interceptor-pc http=$code"; return 1
}

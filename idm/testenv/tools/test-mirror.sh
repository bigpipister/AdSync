#!/bin/bash
# ADWS206X 外網鏡像測試：來源 = 外網 DB details(placeholder=external，含 interceptor-ex 回寫的密碼)，
# 鏡像 = samba-trans (DC=fia,DC=gov,DC=tw)，經 ldap-proxy:1636（Samba 不收 userParameters）
#   tools/test-mirror.sh
# 需先有外網回寫的密碼：tools/test-trans.sh（設密碼）→ tools/test-pwd-ex.sh（203 改外網 AD 並回寫）
# 1. 建立鏡像；第二次執行應無異動
# 2. 製造落差：外網 AD 改「密碼永不過期」、鏡像設到期日、sn 為空時鏡像 sAMAccountName 被改 → 應被修正，之後再無異動
# 3. 以同一組密碼登入外網 AD 與鏡像 AD，兩邊結果應一致
# 4. 刪除：模擬外網 204 刪除帳號（details 刪掉該列）→ -removeaduser false 不刪；依 removeuser 設定（B01ex 為開啟）則刪除
cd "$(dirname "$0")/.."
C=adsync-samba-trans-1
D='DC=fia,DC=gov,DC=tw'
MOF="OU=MOF,$D"
U="CN=TRANSIDMAdmin,OU=AP,$D"
P='1qaz@WSX3edc'
EXU='CN=CHTIDMAdmin,OU=ap,DC=entbca,DC=gov,DC=tw'
BASEDN='OU=MOF,DC=entbca,DC=gov,DC=tw'
mkdir -p logs
pex() { docker exec adsync-pg-ex-1 psql -U exidm -d idmdb -Atc "$1" 2>/dev/null; }
mq() { docker exec -e LDAPTLS_REQCERT=never "$C" ldapsearch -LLL -o ldif-wrap=no -H ldaps://10.22.242.40 -D "$U" -w "$P" -b "$MOF" "$@" 2>/dev/null; }
mm() { docker exec -i -e LDAPTLS_REQCERT=never "$C" ldapmodify -H ldaps://10.22.242.40 -D "$U" -w "$P" 2>&1 | grep -v '^$'; }
xm() { docker exec -i -e LDAPTLS_REQCERT=never adsync-samba-ex-1 ldapmodify -H ldaps://10.22.242.39 -D "$EXU" -w "$P" 2>&1 | grep -v '^$'; }

tools/up-proxy.sh || exit 1
echo "== reset mirror AD (samba-trans)"
docker compose rm -sf samba-trans >/dev/null 2>&1
docker run --rm -v "$PWD:/w" -w /w docker.io/library/alpine:3.20 sh -c "mkdir -p volumes/samba-trans && find volumes/samba-trans -mindepth 1 -delete"
tools/wait-samba.sh samba-trans | tail -1
docker exec "$C" samba-tool ou create "$MOF" 2>&1 | tail -1
docker compose --profile proxy rm -sf interceptor-ex ldap-proxy >/dev/null 2>&1   # 清掉代理中 samba-trans 舊的代管值
tools/up-proxy.sh || exit 1

cnt() { grep -c "$1" "$log"; }
run206() {  # $1=標籤 $2...=額外的 job 參數（例：-removeaduser false）
  local tag=$1; shift
  log="logs/$(date +%Y%m%d-%H%M%S)_B01_ex_ADWS206X_$tag.log"
  docker exec -u jenkins -w /var/jenkins_home adsync-jenkins-1 java -jar \
    -Dspring.config.additional-location=/var/jenkins_home/activedirectory_sync/application-B01ex.yml \
    -Dkms.client.jceks.name=/var/jenkins_home/activedirectory_sync/adws.jceks \
    -Dactivedirectory.service.mirrors.m1.enabled=true \
    -Dactivedirectory.service.mirrors.m1.domaindn="$D" \
    -Dactivedirectory.service.mirrors.m1.upndomain=@fia.gov.tw \
    -Dactivedirectory.service.mirrors.m1.ldap.host=10.22.242.41 \
    -Dactivedirectory.service.mirrors.m1.ldap.port=1636 \
    -Dactivedirectory.service.mirrors.m1.ldap.username="$U" \
    -Dactivedirectory.service.mirrors.m1.ldap.password="$P" \
    /var/jenkins_home/activedirectory_sync/cht-activedirectory-sync-connector-1.0.jar \
    -name ADWS206X -mirror m1 -basedn "$BASEDN" "$@" > "$log" 2>&1
  local rc=$?
  printf '## 206 [%s] exit=%s  add ou/group/person=%s/%s/%s  move=%s  modify ou/group/person=%s/%s/%s  password=%s  member +/-=%s/%s  delete=%s  errors=%s\n' \
    "$tag" "$rc" "$(cnt ') Add ou ')" "$(cnt ') Add group ')" "$(cnt ') Add person ')" "$(cnt ') Move ')" \
    "$(cnt ') Modify ou ')" "$(cnt ') Modify group ')" "$(cnt ') Modify person ')" "$(cnt ') Change password ')" \
    "$(cnt ') Add member ')" "$(cnt ') Remove member ')" "$(cnt ') Delete ')" "$(grep ' ERROR ' "$log" | grep -vc LevelChange)"
  grep -E 'Modify person <|extra attributes|\) Delete |removeuser.enabled is false|over max limit' "$log" | sed -E 's/^.*\] [^:]+: +/   /' | cut -c1-200 | head -6
  grep -E ' ERROR ' "$log" | grep -v LevelChange | sed -E 's/^.*\] [^:]+: +/   ERR /' | cut -c1-200 | sort | uniq -c | head -5
}

echo "================ 1) 建立鏡像，再跑一次應無異動"
run206 run1
run206 run2

# 有外網回寫密碼的帳號（鏡像只會建立這些）
mapfile -t users < <(pex "select samaccountname from exidm.connector_space_ad_person_details
                          where placeholder='external' and unicodepwd is not null and dn ilike '%$BASEDN' order by cn")
echo "   帳號（有回寫密碼）: ${users[*]}  鏡像帳號數: $(mq '(objectClass=user)' dn | grep -c '^dn:')"
[ ${#users[@]} -ge 4 ] || { echo "需要至少 4 個有回寫密碼的帳號（先跑 tools/test-trans.sh、tools/test-pwd-ex.sh）"; exit 1; }
A=${users[0]}; B=${users[1]}; S=${users[2]}; X=${users[3]}
dnof() { mq "(sAMAccountName=$1)" dn | sed -n 's/^dn: //p'; }

echo "================ 2) 製造落差"
exdn=$(pex "select dn from exidm.connector_space_ad_person_details where placeholder='external' and samaccountname='$A'")
cur=$(pex "select useraccountcontrol from exidm.connector_space_ad_person_details where placeholder='external' and samaccountname='$A'")
newuac=66048; [ "$cur" = 66048 ] && newuac=512   # 每次都切換，確保產生落差
echo "   [A] 外網 AD $A userAccountControl $cur → $newuac（66048 = 密碼永不過期）"
printf 'dn: %s\nchangetype: modify\nreplace: userAccountControl\nuserAccountControl: %s\n' "$exdn" "$newuac" | xm | tail -1
for j in '擷取外網AD資料(B01ROOT)' '擷取外網AD資料(BELROOT)'; do
  echo "   $(LDAP_PROXY=10.22.242.41 tools/run-job.sh B01 外網 "$j" 2>&1 | grep -oE 'exit=[0-9]+') $j"
done
echo "   來源 $A userAccountControl: $(pex "select useraccountcontrol from exidm.connector_space_ad_person_details where placeholder='external' and samaccountname='$A'")"
echo "   [B] 鏡像 $B 設到期日（來源永不到期）"
printf 'dn: %s\nchangetype: modify\nreplace: accountExpires\naccountExpires: 133000000000000000\n' "$(dnof "$B")" | mm | tail -1
echo "   [S] 來源 $S 的 sn 設為空（DB），鏡像 sAMAccountName 改成 ${S}x"
pex "update exidm.connector_space_ad_person_details set sn = null where placeholder='external' and samaccountname='$S'" >/dev/null
printf 'dn: %s\nchangetype: modify\nreplace: sAMAccountName\nsAMAccountName: %sx\n' "$(dnof "$S")" "$S" | mm | tail -1
show() {  # 每個帳號一行：cn / sAMAccountName / userAccountControl / accountExpires
  for cn in $A $B $S; do
    mq "(cn=$cn)" sAMAccountName userAccountControl accountExpires | awk -v cn="$cn" '
      /^sAMAccountName:/ {s=$2} /^userAccountControl:/ {u=$2} /^accountExpires:/ {e=$2}
      END {printf "     %-8s sAMAccountName=%-9s userAccountControl=%-6s accountExpires=%s\n", cn, s, u, (e==""?"(無)":e)}'
  done
}
echo "   鏡像修正前:"; show

echo "================ 3) 206 應修正上述三項，之後再跑無異動"
run206 run3
echo "   鏡像修正後:"; show
run206 run4

echo "================ 4) 同一組密碼登入外網 AD 與鏡像 AD"
for u in "${users[@]}"; do
  for pw in 'Trans#Pass2026' 'Pwd\Test#2026'; do
    ex=$(docker exec -e LDAPTLS_REQCERT=never adsync-samba-ex-1 ldapwhoami -H ldaps://10.22.242.39 -D "$(pex "select dn from exidm.connector_space_ad_person_details where placeholder='external' and samaccountname='$u'")" -w "$pw" >/dev/null 2>&1 && echo OK || echo NG)
    mi=$(docker exec -e LDAPTLS_REQCERT=never "$C" ldapwhoami -H ldaps://10.22.242.40 -D "$(dnof "$u")" -w "$pw" >/dev/null 2>&1 && echo OK || echo NG)
    [ "$ex$mi" = NGNG ] && continue
    printf '   %-8s 外網AD=%s 鏡像AD=%s %s\n' "$u" "$ex" "$mi" "$([ "$ex" = "$mi" ] && echo 一致 || echo '<< 不一致')"
  done
done

echo "================ 5) 刪除：外網 details 已沒有 $X（模擬外網 204 刪除）"
echo "   delete details row: $(pex "delete from exidm.connector_space_ad_person_details where placeholder='external' and samaccountname='$X' returning cn")"
run206 del-off -removeaduser false
echo "   鏡像 $X: $(mq "(cn=$X)" dn | grep -c '^dn:')（removeuser 關閉，應仍為 1）"
run206 del-on
echo "   鏡像 $X: $(mq "(cn=$X)" dn | grep -c '^dn:')（removeuser 開啟，應為 0）"
run206 del-again
echo "   （下一輪外網 201 掃描會因 AD 仍有 $X 而重新寫回 details）"

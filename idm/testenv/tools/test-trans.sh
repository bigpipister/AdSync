#!/bin/bash
# ADWS205X 匯整測試：以外網 DB (B01ex, external_details) 為來源，同步到 samba-trans (DC=fia,DC=gov,DC=tw)
#   tools/test-trans.sh
# 1. 啟動 samba-trans、建立匯整 OU (transfer.mofdn)
# 2. 缺 transfer.mofdn 時應拒絕執行
# 3. 在 mofdn 外 (OU=AP) 先建一個同名帳號，驗證新增衝突寫入 event_logs
# 4. 正式執行兩次：第一次新增，第二次應無異動（新增/修改/密碼皆 0）
cd "$(dirname "$0")/.."
C=adsync-samba-trans-1
H=10.22.242.40
D='DC=fia,DC=gov,DC=tw'
MOF="OU=AHBDE,$D"
U="CN=TRANSIDMAdmin,OU=AP,$D"
P='1qaz@WSX3edc'
BASEDN='OU=MOF,DC=entbca,DC=gov,DC=tw'
# LDAP_PROXY 有設時 205 經 ldap-proxy:1636 寫入 samba-trans（拿掉 userParameters，新增才會成功）
TH=$H; TP=636
[ -n "${LDAP_PROXY:-}" ] && { TH=$LDAP_PROXY; TP=1636; }
echo "== 205 target ldap: $TH:$TP"
mkdir -p logs

# 每次都從空的匯整 AD 開始（只清內容不刪目錄：Docker Desktop 的 bind mount 綁定原目錄）
docker compose rm -sf samba-trans >/dev/null 2>&1
docker run --rm -v "$PWD:/w" -w /w docker.io/library/alpine:3.20 sh -c "mkdir -p volumes/samba-trans && find volumes/samba-trans -mindepth 1 -delete"
tools/wait-samba.sh samba-trans
docker exec "$C" samba-tool ou create "$MOF" 2>&1 | tail -1

ldq() { docker exec -e LDAPTLS_REQCERT=never "$C" ldapsearch -LLL -o ldif-wrap=no -H "ldaps://$H:636" -D "$U" -w "$P" "$@" 2>/dev/null; }
pex() { docker exec adsync-pg-ex-1 psql -U exidm -d idmdb -Atc "$1" 2>/dev/null; }

run205() {  # $1=標籤 $2...=額外 -D 參數
  local tag=$1; shift
  local log="logs/$(date +%Y%m%d-%H%M%S)_B01_ex_ADWS205X_$tag.log"
  docker exec -u jenkins -w /var/jenkins_home adsync-jenkins-1 java -jar \
    -Dspring.config.additional-location=/var/jenkins_home/activedirectory_sync/application-B01ex.yml \
    -Dkms.client.jceks.name=/var/jenkins_home/activedirectory_sync/adws.jceks \
    -Dactivedirectory.service.transfer.enabled=true \
    -Dactivedirectory.service.transfer.domaindn="$D" \
    -Dactivedirectory.service.transfer.upndomain=@fia.gov.tw \
    -Dactivedirectory.service.transfer.ldap.host=$TH \
    -Dactivedirectory.service.transfer.ldap.port=$TP \
    -Dactivedirectory.service.transfer.ldap.username="$U" \
    -Dactivedirectory.service.transfer.ldap.password="$P" \
    "$@" \
    /var/jenkins_home/activedirectory_sync/cht-activedirectory-sync-connector-1.0.jar \
    -name ADWS205X -basedn "$BASEDN" > "$log" 2>&1
  echo "## 205 [$tag] exit=$? log=$log"
  grep -E 'Person to be added|Target ActiveDirectory person size|Source person size|is not configured|新增帳號衝突' "$log" | cut -c1-260 | sort | uniq -c | head -8
  echo "   status_logs: $(pex "select health from exidm.status_logs where jobname='trans' order by startdatetime desc limit 1")  event_logs(trans): $(pex "select count(*) from exidm.event_logs where jobname='trans'")"
  grep -E ' ERROR ' "$log" | sed -E 's/^.{0,40}ERROR//' | cut -c1-200 | sort | uniq -c | sort -rn | head -5
}

echo "================ 1) 缺 transfer.mofdn：應拒絕執行"
run205 no-mofdn

echo "================ 1.5) 準備有密碼的來源帳號（205 只新增有 unicodepwd 的帳號）"
# 由攔截服務設密碼 → pg-in → psql job 到中介、外網 sync_details → 外網 201 掃描轉成 external_details
users=$(pex "select samaccountname from exidm.connector_space_ad_person_external_details
             where placeholder='external' and objectguid not in ('-1','-2') and extensionattribute1='1'
               and dn ilike '%$BASEDN' order by cn limit 5")
for u in $users; do tools/test-pwd.sh "$u" 'Trans#Pass2026' | grep -E '^response'; done
for j in '中介|同步內網資料庫到中介(psql)' '中介|同步中介資料庫到外網(psql)' '外網|擷取外網AD資料(B01ROOT)' '外網|擷取外網AD資料(BELROOT)'; do
  echo "   $(tools/run-job.sh B01 "${j%%|*}" "${j#*|}" 2>&1 | grep -E 'exit=' | cut -d' ' -f1-3) ${j#*|}"
done
echo "   source accounts with password: $(pex "select count(*) from exidm.connector_space_ad_person_external_details
           where placeholder='external' and objectguid not in ('-1','-2') and extensionattribute1='1'
             and unicodepwd is not null and dn ilike '%$BASEDN'")"

echo "================ 2) mofdn 外建立同名帳號 (衝突測試)"
dup=$(pex "select samaccountname from exidm.connector_space_ad_person_external_details
           where placeholder='external' and objectguid not in ('-1','-2') and extensionattribute1='1'
             and unicodepwd is not null and dn ilike '%$BASEDN' order by cn limit 1")
echo "   conflict account: $dup"
docker exec "$C" samba-tool user create "$dup" 'Dup#Pass2026' --userou=OU=AP 2>&1 | tail -1

echo "================ 3) 第一次執行"
run205 run1 -Dactivedirectory.service.transfer.mofdn="$MOF"
echo "   users under $MOF: $(ldq -b "$MOF" '(objectClass=user)' dn | grep -c '^dn:')"
echo "   conflict events: $(pex "select left(exceptioncontent,200) from exidm.event_logs where jobname='trans' and exceptioncontent like '新增帳號衝突%' limit 3")"

echo "================ 4) 第二次執行（應無新增/修改/密碼異動）"
run205 run2 -Dactivedirectory.service.transfer.mofdn="$MOF"
echo "   users under $MOF: $(ldq -b "$MOF" '(objectClass=user)' dn | grep -c '^dn:')"

echo "================ sample user"
s=$(ldq -b "$MOF" '(objectClass=user)' sAMAccountName | grep -m1 '^sAMAccountName' | cut -d' ' -f2)
ldq -b "$MOF" "(sAMAccountName=$s)" sAMAccountName userPrincipalName displayName department extensionAttribute1 extensionAttribute10 userAccountControl pwdLastSet

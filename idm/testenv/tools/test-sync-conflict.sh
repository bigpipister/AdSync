#!/bin/bash
# ADWS202X 新增衝突測試：外網 AD 的 MOF 外已有同員編帳號時，202 應略過該帳號、寫 event_logs、health 標 N，且不中斷
#   LDAP_PROXY=10.22.242.41 tools/test-sync-conflict.sh
# 做法：挑一個已同步到外網 AD、且來源有密碼的帳號，模擬成「尚未同步的新帳號」：
#   從外網 AD 的 MOF 刪除、刪掉外網 DB 的 external 掃描紀錄（201 掃描不會清掉 AD 已不存在的列）
#   再於 OU=ap（MOF 外）建同名帳號 → 202 會想新增它，新增前檢查應發現衝突
# 202 只新增來源有 unicodepwd 的帳號：先跑過 tools/test-trans.sh（會幫 5 個帳號設密碼）
cd "$(dirname "$0")/.."
C=adsync-samba-ex-1
BASEDN='OU=MOF,DC=entbca,DC=gov,DC=tw'
pex() { docker exec adsync-pg-ex-1 psql -U exidm -d idmdb -Atc "$1" 2>/dev/null; }
job() { echo "   $(tools/run-job.sh B01 "$1" "$2" 2>&1 | grep -E 'exit=' | cut -d' ' -f1-3) $2"; }

echo "== ldap: ${LDAP_PROXY:-direct (無代理：202 新增會因 userParameters 失敗)}"
# 挑兩個：第 1 個做衝突（OU=ap 先建同名），第 2 個單純重新新增（驗證新增成功）
read -r dup ok <<< "$(pex "select a.samaccountname from exidm.connector_space_ad_person_external_details a
           join exidm.connector_space_ad_person_details b on b.cn = a.cn and b.placeholder = 'external'
           where a.placeholder='external' and a.extensionattribute1='1' and a.unicodepwd is not null
             and a.objectguid not in ('-1','-2') and a.dn ilike '%$BASEDN'
             and b.objectguid not in ('-1','-2') order by a.cn limit 2" | tr '
' ' ')"
[ -n "$ok" ] || { echo "找不到 2 個已同步到外網 AD 且有密碼的帳號（先跑 tools/test-trans.sh）"; exit 1; }
for u in $dup $ok; do
  echo "== reset $u ($(pex "select dn from exidm.connector_space_ad_person_external_details where samaccountname='$u' and placeholder='external'"))"
  docker exec "$C" samba-tool user delete "$u" 2>&1 | tail -1
  echo "   delete external scan row: $(pex "delete from exidm.connector_space_ad_person_details where cn='$u' and placeholder='external' returning cn" | head -1)"
done
echo "== conflict account: $dup（OU=ap 建同名） / add account: $ok"
docker exec "$C" samba-tool user create "$dup" 'Dup#Pass2026' --userou=OU=ap 2>&1 | tail -1

ldq() { docker exec -e LDAPTLS_REQCERT=never "$C" ldapsearch -LLL -o ldif-wrap=no -H "ldaps://${LDAP_PROXY:-10.22.242.39}"           -D 'CN=CHTIDMAdmin,OU=ap,DC=entbca,DC=gov,DC=tw' -w '1qaz@WSX3edc' -b "$BASEDN" "$@" 2>/dev/null; }
run202() {
  job 外網 '擷取外網AD資料(B01ROOT)'
  job 外網 '擷取外網AD資料(BELROOT)'
  local ev0=$(pex "select count(*) from exidm.event_logs where jobname='sync'")
  local out=$(tools/run-job.sh B01 外網 '比對內外網AD資料差異並同步至外網AD' 2>&1)
  local log=$(echo "$out" | grep -o 'log=.*' | cut -d= -f2)
  echo "   202 $(echo "$out" | grep -oE 'exit=[0-9]+')  $log"
  grep -E 'Add OrganizationPerson list size|Modify OrganizationPerson list size' "$log" | sed -E 's/^.*: (\w+ OrganizationPerson)/   /'
  grep -E '新增帳號衝突' "$log" | grep ' ERROR ' | sed -E 's/^.*Service +: /   /' | cut -c1-200
  echo "   errors: $(grep -E ' ERROR ' "$log" | grep -vc LevelChange)  status_logs(sync): $(pex "select health from exidm.status_logs where jobname='sync' order by startdatetime desc limit 1")  new event_logs(sync): $(( $(pex "select count(*) from exidm.event_logs where jobname='sync'") - ev0 ))"
}

echo "================ 202 第一次（$dup 應衝突、$ok 應新增成功）"
run202
echo "   MOF 內 $dup: $(ldq "(sAMAccountName=$dup)" dn | grep -c '^dn:')（應為 0）"
echo "   MOF 內 $ok:"
ldq "(sAMAccountName=$ok)" dn sAMAccountName userPrincipalName userAccountControl userParameters extensionAttribute1 pwdLastSet | sed 's/^/     /'

echo "================ 202 第二次（重新掃描後：$ok 不應再新增，$dup 仍衝突）"
run202

#!/bin/bash
# 外網密碼回寫測試：203 改外網 AD 密碼 → (ldap-proxy 模擬外網 DC 的 DLL) → interceptor-ex 回寫 details 的 hash
#   tools/test-pwd-ex.sh
# 預期：第一次 203 改掉 hash 不同的帳號、回寫後 hash 一致；第二次 203 沒有要改的
# 需先有來源密碼（external_details.unicodepwd），例如先跑過 tools/test-trans.sh
cd "$(dirname "$0")/.."
tools/up-proxy.sh || exit 1
q() { docker exec adsync-pg-ex-1 psql -U exidm -d idmdb -Atc "$1" 2>/dev/null; }
st() {  # 外網 AD 有回寫 hash 的筆數 | 與內網來源 hash 不同的筆數
  q "select count(*) filter (where b.unicodepwd_hash is not null) || ' | ' ||
            count(*) filter (where a.unicodepwd_hash is distinct from b.unicodepwd_hash)
     from exidm.connector_space_ad_person_external_details a
     join exidm.connector_space_ad_person_details b on a.dn = b.dn and b.placeholder = 'external'
     where a.unicodepwd is not null"
}
echo "before : written-back | hash-diff = $(st)"
for n in 1 2; do
  out=$(LDAP_PROXY=10.22.242.41 tools/run-job.sh B01 外網 '比對內外網AD密碼差異並同步至外網AD' 2>&1)
  log=$(echo "$out" | grep -o 'log=.*' | cut -d= -f2)
  sleep 5   # 等 interceptor-ex 回寫
  echo "203 run$n: $(echo "$out" | grep -oE 'exit=[0-9]+')  change list: $(grep -oE 'External password change list size: [0-9]+' "$log" | grep -oE '[0-9]+$')  errors: $(grep ' ERROR ' "$log" | grep -vc LevelChange)"
  echo "   after: written-back | hash-diff = $(st)"
done
echo "-- pwd-hook (ldap-proxy)"
docker logs adsync-ldap-proxy-1 2>&1 | grep pwd-hook | tail -5 | cut -c1-200
echo "-- interceptor-ex"
docker logs adsync-interceptor-ex-1 2>&1 | grep -E 'update cn|can.t find|ERROR|Exception' | tail -5 | cut -c1-200

#!/bin/bash
# 回歸測試：新舊 sync-connector jar 從同一份初始狀態跑全部 job，比對 DB 與 AD 結果；最後測 205 與密碼攔截
#   tools/test-regression.sh <舊jar目錄> <新jar目錄>   例：jars/old jars/new
#   ONLY=new                  沿用既有 results/old，只重跑新版
#   LDAP_PROXY=10.22.242.41   外網 job 與 205 經 ldap-proxy（拿掉 Samba 不收的 userParameters），新增帳號才會成功
#   SAVE_BASE=1               以目前狀態重存 snapshots/base（預設：base 不存在才存）
# 結果：results/<old|new>${TAG}、results/compare${TAG}.txt、trans${TAG}.txt、pwd${TAG}.txt
#   TAG 預設：有 LDAP_PROXY 時為 -proxy，否則空白
cd "$(dirname "$0")/.."
old=${1:-jars/old}; new=${2:-jars/new}
J=cht-activedirectory-sync-connector-1.0.jar
TAG=${TAG-$([ -n "${LDAP_PROXY:-}" ] && echo -proxy)}
export LDAP_PROXY
log() { echo "[$(date +%T)] $*"; }

if [ "${SAVE_BASE:-}" = 1 ] || [ ! -d snapshots/base ]; then
  log "save snapshot base"
  tools/snapshot.sh save base || exit 1
fi

for v in ${ONLY:-old new}; do
  dir=$old; [ $v = new ] && dir=$new
  log "restore snapshot base"; tools/snapshot.sh restore base || exit 1
  ./adsync.sh up > /dev/null 2>&1
  [ -n "${LDAP_PROXY:-}" ] && docker compose --profile proxy up -d ldap-proxy > /dev/null 2>&1
  sleep 25
  ./adsync.sh deploy-jar "$dir/$J"
  log "run-all $v$TAG ($(md5sum "$dir/$J" | cut -c1-12))"
  tools/run-all.sh "$v$TAG" > "logs/regression-$v$TAG.txt" 2>&1
  log "done $v$TAG"
done

log "compare"
tools/compare-state.sh "results/old$TAG" "results/new$TAG" > "results/compare$TAG.txt" 2>&1
tail -1 "results/compare$TAG.txt"

log "205 transfer test"
tools/test-trans.sh > "results/trans$TAG.txt" 2>&1

log "password interceptor (new jar)"
cp -f "$new/cht-activedirectory-intercept-service-1.0.jar" app/interceptor/ 2>/dev/null && docker compose --profile pwd rm -sf interceptor-in > /dev/null 2>&1
tools/test-pwd.sh > "results/pwd$TAG.txt" 2>&1

log "ALL DONE"

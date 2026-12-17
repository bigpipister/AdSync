#!/bin/bash
# 回歸測試：新舊 sync-connector jar 從同一份初始狀態跑全部 job，比對 DB 與 AD 結果；最後測 205 與密碼攔截
#   tools/test-regression.sh <舊jar目錄> <新jar目錄>   例：jars/old jars/new
# 結果：results/old、results/new、results/compare.txt、results/trans.txt、results/pwd.txt
cd "$(dirname "$0")/.."
old=${1:-jars/old}; new=${2:-jars/new}
J=cht-activedirectory-sync-connector-1.0.jar
log() { echo "[$(date +%T)] $*"; }

# ONLY=new：沿用既有的 snapshots/base 與 results/old，只重跑新版
if [ "${ONLY:-}" != new ]; then
  log "save snapshot base"
  tools/snapshot.sh save base || exit 1
fi

for v in ${ONLY:-old new}; do
  dir=$old; [ $v = new ] && dir=$new
  if [ $v = new ]; then log "restore snapshot base"; tools/snapshot.sh restore base || exit 1; fi
  ./adsync.sh up > /dev/null 2>&1
  sleep 25
  ./adsync.sh deploy-jar "$dir/$J"
  log "run-all $v ($(md5sum "$dir/$J" | cut -c1-12))"
  tools/run-all.sh $v > "logs/regression-$v.txt" 2>&1
  log "done $v"
done

log "compare"
tools/compare-state.sh results/old results/new > results/compare.txt 2>&1
tail -1 results/compare.txt

log "205 transfer test"
tools/test-trans.sh > results/trans.txt 2>&1

log "password interceptor (new jar)"
cp -f "$new/cht-activedirectory-intercept-service-1.0.jar" app/interceptor/ 2>/dev/null && docker compose --profile pwd rm -sf interceptor-in > /dev/null 2>&1
tools/test-pwd.sh > results/pwd.txt 2>&1

log "ALL DONE"

#!/bin/bash
# 測試資料快照：讓新舊版 jar 從同一份初始狀態開始跑，方便比對
#   tools/snapshot.sh save <名稱>      停止後備份 DB 與 AD 的 volumes 到 snapshots/<名稱>
#   tools/snapshot.sh restore <名稱>   停止後以快照覆蓋 volumes，再啟動
#   tools/snapshot.sh list
# 不含 jenkins_home（job 設定不變）與 samba-trans（205 測試用，另外處理）
set -euo pipefail
cd "$(dirname "$0")/.."
VOLS="pg-in pg-ce pg-ex samba-in samba-ex"
asroot() { docker run --rm -v "$PWD:/w" -w /w docker.io/library/alpine:3.20 sh -c "$*"; }

case "${1:-}" in
  save)
    n=${2:?name}
    ./adsync.sh stop >/dev/null
    asroot "rm -rf snapshots/$n && mkdir -p snapshots/$n && for v in $VOLS; do cp -a volumes/\$v snapshots/$n/\$v; done"
    echo "saved snapshots/$n ($(asroot "du -sh snapshots/$n" | cut -f1))"   # PG 目錄 999:700，需以 root 計算
    ;;
  restore)
    n=${2:?name}
    [ -d "snapshots/$n" ] || { echo "no snapshot: $n"; exit 2; }
    ./adsync.sh stop >/dev/null
    # 保留目錄本身只換內容：Docker Desktop 的 bind mount 綁定原目錄，目錄被刪掉重建後容器會掛載失敗
    asroot "for v in $VOLS; do mkdir -p volumes/\$v && find volumes/\$v -mindepth 1 -delete && cp -a snapshots/$n/\$v/. volumes/\$v/; done"
    # 一併移除舊容器，讓 compose 以新的掛載重建；ldap-proxy 代管的值只在記憶體，AD 還原後要清掉
    docker compose rm -f pg-in pg-ce pg-ex samba-in samba-ex >/dev/null 2>&1
    docker compose --profile proxy rm -sf interceptor-ex ldap-proxy >/dev/null 2>&1
    echo "restored snapshots/$n"
    ;;
  list) ls -1 snapshots 2>/dev/null || true ;;
  *) sed -n '2,6p' "$0"; exit 1 ;;
esac

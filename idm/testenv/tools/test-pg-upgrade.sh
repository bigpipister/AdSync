#!/bin/bash
# PostgreSQL 置換測試（模擬正式：同一資料目錄，舊 image 容器 → 新 image 容器）
#   tools/test-pg-upgrade.sh <舊 image> <新 image>
#   例：tools/test-pg-upgrade.sh adsync/postgres:16.12 adsync/postgres:16
cd "$(dirname "$0")/.."
OLD=${1:?old image}; NEW=${2:?new image}
SVCS="pg-in pg-ce pg-ex"
asroot() { docker run --rm -v "$PWD:/w" -w /w docker.io/library/alpine:3.20 sh -c "$*"; }
owner() { case $1 in pg-in) echo inidm;; pg-ce) echo ceidm;; pg-ex) echo exidm;; esac; }
waitpg() { for i in $(seq 1 60); do docker exec "adsync-$1-1" pg_isready -q 2>/dev/null && return 0; sleep 2; done; return 1; }
# 每張表的實際筆數（全 schema）
counts() {
  local s; s=$(owner "$1")
  docker exec "adsync-$1-1" psql -U "$s" -d idmdb -Atc "select table_name||'='||(xpath('/row/c/text()', query_to_xml('select count(*) as c from '||table_schema||'.'||quote_ident(table_name), false, true, '')))[1]::text from information_schema.tables where table_schema='$s' and table_type='BASE TABLE' order by 1"
}
mkdir -p logs export

echo "== [0] 置換前狀態"
for s in $SVCS; do
  PG_IMAGE=$OLD docker compose up -d $s >/dev/null 2>&1
  waitpg $s
  echo "  $s image=$(docker inspect -f '{{.Config.Image}}' adsync-$s-1) version=$(docker exec adsync-$s-1 psql -U $(owner $s) -d idmdb -Atc 'show server_version')"
  counts $s > logs/pg-counts-before-$s.txt
done

echo "== [1] 備份資料目錄（同正式：停 DB 後 tar）"
PG_IMAGE=$OLD docker compose stop $SVCS >/dev/null 2>&1
asroot "tar -czpf export/pg-volumes-before-upgrade.tgz -C volumes pg-in pg-ce pg-ex" && ls -lh export/pg-volumes-before-upgrade.tgz | awk '{print "  "$5, $NF}'

echo "== [2] 換 image 重建容器（資料目錄不動）"
PG_IMAGE=$NEW docker compose up -d --force-recreate $SVCS 2>&1 | grep -vE '^\s*$' | tail -3
for s in $SVCS; do
  waitpg $s || { echo "  $s 啟動失敗"; docker logs --tail 30 adsync-$s-1; exit 1; }
done

echo "== [3] 啟動後檢查"
fail=0
for s in $SVCS; do
  o=$(owner $s)
  echo "-- $s"
  echo "  image=$(docker inspect -f '{{.Config.Image}}' adsync-$s-1) version=$(docker exec adsync-$s-1 psql -U $o -d idmdb -Atc 'show server_version')"
  echo "  log 錯誤(FATAL/PANIC/ERROR/mismatch): $(docker logs adsync-$s-1 2>&1 | grep -cE 'FATAL|PANIC|ERROR|collation version')"
  docker logs adsync-$s-1 2>&1 | grep -E 'FATAL|PANIC|ERROR|collation version' | head -3 | sed 's/^/    /'
  echo "  collation 警告: $(docker exec adsync-$s-1 psql -U $o -d idmdb -Atc 'select 1' 2>&1 | grep -c 'collation version mismatch')"
  counts $s > logs/pg-counts-after-$s.txt
  if diff -q logs/pg-counts-before-$s.txt logs/pg-counts-after-$s.txt >/dev/null; then
    echo "  資料筆數: 一致（$(wc -l < logs/pg-counts-after-$s.txt) 張表，$(awk -F= '{t+=$2} END{print t}' logs/pg-counts-after-$s.txt) 筆）"
  else echo "  資料筆數: 不一致"; diff logs/pg-counts-before-$s.txt logs/pg-counts-after-$s.txt | sed 's/^/    /'; fail=1; fi
  # 16.16 release note 建議 REINDEX 的索引類型：bpchar btree / GIN / gist_trgm_ops
  echo "  16.16 建議重建的索引: $(docker exec adsync-$s-1 psql -U $o -d idmdb -Atc "
    select count(*) from pg_index i join pg_class c on c.oid=i.indexrelid join pg_am a on a.oid=c.relam
    join pg_namespace n on n.oid=c.relnamespace
    where n.nspname not in ('pg_catalog','information_schema','pg_toast')
      and (a.amname='gin' or exists (select 1 from pg_attribute t where t.attrelid=i.indrelid and t.attnum = any(i.indkey) and t.atttypid='bpchar'::regtype and t.atttypmod<0)
           or exists (select 1 from pg_opclass oc where oc.oid = any(i.indclass) and oc.opcname like '%trgm%'))")"
  su=$(docker exec adsync-$s-1 psql -U $o -d idmdb -Atc "select rolname from pg_roles where rolsuper order by 1 limit 1")
  t0=$(date +%s); r=$(docker exec adsync-$s-1 psql -U $su -d idmdb -Atc 'REINDEX DATABASE idmdb' 2>&1)
  echo "  REINDEX DATABASE idmdb ($su): ${r:-OK} ($(( $(date +%s)-t0 ))s)"
done

echo "== [4] 程式功能：完整 B01 流程"
tools/run-flow.sh > logs/pg-upgrade-flow.log 2>&1
sed -n '/SUMMARY/,$p' logs/pg-upgrade-flow.log
echo "== [5] 同步結果"
tools/verify.sh 2>&1 | head -16
echo "== [6] 密碼攔截服務（寫入 pg-in）"
tools/test-pwd.sh
echo "== [7] 容器內 DB 連線數 / 最近錯誤"
for s in $SVCS; do
  echo "  $s errors after flow: $(docker logs adsync-$s-1 2>&1 | grep -cE 'FATAL|PANIC|ERROR')"
  docker logs adsync-$s-1 2>&1 | grep -E 'FATAL|PANIC|ERROR' | sort | uniq -c | sort -rn | head -3 | cut -c1-200 | sed 's/^/    /'
done
echo "== [8] GCB（新 image）"
tools/check-gcb.sh "$NEW" | sed -n '2,20p'
exit $fail

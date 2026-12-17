#!/bin/bash
# 傾印目前 DB 與 AD 狀態到 <輸出目錄>，供新舊版比對（tools/compare-state.sh）
#   tools/dump-state.sh <輸出目錄>
# DB：每個表的筆數，以及排除時間欄位後的內容（排序）；log 類表另外依 job/結果彙總
# AD：samba-in / samba-ex 的 OU=MOF 底下物件，排除每次執行必然不同的屬性（時間、USN、GUID、SID…）
set -uo pipefail
cd "$(dirname "$0")/.."
out=${1:?output dir}
mkdir -p "$out/db" "$out/ad"

q() { docker exec "adsync-$1-1" psql -U "$2" -d idmdb -Atc "$3" 2>/dev/null; }

TABLES="connector_space_ad_person_details connector_space_ad_group_details connector_space_ad_organizationalunit_details
connector_space_ad_person_sync_details connector_space_ad_group_sync_details connector_space_ad_organizationalunit_sync_details
connector_space_ad_person_external_details connector_space_ad_group_external_details connector_space_ad_organizationalunit_external_details"

for z in "pg-in inidm" "pg-ce ceidm" "pg-ex exidm"; do
  set -- $z; c=$1; u=$2
  for t in $TABLES; do
    exists=$(q "$c" "$u" "select 1 from information_schema.tables where table_schema='$u' and table_name='$t'")
    [ "$exists" = 1 ] || continue
    # 排除時間型別欄位（AD 異動時間、密碼時間每次執行都不同）
    cols=$(q "$c" "$u" "select string_agg(quote_ident(column_name), ',' order by ordinal_position) from information_schema.columns
                       where table_schema='$u' and table_name='$t' and data_type not like 'timestamp%' and data_type <> 'date'")
    q "$c" "$u" "select count(*) from $u.$t" > "$out/db/$c.$t.count"
    docker exec "adsync-$c-1" psql -U "$u" -d idmdb -Atc "copy (select $cols from $u.$t) to stdout" 2>/dev/null \
      | LC_ALL=C sort > "$out/db/$c.$t.rows"
  done
  # log 類表：只比彙總（訊息內含時間與 stack trace 行號）
  q "$c" "$u" "select region||' | '||jobname||' | '||coalesce(dn,'')||' | '||coalesce(health,'') from $u.status_logs order by 1" > "$out/db/$c.status_logs.sum"
  q "$c" "$u" "select region||' | '||jobname||' | '||count(*) from $u.event_logs group by region, jobname order by 1" > "$out/db/$c.event_logs.sum"
  q "$c" "$u" "select region||' | '||jobname||' | '||left(regexp_replace(exceptioncontent, E'[\\n\\r\\t]+', ' ', 'g'), 300) from $u.event_logs order by 1" > "$out/db/$c.event_logs.msg"
  q "$c" "$u" "select coalesce(region,'')||' | '||coalesce(activitydisplayname,'')||' | '||coalesce(result,'')||' | '||count(*) from $u.audit_logs group by region, activitydisplayname, result order by 1" > "$out/db/$c.audit_logs.sum"
done

# AD
dump_ad() {  # $1=容器 $2=host $3=domaindn $4=bind dn $5=bind pass $6=輸出檔
  docker exec -e LDAPTLS_REQCERT=never "$1" ldapsearch -LLL -o ldif-wrap=no -H "ldaps://$2:636" -D "$4" -w "$5" \
    -b "OU=MOF,$3" '(objectClass=*)' '*' 2>/dev/null | python3 -c '
import sys
SKIP = {"whenchanged","whencreated","usnchanged","usncreated","objectguid","objectsid","pwdlastset","badpasswordtime",
        "badpwdcount","lastlogon","lastlogoff","lastlogontimestamp","logoncount","lockouttime","dscorepropagationdata",
        "instancetype","objectcategory","distinguishedname","name","codepage","countrycode","accountexpires_raw"}
entries, cur = [], None
for line in sys.stdin.read().split("\n"):
    if not line.strip():
        if cur: entries.append(cur); cur = None
        continue
    k, _, v = line.partition(":")
    if k.lower() == "dn":
        cur = {"dn": v.strip().lstrip(":").strip().lower(), "attrs": []}
    elif cur is not None and k.lower() not in SKIP:
        cur["attrs"].append(k.lower() + ":" + v)
if cur: entries.append(cur)
for e in sorted(entries, key=lambda e: e["dn"]):
    print("dn: " + e["dn"])
    for a in sorted(e["attrs"]): print("  " + a)
' > "$6"
}
dump_ad adsync-samba-in-1 10.23.88.105 'DC=intbca,DC=gov,DC=tw' 'CN=B01IDMAdmin2,OU=AP,DC=intbca,DC=gov,DC=tw' '1qaz@WSX' "$out/ad/samba-in.ldif"
dump_ad adsync-samba-ex-1 10.22.242.39 'DC=entbca,DC=gov,DC=tw' 'CN=CHTIDMAdmin,OU=ap,DC=entbca,DC=gov,DC=tw' '1qaz@WSX3edc' "$out/ad/samba-ex.ldif"

echo "dumped to $out"
for f in "$out"/db/*.count; do printf '  %-75s %s\n' "$(basename "$f" .count)" "$(cat "$f")"; done
for f in "$out"/ad/*.ldif; do printf '  %-75s %s entries\n' "$(basename "$f")" "$(grep -c '^dn:' "$f")"; done

#!/bin/bash
# 端到端測試：內網 AD 每輪只做一種異動，跑完整流程後驗證外網 AD、鏡像 AD (206)、匯整 AD (205)
#   tools/e2e/e2e.sh                     從 snapshots/base 還原、重建鏡像與匯整 AD，跑全部情境
#   tools/e2e/e2e.sh --list              列出情境
#   E2E_JAR=jars/new/x.jar               測試前換 sync jar（預設用目前部署的）
#   RUN=results/e2e/<目錄> FROM=<情境>   不重建環境，接著某次執行從指定情境繼續跑
#   ONLY="p1-title p1-sn"                只跑指定情境（仍會先跑初始同步，除非有 RUN）
#   E2E_PC=1                             加測內網 PC 用新 AD（samba-pc）：每輪多跑內網 203 回寫、內網 206，
#                                        並在原有情境之後加跑 pc-* 情境（密碼落地與回寫）
# 每輪：內網 201(B01ROOT/BELROOT) → 內網 204 標記 → psql 到外網 → 外網 201 → 202 → 203 → 204
#       → psql 回內網 → 外網重新掃描 → 206 → 205 → 傾印各台 AD 與 DB → check.py
# 結果：$RUN/<序號>-<情境>/report.txt，總表 $RUN/summary.txt
cd "$(dirname "$0")/../.."
. tools/e2e/lib.sh
. tools/e2e/scenarios.sh
pc_on && SCENARIOS+=("${PC_SCENARIOS[@]}")

if [ "${1:-}" = --list ]; then
  # 只取說明：把會改 AD 的動作換成空函式
  inldif() { cat >/dev/null; }; inldb() { cat >/dev/null; }; intool() { :; }; inpwd() { :; }; pcpwd() { :; }
  exclude_add() { :; }; exclude_del() { :; }
  for s in "${SCENARIOS[@]}"; do
    RD=$(mktemp -d); "s_$s" >/dev/null 2>&1
    printf '%-22s %s\n' "$s" "$(cat "$RD/desc.txt" 2>/dev/null)"; rm -rf "$RD"
  done
  exit 0
fi

setup() {
  log "restore snapshots/base"
  tools/snapshot.sh restore base || return 1
  ./adsync.sh up >/dev/null 2>&1
  wait_ldap adsync-samba-in-1 "$IN_ADMIN" "$IN_ADMIN_PW" || return 1
  wait_ldap adsync-samba-ex-1 "$EX_U" "$EX_PW" || return 1
  rm -f "$EXCLUDE_FILE"
  log "reset 匯整 AD (samba-trans) / 鏡像 AD (samba-mirror)"
  reset_samba samba-trans "$TR_MOF"
  reset_samba samba-mirror "OU=MOF,$MI"
  # 代理代管的值只在記憶體：AD 還原、重建後要重啟（interceptor-ex 共用代理的網路，一併重建）
  docker compose --profile proxy rm -sf interceptor-ex ldap-proxy >/dev/null 2>&1
  tools/up-proxy.sh || return 1
  up_interceptor_in || return 1
  if pc_on; then
    log "reset 內網 PC 用新 AD (samba-pc)"
    docker compose --profile pc rm -sf interceptor-pc ldap-proxy-in >/dev/null 2>&1
    reset_samba samba-pc "OU=MOF,$PC"
    wait_ldap adsync-samba-pc-1 "$PC_U" "$PC_PW" || return 1
    up_pc || return 1
  fi
  [ -n "${E2E_JAR:-}" ] && ./adsync.sh deploy-jar "$E2E_JAR"
  log "jar $(md5sum $APPDIR/cht-activedirectory-sync-connector-1.0.jar | cut -c1-12)"
}

# 一輪：$1=序號 $2=情境（init = 初始同步，不做異動）
round() {
  local n=$1 s=$2
  RD="$RUN/$(printf '%02d' "$n")-$s"
  rm -rf "$RD"; mkdir -p "$RD"
  log "==== $n $s"
  if [ "$s" = init ]; then
    desc "初始同步（建立鏡像 AD、匯整 AD；不檢查操作數量）"; touch "$RD/no-op-check"
  else
    "s_$s"
  fi
  echo "   $(cat "$RD/desc.txt")"
  [ -n "$KNOWN_OPS" ] && cp "$KNOWN_OPS" "$RD/known-ops.json"
  pipeline
  do_binds
  dump_all
  local res
  python3 tools/e2e/check.py "$RD" "${PREV:--}" "${BASE:--}" > "$RD/check.out" 2>&1; res=$?
  [ -f "$RD/action-failed" ] && { res=1; sed -i "1s/^PASS/FAIL/" "$RD/report.txt"; sed 's/^/  ✗ 內網異動失敗：/' "$RD/action-failed" >> "$RD/report.txt"; }
  head -1 "$RD/report.txt" | sed 's/^/   /'
  grep '✗' "$RD/report.txt" | head -12 | sed 's/^/   /'
  printf '%02d %-22s %s  %s\n' "$n" "$s" "$(head -1 "$RD/report.txt" | cut -d' ' -f1)" "$(cat "$RD/desc.txt")" >> "$RUN/summary.txt"
  PREV=$RD
  # 初始同步那輪的 ERROR 當基準；第一次「無異動」那輪若有操作（初始資料本身不冪等）也列為已知，避免每輪重複報
  [ "$s" = init ] && BASE=$RD
  if [ "$s" = idle ] && [ -z "$KNOWN_OPS" ]; then
    python3 -c "import json,sys; json.dump(json.load(open(sys.argv[1])), open(sys.argv[2],'w'), ensure_ascii=False)" \
      "$RD/ops.json" "$RUN/known-ops.json" && KNOWN_OPS="$RUN/known-ops.json"
  fi
  return $res
}

KNOWN_OPS=""; PREV=""; BASE=""
if [ -n "${RUN:-}" ]; then
  # 接續既有的執行：前一輪 = 目錄中序號最大者，基準 = init 那輪
  [ -d "$RUN" ] || { echo "no such run: $RUN"; exit 2; }
  PREV=$(ls -d "$RUN"/[0-9]*-* 2>/dev/null | sort | tail -1)
  BASE=$(ls -d "$RUN"/00-init 2>/dev/null)
  [ -f "$RUN/known-ops.json" ] && KNOWN_OPS="$RUN/known-ops.json"
  n=$(( 10#$(basename "$PREV" | cut -d- -f1) + 1 ))
else
  RUN="results/e2e/$(date +%Y%m%d-%H%M)"
  mkdir -p "$RUN"
  setup 2>&1 | tee "$RUN/setup.log"; [ "${PIPESTATUS[0]}" = 0 ] || { log "setup failed"; exit 1; }
  n=0
  round $n init; n=$((n + 1))
fi
export RUN

list=("${SCENARIOS[@]}")
[ -n "${ONLY:-}" ] && read -r -a list <<< "$ONLY"
started=$([ -z "${FROM:-}" ] && echo 1)
pass=0; fail=0
for s in "${list[@]}"; do
  if [ -z "$started" ]; then [ "$s" = "$FROM" ] && started=1 || continue; fi
  if round $n "$s"; then pass=$((pass + 1)); else fail=$((fail + 1)); fi
  n=$((n + 1))
done
log "DONE pass=$pass fail=$fail  結果：$RUN/summary.txt"

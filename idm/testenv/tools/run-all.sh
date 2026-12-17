#!/bin/bash
# 跑全部舊 job：B01 完整流程 + 901/902 群組成員修正（內、外網）+ 系統檢測（只跑 shell，不寄信）
#   tools/run-all.sh <標籤>      log 與摘要寫到 logs/，最後傾印狀態到 results/<標籤>
cd "$(dirname "$0")/.."
label=${1:?label}
mkdir -p logs results

tools/run-flow.sh 2>&1 | tee "logs/run-all-$label-flow.txt"

# 901/902 沒有 Jenkins job：以與 201 相同的 java 指令格式執行
run_java() {  # $1=in|ex $2=job name $3=basedn
  local yml=/var/jenkins_home/activedirectory_sync/application-B01$1.yml
  local log="logs/$(date +%Y%m%d-%H%M%S)_B01_$1_$2.log"
  local start=$(date +%s)
  local proxyopt=()   # LDAP_PROXY：外網改連 ldap-proxy，同 run-job.sh
  [ -n "${LDAP_PROXY:-}" ] && [ "$1" = ex ] && proxyopt=(-e "JAVA_TOOL_OPTIONS=-Dspring.ldap.host=$LDAP_PROXY")
  docker exec "${proxyopt[@]}" -u jenkins -w /var/jenkins_home adsync-jenkins-1 java -jar \
    -Dspring.config.additional-location=$yml \
    -Dkms.client.jceks.name=/var/jenkins_home/activedirectory_sync/adws.jceks \
    /var/jenkins_home/activedirectory_sync/cht-activedirectory-sync-connector-1.0.jar \
    -name "$2" -basedn "$3" > "$log" 2>&1
  local rc=$?
  local errs=$(grep -cE ' ERROR |Exception' "$log")
  printf '%-4s %-36s exit=%-3s errors=%s  time=%ss log=%s\n' "$1" "$2" "$rc" "$errs" "$(( $(date +%s) - start ))" "$log"
}
{
  echo "================ 901 / 902 ================"
  run_java in ADWS901X 'OU=MOF,DC=intbca,DC=gov,DC=tw'
  run_java in ADWS902X 'OU=MOF,DC=intbca,DC=gov,DC=tw'
  run_java ex ADWS901X 'OU=MOF,DC=entbca,DC=gov,DC=tw'
  run_java ex ADWS902X 'OU=MOF,DC=entbca,DC=gov,DC=tw'
  echo "================ 系統檢測 (shell only) ================"
  tools/run-job.sh B01 內網 系統檢測 2>&1 | tail -15
} 2>&1 | tee "logs/run-all-$label-extra.txt"

tools/dump-state.sh "results/$label"

#!/bin/bash
# 啟動 ldap-proxy 與 interceptor-ex（外網 DC 密碼攔截模擬），等兩者都可用
#   tools/up-proxy.sh            之後以 LDAP_PROXY=10.22.242.41 跑外網 job
# interceptor-ex 共用 ldap-proxy 的網路命名空間：代理重建時一併重建
cd "$(dirname "$0")/.."
# 攔截服務以 uid 1000 執行，工作目錄 /data 需可寫（主機帳號 uid 不一定是 1000）
docker run --rm -v "$PWD/volumes:/v" docker.io/library/alpine:3.20 sh -c "mkdir -p /v/interceptor-ex && chown 1000:1000 /v/interceptor-ex"
docker compose --profile proxy up -d ldap-proxy > /dev/null 2>&1
docker compose --profile proxy up -d --force-recreate interceptor-ex > /dev/null 2>&1
for i in $(seq 1 60); do
  p=$(docker logs adsync-ldap-proxy-1 2>&1 | grep -c '^listening')
  code=$(docker exec adsync-interceptor-ex-1 curl -s -o /dev/null -w '%{http_code}' http://127.0.0.1:3888/adws/status 2>/dev/null)
  [ "$p" -ge 2 ] && [ -n "$code" ] && [ "$code" != 000 ] && { echo "ldap-proxy ready, interceptor-ex http $code"; exit 0; }
  [ "$(docker inspect -f '{{.State.Running}}' adsync-interceptor-ex-1 2>/dev/null)" != true ] && [ $i -gt 5 ] && {
    echo "interceptor-ex exited"; docker logs --tail 20 adsync-interceptor-ex-1; exit 1; }
  sleep 3
done
echo "timeout: ldap-proxy listeners=$p interceptor-ex http=$code"; exit 1

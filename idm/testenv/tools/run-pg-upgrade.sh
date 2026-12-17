#!/bin/bash
# PostgreSQL 升版完整測試：載入正式舊 image → 以舊 image 啟動 → build 新單層 image → 置換測試
#   tools/run-pg-upgrade.sh [正式舊 oci，預設 export/postgres_old.oci] [新版本，預設 16.16]
cd "$(dirname "$0")/.."
OLDOCI=${1:-export/postgres_old.oci}; VER=${2:-16.16}
OLD=adsync/postgres:prod-old
mkdir -p logs
exec > >(tee logs/pg-upgrade-$(date +%Y%m%d-%H%M%S).log) 2>&1

echo "######## [A] 載入正式環境目前的 postgres image（$OLDOCI）"
docker rmi docker.io/library/postgres:16 >/dev/null 2>&1 || true
docker load -i "$OLDOCI" | tail -1
docker tag docker.io/library/postgres:16 $OLD
docker rmi docker.io/library/postgres:16 >/dev/null
echo "  $OLD layers=$(docker image inspect -f '{{len .RootFS.Layers}}' $OLD) $(docker run --rm --entrypoint postgres $OLD --version)"

echo "######## [B] 以舊 image 啟動整個環境"
PG_IMAGE=$OLD ./adsync.sh up 2>&1 | grep -vE '^\s*$'
for i in $(seq 1 90); do docker logs adsync-jenkins-1 2>&1 | grep -q 'Jenkins is fully up' && break; sleep 5; done
echo "  jenkins: $(docker logs adsync-jenkins-1 2>&1 | grep -c 'Jenkins is fully up') fully up"

echo "######## [C] build 新 image（squash 單層）並匯出 oci"
tools/build-pg-oci.sh "$VER" 2>&1 | grep -vE 'Copying blob|Copying config|Writing manifest|Storing signatures|Getting image source|^Trying|^Pulling|^[0-9a-f]{64}$|^STEP|^COMMIT|^--> |^\+ '
[ -f export/postgres.oci ] || { echo "build 失敗"; exit 1; }

echo "######## [D] 置換測試"
tools/test-pg-upgrade.sh $OLD adsync/postgres:16
echo "######## exit=$?"

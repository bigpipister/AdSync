#!/bin/bash
# 以正式 Dockerfile_postgres（GCB 修正）升版 build，與 build_command.txt 相同：
#   buildah bud --format docker --squash --layers=false -t docker.io/library/postgres:16 → oci-archive
# 產出 export/postgres.oci，並載回 docker 標成 adsync/postgres:16 給測試環境使用
#   tools/build-pg-oci.sh [版本，預設 16.16]
set -euo pipefail
cd "$(dirname "$0")/.."
VER=${1:-16.16}
TAG=docker.io/library/postgres:16
OUT=$PWD/export
CTX=$OUT/pgbuild
mkdir -p "$CTX"
rm -f "$OUT/postgres.oci" "$OUT/postgres.oci.sha256"

echo "[1/4] Dockerfile：images/postgres/Dockerfile，FROM 換成 postgres:$VER"
sed -E "s#^FROM docker.io/library/postgres:[0-9.]+#FROM docker.io/library/postgres:$VER#" images/postgres/Dockerfile > "$CTX/Dockerfile_postgres"
grep -n '^FROM' "$CTX/Dockerfile_postgres"
diff <(grep -v '^FROM' images/postgres/Dockerfile) <(grep -v '^FROM' "$CTX/Dockerfile_postgres") && echo "  其餘內容與原 Dockerfile 相同"

echo "[2/4] buildah bud --squash --layers=false → oci-archive"
docker run --rm --privileged -v "$OUT:/out" quay.io/buildah/stable:latest bash -ec "
  buildah --version
  buildah --storage-driver vfs bud --format docker --squash --layers=false -t $TAG -f /out/pgbuild/Dockerfile_postgres /out/pgbuild
  buildah --storage-driver vfs inspect --type image -f 'layers={{len .OCIv1.RootFS.DiffIDs}} user={{.OCIv1.Config.User}} env={{.OCIv1.Config.Env}}' $TAG
  buildah --storage-driver vfs push $TAG oci-archive:/out/postgres.oci:$TAG
"

echo "[3/4] 檢查 archive"
tar -xOf "$OUT/postgres.oci" index.json; echo
echo "size: $(du -h "$OUT/postgres.oci" | cut -f1)"
(cd "$OUT" && sha256sum postgres.oci | tee postgres.oci.sha256)

echo "[4/4] 載回 docker，標成 adsync/postgres:16（舊的保留 adsync/postgres:16.12）"
docker rmi "$TAG" >/dev/null 2>&1 || true
docker load -i "$OUT/postgres.oci" | tail -1
docker tag "$TAG" adsync/postgres:16
echo "loaded layers: $(docker image inspect -f '{{len .RootFS.Layers}}' "$TAG")"
docker run --rm --entrypoint postgres "$TAG" --version

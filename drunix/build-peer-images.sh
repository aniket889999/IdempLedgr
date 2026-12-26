#!/usr/bin/env bash
set -euo pipefail
: "${IDEMPLEDGR_DRUNIX_NETWORK:?Set to the Drunix test-network directory}"
if [[ "$#" -ne 1 || ! -d "$1/lib" ]]; then
    printf 'Usage: bash drunix/build-peer-images.sh <Gradle installDist directory>\n' >&2
    exit 2
fi

network=$(cd -- "$IDEMPLEDGR_DRUNIX_NETWORK" && pwd)
root=$(cd -- "$network/../.." && pwd)
export PATH="$root/build/bin:$PATH" FABRIC_CFG_PATH="$network/../config"
package=$(peer lifecycle chaincode calculatepackageid "$network/idempledgr-finality.tar.gz")
context=$(mktemp -d)
trap 'rm -rf -- "$context"' EXIT
cp -R -- "$1/lib" "$context/lib"

cat > "$context/Dockerfile" <<'EOF'
FROM hyperledger/fabric-javaenv:2.5
COPY lib/ /root/chaincode-java/chaincode/lib/
LABEL org.npcioss.drunix.chaincode.type=JAVA org.npcioss.drunix.version=1.0.0
ENV CORE_CHAINCODE_BUILDLEVEL=1.0.0
EOF

# Match the Drunix sample's image names for the two endorsing peers.
tags=()
for org in 1 2; do
    prefix="dev-peer0.org$org.example.com-${package/:/-}"
    digest=$(printf '%s' "$prefix" | shasum -a 256 | cut -d ' ' -f1)
    tags+=(-t "$prefix-$digest")
done
docker build --platform "${IDEMPLEDGR_DRUNIX_DOCKER_PLATFORM:-linux/amd64}" "${tags[@]}" "$context"

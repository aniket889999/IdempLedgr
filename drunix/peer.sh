#!/usr/bin/env bash
set -euo pipefail
: "${IDEMPLEDGR_DRUNIX_NETWORK:?Set to the Drunix test-network directory}"
cd -- "$IDEMPLEDGR_DRUNIX_NETWORK"
root=$(cd ../.. && pwd)
export PATH="$root/build/bin:$PATH"
export FABRIC_CFG_PATH="$PWD/../config"
export CORE_PEER_LOCALMSPID=Org1MSP CORE_PEER_TLS_ENABLED=true CORE_PEER_ADDRESS=localhost:7051
org1="$PWD/organizations/peerOrganizations/org1.example.com"
org2="$PWD/organizations/peerOrganizations/org2.example.com"
export CORE_PEER_MSPCONFIGPATH="$org1/users/Admin@org1.example.com/msp"
export CORE_PEER_TLS_ROOTCERT_FILE="$org1/tlsca/tlsca.org1.example.com-cert.pem"
org2_ca="$org2/tlsca/tlsca.org2.example.com-cert.pem"
orderer_ca="$PWD/organizations/ordererOrganizations/example.com/tlsca/tlsca.example.com-cert.pem"
channel=${IDEMPLEDGR_DRUNIX_CHANNEL:-mychannel}
contract=idempledgr-finality

query_record() {
    peer chaincode query -C "$channel" -n "$contract" \
        --peerAddresses "$1" --tlsRootCertFiles "$2" -c "$3"
}

confirm_record() {
    local request=$1 expected=$2 first second result attempt
    # The lite peers may not emit commit events. Wait for both peers to read the committed record.
    for ((attempt = 0; attempt < 10; attempt++)); do
        first=$(query_record localhost:7051 "$CORE_PEER_TLS_ROOTCERT_FILE" "$request" 2>/dev/null) || first=
        second=$(query_record localhost:9051 "$org2_ca" "$request" 2>/dev/null) || second=
        if [[ -n "$first" && "$first" == "$second" ]]; then
            result=$(jq -er '.result' <<< "$first") || return 1
            if [[ "$result" != "$expected" ]]; then
                printf 'FINAL_RESULT_CONFLICT\n' >&2
                return 3
            fi
            printf 'Confirmed on both Drunix peers: %s\n' "$first"
            return 0
        fi
        sleep 1
    done
    printf 'Result is still awaiting confirmation from both Drunix peers\n' >&2
    return 1
}

case "${1:-}" in
    record)
        test "$#" -eq 4
        request=$(jq -nc --arg id "$2" --arg outcome "$3" --arg digest "$4" \
            '{Args:["recordFinal", $id, $outcome, $digest]}')
        if output=$(peer chaincode invoke -o localhost:7050 --ordererTLSHostnameOverride orderer.example.com \
            --tls --cafile "$orderer_ca" -C "$channel" -n "$contract" \
            --peerAddresses localhost:7051 --tlsRootCertFiles "$CORE_PEER_TLS_ROOTCERT_FILE" \
            --peerAddresses localhost:9051 --tlsRootCertFiles "$org2_ca" -c "$request" 2>&1); then
            printf '%s\n' "$output"
        else
            printf '%s\n' "$output" >&2
            if [[ "$output" == *FINAL_RESULT_CONFLICT* ]]; then exit 3; fi
            exit 1
        fi
        request=$(jq -nc --arg id "$2" '{Args:["getFinal", $id]}')
        confirm_record "$request" "$3"
        ;;
    get)
        test "$#" -eq 2
        request=$(jq -nc --arg id "$2" '{Args:["getFinal", $id]}')
        query_record localhost:7051 "$CORE_PEER_TLS_ROOTCERT_FILE" "$request"
        ;;
    *)
        printf 'Usage: bash drunix/peer.sh record <id> <result> <hmac> | get <id>\n' >&2
        exit 2
        ;;
esac

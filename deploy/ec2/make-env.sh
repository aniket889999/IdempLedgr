#!/usr/bin/env bash
# Writes .env with new random secrets. It never replaces an existing file.
set -eu
[ $# -eq 1 ] || { echo "Usage: $0 your-name.example.org" >&2; exit 1; }
[[ "$1" =~ ^[A-Za-z0-9.-]+$ ]] || { echo "Give only the site name, without https:// or a path." >&2; exit 1; }
env_file="$(cd "$(dirname "$0")" && pwd)/.env"
[ ! -e "$env_file" ] || { echo "$env_file already exists, so its secrets were kept."; exit 0; }

umask 077
key="$(mktemp)"
trap 'rm -f "$key"' EXIT
openssl genpkey -algorithm ed25519 -out "$key"
private_key="$(openssl pkey -in "$key" -outform DER | openssl base64 -A)"
public_key="$(openssl pkey -in "$key" -pubout -outform DER | openssl base64 -A)"
cat > "$env_file" <<EOF
SITE_ADDRESS=$1
IDEMPLEDGR_DB_PASSWORD=$(openssl rand -hex 24)
IDEMPLEDGR_CLIENT_TOKEN=$(openssl rand -hex 32)
IDEMPLEDGR_OPERATOR_TOKEN=$(openssl rand -hex 32)
IDEMPLEDGR_REVIEWER_TOKEN=$(openssl rand -hex 32)
IDEMPLEDGR_BANK_PRIVATE_KEY=$private_key
IDEMPLEDGR_BANK_PUBLIC_KEY=$public_key
EOF
echo "Wrote new secrets to $env_file"

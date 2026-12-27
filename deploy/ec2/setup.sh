#!/usr/bin/env bash
# Sets up the public demo on a new Ubuntu 24.04 server. Safe to run again after an update.
# Usage: sudo ./deploy/ec2/setup.sh your-name.example.org
set -eu
[ "$(id -u)" -eq 0 ] || { echo "Run this with sudo." >&2; exit 1; }
[ $# -eq 1 ] || { echo "Usage: sudo $0 your-name.example.org" >&2; exit 1; }
here="$(cd "$(dirname "$0")" && pwd)"

apt-get update -q
apt-get install -yq docker.io docker-buildx docker-compose-v2 cron openssl
systemctl enable --now docker cron

# The first build needs more memory than a 2 GB server has.
if [ ! -e /swapfile ]; then
  fallocate -l 2G /swapfile
  chmod 600 /swapfile
  mkswap /swapfile
  echo "/swapfile none swap sw 0 0" >> /etc/fstab
fi
swapon -a

"$here/make-env.sh" "$1"

# Build one at a time to keep memory use low.
for service in bank ledger proxy; do "$here/dc.sh" build "$service"; done
"$here/dc.sh" up -d --wait

# Every 15 minutes: bank back online. Every night at 03:30 India time (22:00 UTC): clean data.
cat > /etc/cron.d/idempledgr <<EOF
PATH=/usr/sbin:/usr/bin:/sbin:/bin
*/15 * * * * root "$here/bank-online.sh" 2>&1 | logger -t idempledgr
0 22 * * * root "$here/reset-demo.sh" 2>&1 | logger -t idempledgr
EOF
chmod 644 /etc/cron.d/idempledgr
echo "Done. Open https://$(sed -n 's/^SITE_ADDRESS=//p' "$here/.env")"

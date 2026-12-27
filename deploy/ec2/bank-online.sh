#!/usr/bin/env bash
# Sets the demo bank connection back to Online, in case a visitor left it broken.
set -eu
"$(dirname "$0")/dc.sh" exec -T caddy wget -qO /dev/null --post-data= http://proxy:8474/reset

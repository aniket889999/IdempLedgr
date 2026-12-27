#!/usr/bin/env bash
# Runs Docker Compose with the public demo settings. Example: ./dc.sh ps
set -eu
here="$(cd "$(dirname "$0")" && pwd)"
exec docker compose --project-directory "$here/../.." --env-file "$here/.env" \
  -f "$here/../../compose.yaml" -f "$here/compose.yaml" "$@"

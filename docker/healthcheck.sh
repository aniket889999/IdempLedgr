#!/usr/bin/env bash
set -eu

exec 3<>"/dev/tcp/127.0.0.1/$1"
printf 'GET /actuator/health HTTP/1.0\r\nHost: localhost\r\n\r\n' >&3
read -r protocol status reason <&3
[[ "$status" == 200 ]]

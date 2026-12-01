#!/bin/bash
set -e

java -XX:MaxRAMPercentage=65.0 -jar /app/app.jar --server.address=127.0.0.1 --server.port=18081 &
spring_pid=$!
. /etc/apache2/envvars
/usr/sbin/apache2 -D FOREGROUND &
apache_pid=$!
trap 'kill "$spring_pid" "$apache_pid" 2>/dev/null || true' EXIT
trap 'exit 0' TERM INT
wait -n "$apache_pid" "$spring_pid"

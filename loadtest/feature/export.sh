#!/usr/bin/env bash
# export.sh <old|new> <jar> <heap> <API key>
# 1. One full export: time to the first byte, total time, rows, memory still in use after garbage collection.
# 2. (heap 2g only) Eight people download at 2 MB/s while others search nearby: are the others slowed down, are the files whole?
name=$1 jar=$2 heap=$3 key=$4 port=8090
gc=gc-$name-$heap.log log=export-$name-$heap.log
java "-Xmx$heap" "-Xlog:gc:file=$gc" -jar "$jar" --server.port=$port --spring.profiles.active=postgis \
  --spatial.ratelimit.permits-per-second=100000 --spatial.ratelimit.burst-capacity=100000 > "$log" 2>&1 &
pid=$!
for _ in $(seq 60); do curl -sf -o /dev/null http://localhost:$port/tiles/v2/14/13970/6344.mvt && break; sleep 1; done
url="http://localhost:$port/openapi/v1/features/export?format=ndjson"

line=$(curl -s -m 100 -H "X-API-Key: $key" -o one.ndjson -w '%{http_code} | %{time_starttransfer} | %{time_total}' "$url")
rows=$(grep -c '"id"' one.ndjson)
live=$(grep -o -- '->[0-9]*M' "$gc" | tr -dc '0-9\n' | sort -n | tail -1)
echo "export | $name | heap $heap | http, first byte s, total s: $line | rows $rows | $(($(stat -c %s one.ndjson) / 1048576)) MB | most in use after a GC ${live} MB | out of memory $(grep -c OutOfMemoryError "$log")"

if [ "$heap" = 2g ]; then
  near="http://localhost:$port/openapi/v1/features/nearby?lon=127.0&lat=37.55&radiusMeters=500"
# Asks for that many seconds, not that many times: a server out of memory may take 10 s to not answer.
  probe() { local end=$((SECONDS + $1)); while [ $SECONDS -lt $end ]; do curl -s -m 10 -H "X-API-Key: $key" -o /dev/null -w '%{http_code} %{time_total}\n' "$near"; sleep 0.05; done; }
  report() { awk '$1==200{print $2*1000}' "$2" | sort -n | awk -v n="$1" -v bad="$(grep -vc '^200' "$2")" '{v[NR]=$1} END {printf "nearby %s | answered %d | failed %d | p50 %.1f ms | p95 %.1f ms\n", n, NR, bad, v[int((NR+1)/2)], v[int(NR*0.95+0.999)]}'; }
  probe 5 > quiet.txt
  downloads=()
  for i in $(seq 8); do curl -s -m 110 --limit-rate 2M -H "X-API-Key: $key" -o "slow-$i.ndjson" -w '%{time_total}\n' "$url" > "slow-$i.txt" & downloads+=($!); done
  sleep 3
  probe 20 > busy.txt
  wait "${downloads[@]}"
  report "$name, no downloads" quiet.txt
  report "$name, 8 slow downloads" busy.txt
  for i in $(seq 8); do printf '%s rows in %.0f s; ' "$(grep -c '"id"' "slow-$i.ndjson")" "$(cat "slow-$i.txt")"; done
  echo "| out of memory $(grep -c OutOfMemoryError "$log")"
  rm -f slow-*.ndjson
fi
kill -9 $pid; wait $pid 2>/dev/null # after running out of memory it may not stop by itself
exit 0

#!/bin/sh
# Fails if the server needs 10 MB or more with 10 devices connected, or grows during a large upload.
# Usage: scripts/memory.sh <image> [upload size in MB]
set -eu
image=$1 size=${2:-1024} name=noteheim-memory-$$
tmp=$(mktemp -d)
trap 'docker rm -fv $name >/dev/null; wait; rm -rf "$tmp"' EXIT
docker run -d --name $name -e NOTEHEIM_UPDATES=off -p 127.0.0.1::8080 "$image" >/dev/null
url=http://$(docker port $name 8080 | head -1)
json='Content-Type: application/json'
for _ in $(seq 50); do curl -fs "$url/api/status" >/dev/null && break; sleep 0.1; done
curl -fsS -c "$tmp/cookies" -H "$json" -d "{\"name\":\"me\",\"auth\":\"$(printf %064d 1)\"}" "$url/api/setup" >/dev/null
# WebSockets that only listen. curl can do that much without knowing what they are.
for i in $(seq 10); do
  curl -sN -b "$tmp/cookies" -H "Origin: $url" -H 'Connection: Upgrade' -H 'Upgrade: websocket' \
    -H 'Sec-WebSocket-Version: 13' -H 'Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==' "$url/api/events?since=0" >"$tmp/device$i" &
done
for i in $(seq 100 299); do
  curl -fsS -b "$tmp/cookies" -X PUT -H "$json" -d "{\"messages\":[{\"id\":\"00000000-0000-7000-8000-000000000$i\",\"data\":\"hello\"}]}" "$url/api/messages" >/dev/null
done

# The process itself, read from its PID namespace. `docker stats` also counts the kernel's cache of
# uploaded files, which is given back as soon as anything else needs it.
mb() { docker run --rm --network none --pid "container:$name" alpine:3 awk "/^$1:/{print \$2/1024}" /proc/1/status; }
check() { echo "$1: $2 MB"; awk "BEGIN{exit !($2 < $3)}" || { echo "over the $3 MB limit"; exit 1; }; }
sleep 1
for i in $(seq 10); do grep -aq '"cursor":200' "$tmp/device$i" || { echo "device $i didn't get the notes"; exit 1; }; done
check "10 devices connected" "$(mb VmRSS)" 10

id=00000000-0000-7000-8000-ffffffffffff
dd if=/dev/zero bs=1048576 count="$size" 2>/dev/null |
  curl -fsS -b "$tmp/cookies" -X PATCH -T - "$url/api/files/$id?offset=0&size=$((size * 1048576))" | grep -q "\"received\":$((size * 1048576))"
check "after uploading $size MB" "$(mb VmRSS)" 10
check "highest ever" "$(mb VmHWM)" 16

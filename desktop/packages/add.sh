#!/bin/sh
# Runs after the .deb or .rpm is installed. Adds our repository, so the app updates together with the system.
# Only once, so it doesn't come back when somebody removes it or turns it off.
set -e
added=/var/lib/noteheim/repository
[ ! -e "$added" ] || exit 0
for to in /etc/apt/sources.list.d/noteheim.sources /etc/yum.repos.d/noteheim.repo /etc/zypp/repos.d/noteheim.repo; do
  from=/usr/share/noteheim/${to##*/}
  if [ -f "$from" ] && [ -d "${to%/*}" ]; then cp "$from" "$to"; fi
done
mkdir -p "${added%/*}"
: > "$added"

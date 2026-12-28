#!/bin/sh
# Runs after the .deb or .rpm is installed.
set -e
# The .deb has a profile for AppArmor. Without AppArmor, nothing needs it.
profile=/etc/apparmor.d/noteheim
if [ -f "$profile" ] && command -v apparmor_parser > /dev/null; then apparmor_parser -r -T -W "$profile" || true; fi
# Adds our repository, so the app updates together with the system.
# Only once, so it doesn't come back when somebody removes it or turns it off.
added=/var/lib/noteheim/repository
[ ! -e "$added" ] || exit 0
for to in /etc/apt/sources.list.d/noteheim.sources /etc/yum.repos.d/noteheim.repo /etc/zypp/repos.d/noteheim.repo; do
  from=/usr/share/noteheim/${to##*/}
  if [ -f "$from" ] && [ -d "${to%/*}" ]; then cp "$from" "$to"; fi
done
mkdir -p "${added%/*}"
: > "$added"

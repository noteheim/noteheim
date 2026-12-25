#!/bin/sh
# Runs after the .deb or .rpm is removed, and also after an update, which leaves everything as it is.
case "${1:-}" in
  remove | purge | 0)
    rm -f /etc/apt/sources.list.d/noteheim.sources /etc/yum.repos.d/noteheim.repo /etc/zypp/repos.d/noteheim.repo
    rm -rf /var/lib/noteheim
    ;;
esac

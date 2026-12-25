#!/bin/sh
# Makes the repositories for apt, dnf and Flatpak, signed with the only key in the GnuPG keyring.
# The .deb and .rpm add them by themselves (desktop/packages/add.sh), and so does the .flatpak.
# They have just the newest version, older ones are in the releases on GitHub.
# Usage: scripts/packages.sh <folder with .deb, .rpm and .flatpak files> <empty folder> [address]
# Needs: apt-utils createrepo-c flatpak gnupg ostree
set -eu
files=$(realpath "$1") out=$2 url=${3:-https://noteheim.github.io/noteheim}
here=$(dirname "$(realpath "$0")")
key=$(gpg --list-secret-keys --with-colons | awk -F: '/^fpr/{print $10; exit}')
mkdir -p "$out/deb/pool" "$out/rpm"
cd "$out"
cp "$here/../desktop/packages/noteheim.asc" .
# Everything would be refused later if this was a different key.
gpg --show-keys --with-colons noteheim.asc | grep -q "^fpr.*:$key:"

all() { found=$(find "$files" -name "*.$1"); [ "$(echo "$found" | grep -c .)" = 2 ] || { echo "Expected a .$1 for both architectures" >&2; exit 1; }; echo "$found"; }
deb=$(all deb) rpm=$(all rpm) flatpak=$(all flatpak)

echo "$deb" | while read -r f; do cp "$f" deb/pool/; done
cd deb
for arch in amd64 arm64; do
  mkdir -p "dists/stable/main/binary-$arch"
  apt-ftparchive --arch "$arch" packages pool > "dists/stable/main/binary-$arch/Packages"
  [ -s "dists/stable/main/binary-$arch/Packages" ]
  gzip -k "dists/stable/main/binary-$arch/Packages"
done
apt-ftparchive -o APT::FTPArchive::Release::Origin=Noteheim -o APT::FTPArchive::Release::Suite=stable -o APT::FTPArchive::Release::Codename=stable \
  -o APT::FTPArchive::Release::Components=main -o "APT::FTPArchive::Release::Architectures=amd64 arm64" release dists/stable > Release
mv Release dists/stable/
gpg --batch --clearsign -o dists/stable/InRelease dists/stable/Release
cd ..

echo "$rpm" | while read -r f; do cp "$f" rpm/; done
createrepo_c -q rpm
gpg --batch --armor --detach-sign rpm/repodata/repomd.xml

# These are signed when they are built, because the files have to be signed too.
ostree init --repo=flatpak --mode=archive
echo "$flatpak" | while read -r f; do flatpak build-import-bundle --no-update-summary flatpak "$f"; done
flatpak build-update-repo --title=Noteheim --gpg-sign="$key" flatpak
cat > noteheim.flatpakref <<EOF
[Flatpak Ref]
Name=com.noteheim.desktop
Branch=master
Title=Noteheim
Url=$url/flatpak
SuggestRemoteName=noteheim
Homepage=https://noteheim.com
RuntimeRepo=https://dl.flathub.org/repo/flathub.flatpakrepo
IsRuntime=false
GPGKey=$(gpg --export "$key" | base64 -w0)
EOF

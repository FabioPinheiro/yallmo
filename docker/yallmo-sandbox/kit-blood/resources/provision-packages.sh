#!/bin/bash
# Online provisioning is operator/build-time only. Execution never uses Git.
set -euo pipefail
resources=$(cd -- "$(dirname -- "$0")" && pwd)
case $# in
  1) destination=$1 ;;
  *) echo "usage: $0 NEW_PACKAGE_CACHE_DIRECTORY" >&2; exit 2 ;;
esac
if [[ -e $destination || -L $destination ]]; then
    echo "refusing to replace existing package cache: $destination" >&2
    exit 1
fi
tmp=$(mktemp -d /tmp/kit-blood-packages.XXXXXXXX)
trap 'rm -rf -- "$tmp"' EXIT
mkdir "$tmp"/{home,project,cache,export}
cp "$resources"/{package.blood,package.lock} "$tmp/project/"
(
    cd "$tmp/project"
    env -i HOME="$tmp/home" PATH=/usr/bin:/bin BLOOD_TOOLCHAIN=local \
        GIT_CONFIG_NOSYSTEM=1 GIT_TERMINAL_PROMPT=0 BLOOD_PKG_CACHE="$tmp/cache" \
        /opt/blood/blood pkg fetch
    cmp package.lock "$resources/package.lock"
    # Retain exactly the content-addressed package trees and their Blood
    # provenance receipts, not the Git mirror, configs, or user build cache.
    while IFS= read -r hash; do
        cp -R -- "$tmp/cache/$hash" "$tmp/export/"
    done < <(sed -nE 's/^[[:space:]]*hash: "blake3:([0-9a-f]{64})"$/\1/p' package.lock)
    cp -- "$tmp/cache"/{.git-*,.tag-*,.ws-*} "$tmp/export/"
    env -i HOME="$tmp/home" PATH=/usr/bin:/bin BLOOD_TOOLCHAIN=local \
        BLOOD_PKG_CACHE="$tmp/export" /opt/blood/blood pkg fetch --frozen

    echo "=== CACHE CONTENTS ==="
    find "$tmp/cache" -maxdepth 2 -printf '%P\n' | sort

    echo "=== ABI PACKAGE ==="
    find "$tmp/cache" -maxdepth 2 -iname '*abi*' -print

    echo "=== EXPORTED CONTENTS ==="
    find "$tmp/export" -maxdepth 2 -printf '%P\n' | sort
)
chmod -R a+rX,go-w -- "$tmp/export"
mv -T -- "$tmp/export" "$destination"

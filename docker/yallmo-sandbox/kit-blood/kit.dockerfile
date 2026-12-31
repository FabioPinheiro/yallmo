# syntax=docker/dockerfile:1
ARG YALLMO_IMAGE=docker.io/fmgp/yallmo:latest
FROM ${YALLMO_IMAGE} AS blood-runtime
USER root
SHELL ["/bin/bash", "-o", "pipefail", "-c"]

# Stage the compiler/linker and adapter dependencies without exporting apt state
# or replacing existing workload packages (notably libc) with pending upgrades.
RUN <<'CLANG'
set -eu
mkdir -p /tmp/debs/partial /out
apt-get update
apt-get -o Dir::Cache::archives=/tmp/debs --download-only -y --no-install-recommends \
    install clang binutils libc6-dev lld bubblewrap libseccomp2 python3
shopt -s nullglob
for deb in /tmp/debs/*.deb; do
    package=$(dpkg-deb -f "$deb" Package)
    if [[ $(dpkg-query -W -f='${db:Status-Status}' "$package" 2>/dev/null) != installed ]]; then
        dpkg-deb -x "$deb" /out
    fi
done
rm -rf /tmp/debs /var/lib/apt/lists/*
CLANG

# Keep the release's std-store, guides, skill and licences beside the compiler.
RUN <<'BLOOD'
set -eu
version=0.0.26
case "$(dpkg --print-architecture)" in
    arm64)  arch=arm64;  sha=5dfb7513c951b806aa32caf6c2bfedefd07e509571634624f5f27062ad219870 ;;
    amd64)  arch=x86_64; sha=48d8559540831112ae35d5699db990eec5176566eee8e3ac29505fd34e62c1e6 ;;
    *) echo 'Blood requires Linux arm64 or amd64' >&2; exit 1 ;;
esac
curl -fsSL --retry 3 -o /tmp/blood.tar.gz \
    "https://github.com/anomalyco/blood/releases/download/v${version}/blood-${version}-linux-${arch}.tar.gz"
echo "$sha  /tmp/blood.tar.gz" | sha256sum -c -
mkdir -p /out/opt/blood /out/usr/local/bin
tar --no-same-owner -xzf /tmp/blood.tar.gz -C /out/opt/blood
rm /tmp/blood.tar.gz
ln -s /opt/blood/blood /opt/blood/blood-dev /out/usr/local/bin/
ln -s /usr/share/kit-blood/bin/yallmo-blood /out/usr/local/bin/yallmo-blood
BLOOD
COPY --chmod=0755 bin/yallmo-blood /out/usr/share/kit-blood/bin/yallmo-blood
COPY resources/ /out/usr/share/kit-blood/resources/
COPY --chmod=0755 resources/wasm-ld /out/usr/share/kit-blood/resources/wasm-ld
COPY examples/preview/ /out/usr/share/kit-blood/examples/preview/

FROM ${YALLMO_IMAGE} AS blood-packages
COPY --from=blood-runtime /out/ /
USER agent
RUN bash /usr/share/kit-blood/resources/provision-packages.sh /tmp/blood-packages

FROM ${YALLMO_IMAGE} AS blood-check
COPY --from=blood-runtime /out/ /
COPY --from=blood-packages --chown=0:0 /tmp/blood-packages/ /usr/share/kit-blood/packages/
COPY --chown=agent:agent examples/wasm/ /tmp/kit-blood/examples/wasm/
COPY --chown=agent:agent tests/smoke.sh /tmp/kit-blood/tests/smoke.sh
USER agent
RUN --network=none bash /tmp/kit-blood/tests/smoke.sh
# Blood requires a cache owned by the caller; verify an agent-owned copy, not the seed.
RUN --network=none <<'CHECK'
set -eu
kit=/usr/share/kit-blood
[ "$(id -u)" -ne 0 ]
[ "$(stat -c %u "$kit/packages")" -eq 0 ]
[ ! -w "$kit" ]
writable=$(find "$kit/packages" -writable -print -quit)
[ -z "$writable" ]
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
cp -R -- "$kit/packages" "$work/packages"
mkdir "$work/home" "$work/project"
cp -- "$kit/resources/package.blood" "$kit/resources/package.lock" "$work/project/"
cd "$work/project"
env -i HOME="$work/home" PATH=/usr/bin:/bin BLOOD_TOOLCHAIN=local BLOOD_OFFLINE=1 \
    BLOOD_PKG_CACHE="$work/packages" /opt/blood/blood pkg fetch --frozen
cmp package.lock "$kit/resources/package.lock"
touch /tmp/blood-checked
CHECK

FROM scratch
COPY --from=blood-runtime /out/ /
COPY --from=blood-packages --chown=0:0 /tmp/blood-packages/ /usr/share/kit-blood/packages/
COPY --from=blood-check /tmp/blood-checked /usr/share/kit-blood/build-checked

# syntax=docker/dockerfile:1
ARG YALLMO_IMAGE=docker.io/fmgp/yallmo:latest
FROM ${YALLMO_IMAGE} AS blender-runtime
USER root
SHELL ["/bin/bash", "-o", "pipefail", "-c"]
# Resolve just the workload's missing/updated packages for its native architecture.
# Extract without running service hooks or exporting an apt/dpkg database.
RUN <<'EXPORT_RUNTIME'
set -eu
mkdir -p /tmp/debs/partial /tmp/runtime /out/usr/{bin,lib,share}
apt-get update
apt-get -o Dir::Cache::archives=/tmp/debs --download-only -y --no-install-recommends \
    install blender ffmpeg python3-pil python3-numpy
for package in /tmp/debs/*.deb; do
    dpkg-deb -x "$package" /tmp/runtime
done
cd /tmp/runtime/usr
# Blender resources live under share/blender or lib/blender depending on Ubuntu.
for file in bin/{blender,ffmpeg,ffprobe} lib/{*-linux-gnu,lib*.so*,python3,blender} \
            share/{blender,doc,ffmpeg,fonts}; do
    if [[ -e "$file" || -L "$file" ]]; then mv "$file" "/out/usr/$file"; fi
done
# Normally created by update-alternatives, not shipped in the .deb file lists.
for dir in /out/usr/lib/*-linux-gnu; do
    for lib in blas lapack; do
        soname="lib$lib.so.3"
        if [[ -e "$dir/$lib/$soname" ]]; then
            ln -s "$lib/$soname" "$dir/$soname"
        fi
    done
done
cd /
rm -rf /tmp/debs /tmp/runtime /var/lib/apt/lists/*
EXPORT_RUNTIME

# Pure Python wheel shared by Ubuntu's Blender and system Python. Exclude its
# unrelated top-level test package; keep the distribution metadata and licence.
ADD --checksum=sha256:bdc63706986d42fd80efb3541e0995e452eb071f36bccd9ecb4d07bf33307c79 \
    https://files.pythonhosted.org/packages/7a/fa/e1ffc9cf74ae0c952be6f7147abde060a68d2bb3559170914ac19eb9f854/pyembroidery-1.5.1-py2.py3-none-any.whl /tmp/pyembroidery.whl
RUN --network=none mkdir -p /out/usr/lib/python3/dist-packages && \
    unzip -q /tmp/pyembroidery.whl 'pyembroidery/*' 'pyembroidery-*.dist-info/*' \
    -d /out/usr/lib/python3/dist-packages && \
    chmod -R u=rwX,go=rX /out/usr/lib/python3/dist-packages/pyembroidery*

# Test only the exported files on a fresh workload, offline and unprivileged.
FROM ${YALLMO_IMAGE} AS blender-check
USER root
COPY --from=blender-runtime /out/ /
COPY --chmod=644 tests/probe.py tests/smoke.py /tmp/kit-blender/
RUN chmod 755 /tmp/kit-blender
USER agent
RUN --network=none python3 /tmp/kit-blender/smoke.py && touch /tmp/blender-checked

# Retain the workload user and entrypoint. The marker makes the check mandatory.
FROM scratch
COPY --from=blender-runtime /out/ /
COPY --from=blender-check /tmp/blender-checked /usr/share/kit-blender/build-checked

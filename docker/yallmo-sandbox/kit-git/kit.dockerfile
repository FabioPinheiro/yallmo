ARG YALLMO_IMAGE
FROM ${YALLMO_IMAGE} AS git-build
USER root
# Match the workload image and export only installed/updated package files,
# never the package database, keyrings or a replacement home directory.
RUN dpkg-query -W -f='${binary:Package}\t${Version}\n' | LC_ALL=C sort > /tmp/packages-before
RUN apt-get update \
    && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends gnupg
RUN set -eu; \
    dpkg-query -W -f='${binary:Package}\t${Version}\n' | LC_ALL=C sort > /tmp/packages-after \
    && mkdir -p /out \
    && { printf '%s\n' gnupg gpg; LC_ALL=C comm -13 /tmp/packages-before /tmp/packages-after | cut -f1; } \
       | LC_ALL=C sort -u | xargs -r dpkg-query -L \
       | while IFS= read -r file; do \
           if [ -f "$file" ] || [ -L "$file" ]; then \
             parent="$(readlink -f "$(dirname "$file")")"; \
             mkdir -p "/out$parent"; \
             cp -a "$file" "/out$parent/"; \
           fi; \
         done

# Contribute GnuPG and the pinned public keys for signing selection and verification.
FROM scratch
COPY --from=git-build /out/ /
COPY sbx-signing.pub fabio-pinheiro-m3p.asc allowed_signers /usr/local/share/yallmo/git/

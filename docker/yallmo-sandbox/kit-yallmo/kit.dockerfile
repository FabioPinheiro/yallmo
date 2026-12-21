ARG YALLMO_IMAGE
FROM ${YALLMO_IMAGE}
USER root
# IDE/build-server tools stay in the development workload, not the published image.
RUN HOME=/root XDG_CACHE_HOME=/usr/share/coursier/bootstrap/xdg \
    COURSIER_CACHE=/usr/share/coursier/bootstrap/cache \
    COURSIER_ARCHIVE_CACHE=/usr/share/coursier/bootstrap/arc \
    COURSIER_JVM_CACHE=/usr/share/coursier/bootstrap/jvm \
    /usr/share/coursier/cs install --dir /usr/share/coursier/bin --jvm system metals bloop metals-mcp \
    && for tool in metals bloop; do \
         ln -sf /usr/local/libexec/coursier-tool.sh "/usr/local/bin/$tool"; \
       done \
    && chmod -R a+rX,go-w /usr/share/coursier
COPY --chmod=755 metals-mcp /usr/local/bin/metals-mcp
COPY service/ /opt/yallmo-service/
RUN chmod -R a+rX,go-w /opt/yallmo-service \
    && chmod 755 /opt/yallmo-service/boot.py \
    && ln -s /opt/yallmo-service/user-bus.sh /usr/local/libexec/yallmo-user-bus.sh \
    && ln -s /usr/local/libexec/yallmo-user-bus.sh /etc/profile.d/yallmo-user-bus.sh \
    && printf '\n. /usr/local/libexec/yallmo-user-bus.sh\n' >> /etc/bash.bashrc
# SBX uses socat in custom workloads to expose the forwarded SSH agent socket.
RUN apt-get update \
    && apt-get install -y --no-install-recommends htop gh vim systemd dbus-user-session socat \
    && mkdir -p /etc/systemd/user \
    && rm -rf /var/lib/apt/lists/* /var/cache/coursier/0
COPY --chmod=755 start.sh /usr/local/bin/yallmo-sandbox-shell
USER agent
ENV HOME=/home/agent \
    BASH_ENV=/opt/yallmo-service/bash-env.sh \
    XDG_CACHE_HOME=/home/agent/.cache \
    SSL_CERT_FILE=/etc/ssl/certs/ca-certificates.crt \
    CURL_CA_BUNDLE=/etc/ssl/certs/ca-certificates.crt \
    REQUESTS_CA_BUNDLE=/etc/ssl/certs/ca-certificates.crt \
    NODE_EXTRA_CA_CERTS=/etc/ssl/certs/ca-certificates.crt \
    EDITOR=vim
WORKDIR /home/agent
# Fresh agent steps initialize private caches via BASH_ENV, not root's build environment.
RUN test "$(id -u)" = 1000 && test "$HOME" = /home/agent
RUN metals --version
RUN metals-mcp --help
# --help does not start a Bloop server.
RUN bloop --help
ENTRYPOINT ["/usr/local/bin/yallmo-sandbox-shell"]
CMD ["-i"]

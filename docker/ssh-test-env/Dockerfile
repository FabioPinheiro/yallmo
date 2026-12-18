FROM alpine:3.23
RUN apk add --no-cache openssh bash coreutils git \
 && adduser -D -h /workspace -s /bin/bash runner \
 && passwd -d runner \
 && mkdir -p /var/lib/ssh-host
COPY start-sshd.sh /usr/local/bin/start-sshd
EXPOSE 22
ENTRYPOINT ["/bin/sh", "/usr/local/bin/start-sshd"]

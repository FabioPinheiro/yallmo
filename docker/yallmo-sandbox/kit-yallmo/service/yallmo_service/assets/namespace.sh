#!/bin/bash
set -euo pipefail
state=$1
cgroup=$2
shared=$3
mount --make-rprivate /
# unshare --mount already gave us a private copy of the mount tree. Stacking
# another mount on / makes Linux treat the service as chrooted and refuse
# nested user namespaces (including BloodCode's Bubblewrap sandbox).
# Keep the backing directory and Coursier cache writable across the per-mount
# read-only remount below. No host system configuration is modified.
mount --bind "$state" "$state"
mount --bind /var/cache/coursier/1000 /var/cache/coursier/1000
mount -o remount,bind,ro /
mount --bind "$shared" "$state/run/user/1000"
# Expose only the SBX agent socket, not the rest of the outer /run. The relay
# may disappear between the bootstrap probe and this optional bind.
agent_socket=/run/ssh-agent.sock
if [[ -f "$state/run/ssh-agent.sock" ]]; then
  if [[ -S "$agent_socket" && ! -L "$agent_socket" && -O "$agent_socket" ]] &&
      mount --bind "$agent_socket" "$state/run/ssh-agent.sock"; then
    mv -- "$state/git-signing.gitconfig" "$state/home/.gitconfig"
    printf '%s\n' 'SSH_AUTH_SOCK="/run/ssh-agent.sock"' >> "$state/user-units/yallmo-dev.env"
  else
    rm -f -- "$state/run/ssh-agent.sock" "$state/git-signing.gitconfig"
    printf '%s\n' 'SBX SSH agent bind unavailable; continuing without Git signing defaults' >&2
  fi
fi
mount --rbind "$state/run" /run
mount --bind "$state/units" /etc/systemd/system
mount --bind "$state/user-units" /etc/systemd/user
mount --bind "$state/machine-id" /etc/machine-id
mount -o remount,bind,ro /etc/machine-id
# Expose only the newly allocated child cgroup, never the outer hierarchy.
mount --bind "$cgroup" /sys/fs/cgroup
[[ "$(sed -n 's/^0:://p' /proc/self/cgroup)" == / ]]
# A minimal private /dev: no outer console or device-directory writes.
mkdir -p /run/source-dev
mount --bind /dev /run/source-dev
mount -t tmpfs -o size=2m,mode=755 tmpfs /dev
for node in null zero full random urandom; do
  touch "/dev/$node"
  mount --bind "/run/source-dev/$node" "/dev/$node"
done
touch /dev/console
# sbx exec captures stderr with an anonymous pipe, which is not a bind-mountable
# filesystem path. A private regular file is mountable even without a TTY.
mount --bind "$state/console.log" /dev/console
ln -s /proc/self/fd /dev/fd
ln -s /proc/self/fd/0 /dev/stdin
ln -s /proc/self/fd/1 /dev/stdout
ln -s /proc/self/fd/2 /dev/stderr

# Reuse only the public sbt boot cache, not the outer agent's home or profiles.
mount --bind /home/agent/.sbt/boot "$state/home/.sbt/boot"
mount -o remount,bind,rw "$state/home/.sbt/boot"
# Java derives user.home from passwd, not just HOME. Give both paths the same
# private home, including its boot-cache submount, before starting agent.
mount --rbind "$state/home" /home/agent
# Mount this last: it hides the bootstrap backing path under the outer /tmp,
# while the private /run and unit mounts retain their references to it.
mount --bind "$state/tmp" /tmp
exec /usr/lib/systemd/systemd --unit=yallmo-namespace.target --log-target=console --log-color=no


# Sourced by agent's outer shells only. Never change root/other users or the
# application's in-namespace runtime settings. No commands are wrapped/aliased.
if [ "$(id -u)" = 1000 ] && [ ! -d /run/systemd/system ]; then
  export DBUS_SESSION_BUS_ADDRESS=unix:path=/run/yallmo-service/user/bus
  unset XDG_RUNTIME_DIR
fi

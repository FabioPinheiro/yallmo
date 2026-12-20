#!/bin/bash
set -euo pipefail
notify_socket="${NOTIFY_SOCKET:?Run through yallmo-dev.service}"
unset NOTIFY_SOCKET
service_dir="${BASH_SOURCE[0]%/*}/.."

/usr/bin/python3 "$service_dir/output.py" bundle
# Only the probe reports readiness; systemd kills it with the unit on timeout.
NOTIFY_SOCKET="$notify_socket" /usr/bin/python3 "$service_dir/ready.py" &
exec /usr/bin/python3 "$service_dir/output.py" run

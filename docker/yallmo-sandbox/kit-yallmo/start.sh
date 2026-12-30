#!/usr/bin/env bash
# Boot prepares systemd only. Yallmo and Pi are started explicitly by the user.
set -euo pipefail
if [[ "${SBX_CRED_OPENAI_MODE:-}" != oauth ]]; then
  printf 'ChatGPT needs host OAuth: run sbx secret set openai --oauth and approve this kit.\n' >&2
fi
if [[ -z "${WORKSPACE_DIR:-}" ]]; then
  printf 'Missing WORKSPACE_DIR: launch through SBX with workspace: . to mount the checkout.\n' >&2
  exit 1
fi
if ! cd -- "$WORKSPACE_DIR"; then
  printf 'Cannot enter SDK WORKSPACE_DIR: %s. Check that the checkout is mounted and accessible.\n' "$WORKSPACE_DIR" >&2
  exit 1
fi
# Keep Bash as the workload default; an optional Zsh mixin can supply /bin/zsh.
shell="${YALLMO_SHELL:-/bin/bash}"
case "$shell" in
  /bin/bash|/bin/zsh) ;;
  *) printf 'Unsupported YALLMO_SHELL: choose /bin/bash or /bin/zsh.\n' >&2; exit 1 ;;
esac
if [[ ! -x "$shell" ]]; then
  printf 'Selected shell %s is not installed; include its kit and recreate the sandbox.\n' "$shell" >&2
  exit 1
fi
# Configure the real systemctl client; no application-control wrapper or alias.
source /usr/local/libexec/yallmo-user-bus.sh
# Wait only for the manager's query interface, never start/build Yallmo here.
if ! BASH_ENV=/usr/local/libexec/yallmo-user-bus.sh timeout 180 /bin/bash --noprofile --norc -c '
  until /usr/bin/systemctl --user show yallmo-dev.service --property=LoadState --value 2>/dev/null | grep -qx loaded; do
    sleep 0.25
  done
'; then
  printf 'Private systemd manager unavailable. Inspect /run/yallmo-service/manager.log.\n' >&2
else
  /usr/bin/python3 -I /opt/yallmo-service/yallmo_service/environment.py \
    /run/yallmo-service/user/yallmo-workload.env
fi
printf 'Start Yallmo: systemctl --user start yallmo-dev.service (not started at SBX boot).\n' >&2
printf 'Logs: tail -F %s/logs/yallmo.log\n' "$WORKSPACE_DIR/yallmo-storage" >&2
printf 'Website: http://127.0.0.1:8080\n' >&2
export SHELL="$shell"
exec "$shell" "$@"

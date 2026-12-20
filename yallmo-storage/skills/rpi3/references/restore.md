# Restore / reproduce the installation

This is a **manual recovery procedure**, not permission to deploy or reboot.
Read `../assets/program/PROVENANCE.md` first. The bundled source was reconstructed
from the recorded setup, not freshly copied from a reachable Pi. Reconcile it
with the live files before replacing an existing installation.

## Preconditions

- A known Raspberry Pi 3 B+ / compatible Linux host with working HDMI/KMS and
  `/dev/fb0`. The recorded OS is Debian 13 aarch64, Python 3.13 on the device.
- A reliable power path and working SSH or local console for recovery.
- The user account `fabio` exists. The system unit hardcodes that account and
  `/home/fabio`; adapt all paths and identity fields deliberately for another user.
- A shared Google Photos album approved by its owner. No account password or
  exported Google login cookies are needed.
- Required tools: Python with venv support, `chvt` (Debian's `kbd` package),
  systemd/logind and NetworkManager if reproducing the Wi-Fi recovery path.
- No display server, compositor, desktop, browser, or display manager is required.

Check first, rather than installing blindly:

```sh
uname -m
head -12 /etc/os-release
id fabio
ls -l /dev/fb0
command -v python3 chvt
python3 -m venv --help >/dev/null
```

If prerequisites are missing and installing packages is approved, Debian examples:

```sh
sudo apt-get update
sudo apt-get install python3-venv kbd
```

`kmsprint` and `vcgencmd` are useful diagnostics but not renderer dependencies.
Package availability differs between Debian and Raspberry Pi images; do not
invent a package name or replace the distribution just to obtain a diagnostic.

## Stage and preserve

Copy **this skill directory only**, not repository SSH keys, to a staging directory
on the Pi, for example `/home/fabio/rpi3-skill`. Use the saved authenticated route
or an explicitly checked scp destination. Do not copy `.venv`, live config, photos,
or manifests into the skill for convenience.

The following commands run **on the Pi as fabio**, not in the local repository:

```sh
BUNDLE=/home/fabio/rpi3-skill/assets
test -f "$BUNDLE/program/PROVENANCE.md"
test -f "$BUNDLE/systemd/photo-frame-display.service"
```

Before replacing an existing deployment:

1. Record system/user service state, live configuration, package versions and
   file hashes. Keep private config backups in a mode-0700 directory on the Pi.
2. Back up the program and units to that private directory. Do not put its album
   URL or network secrets into Git. Preserve existing caches unless explicitly
   asked to clear them.
3. With authorization, stop the system renderer and an active user sync:

```sh
sudo systemctl stop photo-frame-display.service
systemctl --user stop photo-frame-sync.service
```

For a fresh deployment those units do not exist yet; check before stopping them.
Do not treat “unit not found” as a reason to stop unrelated display/network services.

## Program and configuration

```sh
install -d -m 700 /home/fabio/photo-frame
for file in frame.py console.py display-mode.py requirements.lock test_frame.py test_console.py; do
  install -m 600 "$BUNDLE/program/$file" "/home/fabio/photo-frame/$file"
done

# Fresh install only: do not overwrite an existing approved album/settings.
if [ ! -f /home/fabio/photo-frame/config.json ]; then
  install -m 600 "$BUNDLE/program/config.example.json" /home/fabio/photo-frame/config.json
fi
```

Edit the private `config.json` to replace the album placeholder before syncing.
Validate that only intended settings changed. The default example is 5 seconds,
shuffle, landscape orientation, 2048x1152 download bounds, a 2048 MiB cache,
fb0 and tty7. For vertical mounting, use the
[portrait instructions](operations.md#mount-the-screen-in-portrait).

Create/use an isolated environment, **without sudo pip**:

```sh
python3 -m venv /home/fabio/photo-frame/.venv
/home/fabio/photo-frame/.venv/bin/pip install -r /home/fabio/photo-frame/requirements.lock
cd /home/fabio/photo-frame
.venv/bin/python -m unittest -v
```

The lock records the versions from the setup session. If a package/version or
wheel is unavailable on the target, stop and report that mismatch; do not
silently update dependencies while calling the result an exact restoration.
Passing the offline tests is not a hardware test or proof of a Google API
format that may change. See [source provenance](../assets/program/PROVENANCE.md)
for recorded test runs.

If needed, append (never replace) video membership and enable lingering:

```sh
sudo usermod -aG video fabio
sudo loginctl enable-linger fabio
```

An existing login/user manager may need a new session to acquire new groups.
The display unit explicitly includes supplementary video; do not grant world
write permissions to framebuffer/tty devices.

## Install systemd units

```sh
install -d -m 700 /home/fabio/.config/systemd/user
install -m 644 "$BUNDLE/systemd/photo-frame-sync.service" /home/fabio/.config/systemd/user/
install -m 644 "$BUNDLE/systemd/photo-frame-sync.timer" /home/fabio/.config/systemd/user/
sudo install -o root -g root -m 644 "$BUNDLE/systemd/photo-frame-display.service" /etc/systemd/system/
```

If the original **user** `photo-frame.service` still exists, retire only that
known old renderer: disable/stop it and back up its unit outside the user unit
search path. Do not run both renderers. The live setup moved it to
`/home/fabio/photo-frame/legacy-photo-frame.service`.

```sh
sudo systemctl daemon-reload
systemctl --user daemon-reload
sudo systemd-analyze verify /etc/systemd/system/photo-frame-display.service
systemd-analyze --user verify \
  /home/fabio/.config/systemd/user/photo-frame-sync.service \
  /home/fabio/.config/systemd/user/photo-frame-sync.timer

sudo systemctl enable --now photo-frame-display.service
systemctl --user enable --now photo-frame-sync.timer
systemctl --user start --no-block photo-frame-sync.service
```

Do not change `StandardInput=tty` or remove the controlling terminal while still
using `console.py`: it intentionally rejects an unrelated terminal or an SSH PTY.
`test-display` also expects the dedicated console; do not run it directly from an
SSH terminal as if it were the original, console-unaware renderer.

## Validate deliberately

```sh
systemctl is-active photo-frame-display.service
systemctl is-enabled photo-frame-display.service
systemctl --user is-enabled photo-frame-sync.timer
loginctl show-user fabio -p Linger
journalctl -u photo-frame-display.service -n 12 --no-pager
systemctl --user status photo-frame-sync.service --no-pager -n 8
```

Confirm with the operator:

1. A photo is visible and uncropped on the actual screen.
2. Ctrl+Alt+F2 provides a usable text console; Ctrl+Alt+F7 returns to the photo.
3. No console text overlays or repeated HDMI timing banners occur.
4. Initial download progresses without exhausting disk/memory.
5. Cached photos continue when internet is unavailable.
6. With explicit reboot approval, display starts and Wi-Fi reconnects without
   logging in. A unit enabled on disk is not itself a boot test.

Do not install an HDMI boot override by default. Keep automatic mode selection
for the working bigger TV. The optional helper and its safe return to `auto`
are documented in troubleshooting.md; an EDID firmware repair was **not**
completed or established as necessary for every display.

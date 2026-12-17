# Source provenance and validation

## Status: reconstructed recovery/reference bundle

**These files were not freshly downloaded from the Pi.** SSH failed before
handshake while this skill was being created. Program, tests, dependency pins
and service definitions were reconstructed from their recorded writes, source
reads and subsequent edits in the setup conversation.

The bundle represents the last known implementation, including:

- tty7 ownership and VT release/acquire protocol;
- no redundant framebuffer unblank requests;
- paginated shared-album sync and local JPEG cache;
- 640x480 test / automatic-mode helper;
- the system display unit and the two user sync units.

It is not a claim of byte-for-byte equality with the current device. Formatting
or package-name casing may be normalized. It also intentionally preserves known
runtime limitations rather than silently refactoring a deployed program during
a documentation request. Compare against live sources before any deployment.

`config.example.json` is **a sanitized template**, not a copy of the live config.
Its interval reflects the final requested **5 seconds**, with shuffle enabled.
The current album capability URL is deliberately not included. Do not copy the
template over a working live config without explicitly restoring its album URL.

## Included / excluded

Included:

- `frame.py`, `console.py`, `display-mode.py`;
- the 17 recorded offline tests in `test_frame.py` and `test_console.py`;
- `requirements.lock` matching the recorded installed versions;
- three current systemd definitions under `../systemd/`;
- configuration template and operational/restore references.

Excluded:

- photos, cache, manifest/title and download status;
- `.venv`, pip downloads and runtime state;
- live shared-album URLs, passwords, Wi-Fi keyfiles, Google account data;
- SSH private keys, raw EDID dumps and an unverified repaired EDID;
- the superseded user-only display unit (its retirement is documented).

## Local checks completed

In a temporary environment outside the repository:

- Python **3.14.4** (the recorded Pi used Python 3.13).
- Installed the exact versions in `requirements.lock`, successfully.
- All **17 unit tests passed** on the bundled source.
- Tested the helper's pure `transform()` without touching `/boot` or rebooting:
  low-mode addition, idempotency, return to automatic, automatic no-op, conflicting
  override protection, and multiline-input rejection.
- Markdown link targets, JSON template and Python syntax checked locally.

Framebuffer ioctls and tty behavior were mocked in those offline tests. Hardware
VT switching and graphics output were tested earlier on the Pi during setup,
not rerun during skill creation. systemd units were previously validated on the
Pi; do not treat local parsing as a new systemd/hardware integration test.

## Refresh when the device is reachable

1. Reconnect using the saved remote route and run a bounded health check.
2. Read current program files in focused chunks; inspect all three active units
   and any drop-ins, not just remembered definitions.
3. Compare hashes of these explicit live files:

```sh
sha256sum /home/fabio/photo-frame/frame.py \
  /home/fabio/photo-frame/console.py \
  /home/fabio/photo-frame/display-mode.py \
  /home/fabio/photo-frame/test_frame.py \
  /home/fabio/photo-frame/test_console.py \
  /home/fabio/photo-frame/requirements.lock \
  /etc/systemd/system/photo-frame-display.service \
  /home/fabio/.config/systemd/user/photo-frame-sync.service \
  /home/fabio/.config/systemd/user/photo-frame-sync.timer
```

4. Copy only those approved code/unit files into the skill if updating the
   reference snapshot. Do not recursively copy `photo-frame/` or include live
   config, photos, keyfiles or credentials.
5. Keep `config.example.json` sanitized. Record settings without its actual URL.
6. Rerun tests, inspect differences and update this provenance, history and the
   asset hash inventory. Do not modify the live Pi just to make hashes match.

`../SHA256SUMS` records hashes of the **local bundle assets**, not live-device
hashes. It is an integrity aid, not evidence that a fresh remote comparison
succeeded. The current source of truth for a running installation is the device.

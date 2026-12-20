# Session evidence and decision record

This summarizes the setup conversation and later recorded Pi checks. Source
provenance is recorded separately.

## Decisions and observed results

| Stage | Evidence / result |
|---|---|
| Initial inspection | Pi 3 Model B+, Debian 13 aarch64, HDMI connected, roughly 1 GiB RAM, no graphical stack installed. |
| Approach | Shared-album downloads plus direct framebuffer rendering, avoiding a desktop/browser and Google account login. |
| Initial privilege boundary | fabio could open/unblank fb0 through video-group membership; sudo still required a password. User lingering was already enabled. |
| Album enumeration | First album had 985 items across four pages (300 + 300 + 300 + 85). Read-only snAcKc pagination was verified beyond the first 300. |
| Initial install | Pillow, NumPy and requests installed in `/home/fabio/photo-frame/.venv`, with dependency freeze recorded. |
| Interrupted setup | A reboot interrupted a write: config.json was found zero-length afterward and was recreated. Program compilation and tests then passed. This is a reason to validate files after interruption, not proof of a particular SD fault. |
| Original service | User display service plus user sync service/timer; cached display and actual photo changes were verified. |
| Console defect | User saw Linux text over photos; the original framebuffer program could also obscure other VTs. |
| Console correction | System renderer on tty7, unprivileged Python process, VT_PROCESS graphics ownership, release/acquire handling, tty1/tty2 retained. Old user renderer disabled and moved to a backup. |
| Console validation | Real-device tty7 graphics -> tty2 text -> tty7, service stop returning to tty1/text, and restart were tested. User's keyboard switching also generated release/acquire logs. Fourteen offline tests passed at that stage. |
| Wi-Fi recovery | wlan0 was disconnected; addresses reported by hostname -I were Docker bridges, not LAN access. Operator reconnected with NetworkManager. Active profile `Kronos_IOT` was saved to a root-only keyfile; autoconnect and unlimited retries enabled. A later reboot successfully reconnected. |
| Power | Both 0x50000 (historical) and 0x50005 (active + historical) were seen repeatedly. A faulty sensor was suggested, not proven. Neither a known-good PSU label nor software flags alone established the physical root cause. |
| Flicker report | Operator saw “HDMI1 1080p@60Hz” after blackouts. A redundant unblank/DPMS loop was discovered and patched, with tests. Seventeen offline tests passed. A source edit alone was explicitly distinguished from restarting the old process. |
| Display comparison | Newer/larger TV worked with the same cable; older Electronia did not at several tests. Operator said the Mac could display on Electronia. |
| Actual output inspection | The framebuffer could remain 1920x1080 while KMS output was 1024x768. Connector reported connected, but EDID was rejected. |
| Electronia details | Kernel logged invalid base-block checksum; rejected descriptors named 19W_LCD_TV, with 1080i60 and 720p60 timings and 80 MHz maximum clock. No repaired EDID was installed. |
| Mode test | Reversible helper added a forced 640x480@60D boot argument. A reboot was explicitly authorized. /proc/cmdline and kmsprint confirmed it applied; operator still reported no image at that point. |
| Return to larger TV | Operator then requested automatic mode and reboot for the bigger screen. The helper's `auto` command was supplied; remote sudo attempts without credentials were reported as not applied. The operator subsequently reported “ok good”; later service startup reflected another reboot. Re-check actual live boot arguments before asserting the current mode. |
| New album | Operator supplied a different link. It was accessible with two photos; config was updated and both cached successfully. Remote restart was initially blocked by sudo and the operator was told to restart it. |
| Interval changes | Requested 30 -> 15 -> 10 -> 8 -> **5 seconds**. The later interval edits and sudo service restarts succeeded. Shuffle remained enabled. |
| Cache Q&A | Hourly and startup sync behavior explained, including empty/inaccessible-album cache retention and the difference between rebooting and restarting only the display. |
| Portrait orientation | Added renderer-only rotation and saved `screen_rotation: 90` for a clockwise-mounted screen. All 18 offline tests passed on the Pi, including both portrait directions. The display restart was blocked by sudo; the running process did not change and the physical orientation was not verified. |
| Power recheck during portrait work | `vcgencmd get_throttled` returned `0x50005` (active undervoltage and throttling plus historical flags). The slideshow was running with a 5-second hold interval. |
| Portrait orientation confirmed | Changed `screen_rotation` to `270` and restarted the system display service successfully. The operator confirmed the display looked right. The observed framebuffer gives a 1080×1920 portrait slideshow area (9:16). |
| Five-minute album checks | Changed the user sync timer from `OnUnitInactiveSec=1h` to `5min`, reloaded and restarted it, and verified it was active, enabled, and had a next run scheduled. Boot delay, failure retry, and the five-second photo hold were unchanged. |

## Known current limitations, not implemented promises

- Google's shared-album interface is unofficial and subject to change.
- No OAuth/private-library integration, video playback, music, animation, or
  slideshow keyboard navigation.
- No immediate manifest/config hot reload; restart the display for an immediate
  album/settings change. Playlist refresh otherwise occurs at a cycle boundary.
- An empty or inaccessible album preserves old cache; deleting the last photo or
  revoking the link does not securely remove offline images.
- Cached images with unchanged media IDs are not necessarily refreshed after edits.
- No confirmed fix or root-cause determination for every Electronia/power symptom.
- No direct DDC acquisition or EDID firmware override was completed.
- No full desktop was installed, nor is one needed for this program.

## Skill creation verification

The Pi's SSH route failed before handshake on two attempts while creating this
skill. No live files were fetched or changed during that work. The local bundle
was reconstructed from the code writes, subsequent edits, source reads, service
unit definitions and command results in the setup conversation.

Local validation of that bundle used a temporary venv, **Python 3.14.4**, and the
recorded pinned dependencies. All **17 offline unit tests passed**. Pure tests
also checked the HDMI helper's add/remove round trip, idempotency, automatic-mode
no-op, existing-override protection and rejection of multiline boot arguments.
These checks do not replace fresh Pi/source comparison, hardware output testing,
or verification that Google's current web responses still match the parser.

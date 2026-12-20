# Inventory and architecture

## Machine and access

Recorded hardware: **Raspberry Pi 3 Model B Plus Rev 1.3**, aarch64, approximately
905 MiB usable RAM, Debian GNU/Linux **13 (trixie)**. Root filesystem is an SD
card (`/dev/mmcblk0p2`), originally 29 GiB with about 21 GiB free. These capacity
figures are historical, not monitoring data.

- SSH target: `fabio@rpi3`, port 22, using the saved remote route.
- The recorded local key path was
  `/Users/fabio/workspace/yallmo/yallmo-storage/ssh/yallmo-sandbox-ssh`.
  This is a path reference only: never copy or display the private key.
- Remote working directory: `/home/fabio`.
- Application: `/home/fabio/photo-frame` (directory mode 0700).
- User `fabio` belongs to `sudo`, `video`, `render`, `input`, `i2c`, and other
  system groups. Re-check actual membership rather than replacing it.
- `video` access permits framebuffer use without running the renderer as root.
- `Linger=yes` permits the user's sync timer to run without an interactive login.

No X server, Wayland compositor, display manager, desktop, or Chromium is needed.
The original user-only renderer could access the framebuffer but did not isolate
it from the Linux text console. That was replaced with the tty7 system service.

## Data flow

```text
Shared Google Photos link (no login)
  -> redirected public /share/ page
  -> AF_initDataCallback JSON album data
  -> paginated read-only snAcKc RPC requests
  -> bounded, Google-resized image downloads
  -> local JPEG cache + atomic manifest
  -> shuffled local playlist
  -> Pillow scale-to-fit + NumPy pixel packing
  -> mmap of /dev/fb0 on dedicated tty7
  -> HDMI monitor / TV
```

Google's shared-album web interface is **undocumented and unofficial**. It may
change. There are no Google OAuth tokens or account cookies in this program.
A shared-album URL is itself a capability: anyone holding it may access photos.
The user supplied the album links; the skill omits their values intentionally.

## Live files

Under `/home/fabio/photo-frame`:

| File | Purpose |
|---|---|
| `frame.py` | Album parsing/pagination, download/cache, framebuffer renderer, CLI |
| `console.py` | Linux virtual-console ownership and release/acquire protocol |
| `display-mode.py` | Reversible 640x480 HDMI boot-mode test; `auto` removes test |
| `config.json` | Private album URL and slideshow settings; mode 0600 |
| `.venv/` | Isolated Python environment; not included in this skill |
| `requirements.lock` | Dependency versions recorded when installed |
| `manifest.json` | Album title, item count, ordered hashed JPEG names; atomic writes |
| `sync-status.json` | Latest sync timestamp, album count, cached count, failed count |
| `cache/` | JPEGs named by SHA-256 of Google media IDs, not original filenames |
| `.sync.lock` | `flock` prevents concurrent sync writers |
| `test_frame.py`, `test_console.py` | Offline regression tests |
| `README.md` | Device-side operating notes; may lag later settings changes |
| `legacy-photo-frame.service` | Backup of retired user display unit; do not enable |
| `diagnostics/` | EDID evidence captured while diagnosing the Electronia |

Do not collect the cache, manifest title, raw album page, network passwords,
`.venv`, or private key merely to refresh this skill.

## Settings

This sanitized example uses the requested 5-second interval and the default
landscape orientation. See the [portrait instructions](operations.md#mount-the-screen-in-portrait)
for the live rotation setting.

```json
{
  "album_url": "REPLACE_WITH_APPROVED_SHARED_GOOGLE_PHOTOS_LINK",
  "interval_seconds": 5,
  "shuffle": true,
  "screen_rotation": 0,
  "download_width": 2048,
  "download_height": 1152,
  "cache_limit_mb": 2048,
  "framebuffer": "/dev/fb0",
  "tty": "/dev/tty7"
}
```

- Preserve the existing live album URL when changing an unrelated setting.
- Image download dimensions are a bounding box, **not** the HDMI resolution.
- Photos are centered on black and not cropped. In portrait mode, fitting uses
  swapped framebuffer dimensions and the finished canvas is counter-rotated.
  Only slideshow pixels are rotated, not the HDMI output mode or text console.
  The observed 1920×1080 framebuffer gives a 1080×1920 portrait slideshow area
  (9:16). The operator confirmed `screen_rotation: 270` looked right.
- EXIF orientation is applied. Cache JPEG quality is 88.
- Video items use a still thumbnail, not video playback. There is no audio,
  slideshow animation, arrow-key navigation, or on-screen menu.
- The renderer reads `config.json` at process startup; settings are not hot-reloaded.
- `interval_seconds` is hold time after rendering. Actual photo-to-photo time
  includes decoding/scaling/writing, so it can exceed the requested interval.

## Services and boot

### System display service

`/etc/systemd/system/photo-frame-display.service`, enabled under
`multi-user.target`:

- Runs the Python process as **fabio**, group fabio, supplementary video.
- systemd supplies `/dev/tty7` as the controlling terminal (`StandardInput=tty`).
- Privileged pre-start executes `chvt 7`; privileged post-stop executes `chvt 1`.
  These are fixed system utilities, not user-writable scripts running as root.
- `TTYReset`, `TTYVHangup`, `TTYVTDisallocate` enabled.
- Conflicts only with getty on tty7; tty1/tty2 remain available.
- Restart on failure after 5 seconds; 20-second start and 15-second stop timeout.
- `NoNewPrivileges=yes`, umask 0077, nice 5, memory limit 220 MiB.
- OpenBLAS/OMP threads limited to 1.
- Logs to the system journal.

### User download service and timer

`~/.config/systemd/user/photo-frame-sync.service`:

- Oneshot `frame.py sync`, running as fabio.
- Retry failure after five minutes, with no start-rate limit.
- Two-hour start timeout; 60-second stop timeout.
- Nice 10, memory limit 220 MiB, CPU quota **50% of one core** (not 50% of the
  entire four-core Pi), single OpenBLAS/OMP thread, umask 0077.

`~/.config/systemd/user/photo-frame-sync.timer`:

- `OnBootSec=45s`, `OnUnitInactiveSec=5min`, `AccuracySec=30s`.
- Checks shortly after boot and about five minutes after each completed sync.
  The five-second display interval is independent.
- User lingering is required for operation without a logged-in user.
- The display does not wait for networking or a completed sync: cached photos
  are usable immediately. A fresh empty cache waits for the first image.

## Renderer / virtual console details

`console.py` puts only tty7 into **KD_GRAPHICS**, preventing console text/cursor
from appearing over the slideshow. It uses **VT_PROCESS**, not just KD_GRAPHICS
with VT_AUTO, so keyboard console switching continues to work.

- SIGUSR1 queues release; between frame writes, `VT_RELDISP(1)` acknowledges it.
- No framebuffer writes or wake operations while another console is active.
- SIGUSR2 queues acquire; `VT_RELDISP(VT_ACKACQ)` acknowledges it and the current
  photo is redrawn immediately.
- Events are polled at approximately 100 ms while idle.
- Clean exit restores the previous graphics and switching modes.
- The renderer never consumes keyboard input. Type shell commands on tty1/tty2,
  not on the graphical tty7.

`Framebuffer` reads screen info, stride and RGB bitfields, then maps `/dev/fb0`.
It supports common 16- and 32-bit framebuffer layouts. Observed mode was RGB565.
The screen can be 2048x1152, 1920x1080, or another supported resolution; verify
actual HDMI timing using `kmsprint`, particularly after a hotplug.

An important fix prevents redundant `FBIOBLANK` calls. They are power-management
operations, **not** harmless keepalives. The renderer reads the framebuffer's
`blank` sysfs state and sends unblank only when it is nonzero. While idle this is
checked at most every five seconds, as well as when showing a photo.

## Cache semantics and limitations

1. Enumerate the complete album before replacing the manifest or deleting old
   cache entries. Pagination supports up to 100 pages and rejects repeated tokens.
2. An empty/unreadable/unrecognized album is treated as an error: retain the
   existing cache. **Removing the final album photo does not automatically wipe
   the Pi's cache.** Revoking a link also does not erase offline copies.
3. After successful nonempty enumeration, publish the new manifest and delete
   cached JPEGs whose hashed IDs are absent from it. This happens **before all
   newly required downloads necessarily finish**; a changed album plus a network
   failure can temporarily leave few/no usable images.
4. Existing cache entries are skipped; a Google edit under an unchanged media ID
   may not be refetched automatically.
5. Download limit is 30 MiB per image response. Cache budget is 2048 MiB, with up
   to one image of overshoot. Network timeouts are bounded.
6. A startup shuffle builds a playlist of currently cached photos, with no
   immediate repeat at a cycle boundary when at least two images exist.
7. **The playlist is refreshed at the end of a cycle, not on every manifest
   update.** Download completion does not mean immediate display of new images.
   For an immediate album switch, restart the display service after syncing.
8. Removed files in an already-built playlist are skipped with a warning and a
   short delay. The last displayed image can remain visible until another one
   is drawn. Stopping the service restores a text console; it is not a secure
   data-erasure operation.

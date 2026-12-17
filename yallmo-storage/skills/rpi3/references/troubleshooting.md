# Troubleshooting

## First separate the layers

1. Is SSH reachable over the LAN? Do not confuse Docker bridges with Wi-Fi.
2. Is the display service active and the expected VT selected?
3. Are cached images available, and do logs show successful rendering?
4. Does the HDMI connector report connected? Does it have a readable EDID?
5. What signal timing is actually being sent, rather than just framebuffer size?
6. Is the TV displaying an image, or merely detecting/reacquiring a signal?

A running Python process is not proof of a visible image. Physical display
confirmation must come from the operator, a capture device, or other direct
visual evidence.

## Bounded inspection on the Pi

```sh
uptime
vcgencmd get_throttled
head -1 /sys/class/tty/tty0/active
head -1 /sys/class/graphics/fb0/virtual_size
head -1 /sys/class/graphics/fb0/blank
systemctl show photo-frame-display.service -p ActiveState -p MainPID -p NRestarts
journalctl -b -u photo-frame-display.service -n 15 --no-pager
kmsprint | head -20
```

Inspect connector state, without assuming the card number is stable:

```sh
for d in /sys/class/drm/card*-HDMI-*; do
  [ -d "$d" ] || continue
  printf '\n%s\n' "$d"
  head -1 "$d/status"
  printf 'EDID bytes: '; wc -c <"$d/edid"
  head -12 "$d/modes"
done
```

Kernel evidence (read-only and bounded):

```sh
journalctl -b -k --no-pager --grep='[Ee][Dd][Ii][Dd]|[Dd][Dd][Cc]|[Uu]ndervoltage|[Vv]oltage normali|[Hh][Dd][Mm][Ii]' -n 25
```

## Console text on top of photos

This happened with the original user framebuffer renderer. It wrote over the
same framebuffer used by getty, without acquiring a graphics VT, and kept
painting even when the operator tried another text console.

Correct implementation:

- One renderer on **tty7**, managed by the **system** unit.
- `KD_GRAPHICS` hides text/cursor only there.
- `VT_PROCESS` release/acquire protocol permits switching.
- No framebuffer writes or screen-wake operations after release acknowledgment.
- tty1 and tty2 gettys remain available.

Check for old/duplicate processes and the retired user unit. Never resolve this
by hiding all gettys, world-writable tty devices, granting root to the Python
program, or continuously repainting faster than the text console.

The live test verified switching tty7 -> tty2 -> tty7, text mode on tty2, text
restoration on stop, and successful restart. Keyboard function-key variations
(Fn key) and actually typing at a login prompt are separate operator checks.

## Brief blackouts / “HDMI1 1080p@60Hz” banner

A monitor re-showing its input/timing banner strongly suggests signal
reacquisition. It does not by itself identify a bad cable: display power-management
operations, modesets, the sink, HDMI negotiation and power instability can also
cause it.

A software defect was found and patched: the renderer sent `FBIOBLANK(0)` even
when already unblanked, initially as often as every 100 ms. That is a driver DPMS
operation, not a harmless activity ping. The corrected `wake()` reads sysfs and
issues an ioctl only if blank state is not zero. Idle checks are limited to one
per five seconds. Tests verify zero redundant ioctls for an on screen.

Confirm the fixed code is **loaded**, not merely edited on disk. A process
started before the patch still runs the old implementation until restart:

```sh
systemctl show photo-frame-display.service -p ExecMainStartTimestamp
stat /home/fabio/photo-frame/frame.py
sudo systemctl restart photo-frame-display.service
```

One screen switch during an intentional restart is expected. Do not claim that
this patch proves all flicker is fixed: hardware/EDID/power issues also existed.

## HDMI connected, but TV says no image / no signal

`status=connected` indicates connector hot-plug detection, **not** a successful
usable image. `EDID bytes: 0` can mean missing or rejected identification data.
The listed modes may then be kernel fallbacks, **not** the TV's own capabilities.

Check the correct TV input and power state, compare the same cable with a known
working display/source, and obtain the exact model or known working timing.
Physical screen size is not a resolution specification.

### Framebuffer is not necessarily the actual signal

During the Electronia test, `/sys/class/graphics/fb0/virtual_size` was 1920x1080
but `kmsprint` showed a **1024x768@60** CRTC scanning a 1024x768 portion of that
framebuffer. Do not conclude that HDMI is sending 1080p from framebuffer size
alone. The original boot/display combination also used 2048x1152.

### Electronia evidence

- The same HDMI cable worked with a newer, larger TV.
- The operator reported the Electronia could display output from a Mac.
- Pi hot-plug detection reported connected; sysfs EDID was empty.
- Kernel logs explicitly reported **EDID block 0 checksum invalid**, and printed
  the rejected base block. This is stronger evidence than “EDID unavailable.”
- Parsed descriptors identified **19W_LCD_TV** and advertised approximately
  **1920x1080 interlaced at 60 Hz** and **1280x720 progressive at 60 Hz**; a range
  descriptor declared a maximum pixel clock of **80 MHz**.
- Do not interpret that as support for 1080p60 (148.5 MHz). Do not assume every
  byte of a checksum-invalid block is reliable, or that correcting only a
  checksum repairs a corrupted EDID. A direct, repeated read or the Mac's known
  working timing is the better next reference.
- A forced **640x480@59.94/60** mode was verified in both `/proc/cmdline` and
  `kmsprint`; the operator still reported no image at that point.
- No EDID firmware override was installed or validated. A proposed direct DDC
  read was not completed in this record.

A Mac working does not prove a Pi software-only cause, nor does it mean the TV
is broken. Different source devices can handle invalid EDID and signal timing
differently. Do not keep changing random modes without checking what actually
applied and what the sink accepts.

### Reversible mode helper

The installed `display-mode.py` supports **only** a conservative `low` test and
`auto`; it is not a general resolution configurator.

```sh
# ONLY with approval to change boot configuration and reboot:
sudo python3 /home/fabio/photo-frame/display-mode.py low && sudo reboot

# Return to automatic selection, with the intended screen connected and on:
sudo python3 /home/fabio/photo-frame/display-mode.py auto && sudo reboot
```

`low` adds `video=HDMI-A-1:640x480@60D` to `/boot/firmware/cmdline.txt`, preserving
other arguments. It refuses to overwrite a different HDMI-A-1 override. It saves
an initial backup as `cmdline.txt.before-photo-frame-test`. `auto` removes only
this helper's token; it does not blindly overwrite subsequent boot changes from
that backup. Writes use a temporary file, fsync, atomic replace and sync.

Verify the running command line and actual mode after reboot. Do not assume a
successful file edit changed the currently running output. The Pi uses
`dtoverlay=vc4-kms-v3d` and `disable_fw_kms_setup=1`; old firmware-only `hdmi_group`
recipes are not a substitute for checking the modern KMS configuration.

## Undervoltage

Observed readings alternated between **0x50000** and **0x50005**:

| Value/bit | Meaning |
|---|---|
| `0x50000` | Historical undervoltage and throttling; neither active at that sample |
| `0x50005` | Historical flags plus current undervoltage and current throttling |
| bit 0 | Current undervoltage |
| bit 2 | Current throttling |
| bit 16 | Undervoltage occurred earlier in this boot |
| bit 18 | Throttling occurred earlier in this boot |

Reboot clears historical flags, not a physical supply-path problem. A good supply
rating alone does not establish adequate voltage at the board under load.
Cable/connector resistance, peripherals, board faults and detection faults need
to be distinguished with evidence. A detection fault was suggested by the user,
not demonstrated. Do not dismiss a current flag as a sensor bug, claim the
supply is definitely bad, or hide the warning.

Recommended Pi 3 B+ starting point: reliable 5.1 V / 2.5 A micro-USB supply,
short low-resistance cable and unnecessary USB loads removed. Actual voltage
measurement at the Pi under load is stronger evidence than the label on a PSU.
Undervoltage can destabilize networking, HDMI and SD writes, but it was **not
proven** to be the cause of each symptom in this setup.

## Unreachable SSH

- A saved remote route/status is not an end-to-end health check.
- “Connection lost before handshake” was observed repeatedly; it does not prove
  an SSH password problem or identify the root cause.
- Inspect Wi-Fi/Ethernet via local keyboard, the working TV, router device list,
  or Ethernet recovery. Do not repeatedly reboot a power-unstable Pi blindly.
- Keep display issues separate from networking: the cached slideshow works
  without internet and can continue while SSH is unreachable.
- If the Pi is unavailable while refreshing this skill, preserve that uncertainty
  in source provenance rather than claiming a fresh source copy or live test.

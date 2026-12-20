# Operations

All commands in this reference run **on the Pi as fabio**, unless explicitly
marked local. Check SSH routing before using read/edit/write tools.

## Connect and inspect

Use `remote(action="reconnect")` to restore the saved SSH route. A useful bounded
check is:

```sh
hostname
uptime
id
systemctl is-active photo-frame-display.service
systemctl --user is-active photo-frame-sync.timer
```

If reconnect fails, report it; do not silently operate on a similarly named local
path. When returning to edit this local skill, disconnect the remote route.

## Change the interval or shuffle

Read `/home/fabio/photo-frame/config.json`, change only the requested property,
and preserve the album URL and other settings. Final requested interval: **5 s**.

```json
"interval_seconds": 5,
"shuffle": true
```

Then apply it:

```sh
sudo systemctl restart photo-frame-display.service
```

Check actual restart and recent logs:

```sh
systemctl show photo-frame-display.service -p ActiveState -p ExecMainStartTimestamp -p NRestarts
journalctl -u photo-frame-display.service -n 8 --no-pager
```

If sudo fails, say **settings saved, restart pending**, not “photos now change at
the new interval.” Do not intentionally crash the process as a sudo workaround.
On the next boot it will read the saved configuration.

## Mount the screen in portrait

Set `screen_rotation` in `/home/fabio/photo-frame/config.json`, preserving the
private album URL and all other settings. Choose the physical rotation **as
viewed from the front**:

| Value | Monitor position |
|---|---|
| `0` (or omitted) | Landscape |
| `90` | Turned clockwise |
| `270` | Turned counterclockwise |

Restart only `photo-frame-display.service` with `sudo systemctl restart
photo-frame-display.service`. No reboot, HDMI mode change, or album sync is
needed. The renderer fits each photo into the portrait area without cropping,
then rotates the pixels for the physical screen. Text consoles are not rotated.

Check that the startup log shows the chosen value (`screen rotation: 270 degrees`
on the confirmed setup) and that photos are being drawn. Ask someone at the monitor to confirm
that photos are upright; if they're upside down, switch between `90` and `270`
and restart again. If sudo is unavailable, report the saved setting separately
from the still-running process.

## Change the album

1. Confirm the operator supplied/approved a Google Photos **shared album link**.
2. Test access without Google login; avoid printing HTML, image URLs, album
   metadata, cookies, or capability tokens into public logs.
3. Check whether a sync is active before changing its configuration. If needed,
   stop the user's sync service first so an old sync cannot republish its album
   after the change.
4. Change only `album_url` in the private live config.
5. Run a sync. For a small album, waiting for the oneshot to finish is convenient:

```sh
systemctl --user start photo-frame-sync.service
```

For larger albums, return immediately and inspect progress instead:

```sh
systemctl --user start --no-block photo-frame-sync.service
systemctl --user status photo-frame-sync.service --no-pager -n 8
```

6. Verify counts in `sync-status.json` and `manifest.json` without dumping the
   entire list or album title. Cached count may be below album count while the
   download is running or after a failure.
7. To show the new album immediately:

```sh
sudo systemctl restart photo-frame-display.service
```

The manifest is not a hot-reload signal to the existing renderer: it retains its
current playlist until a cycle ends. Do not promise immediate changes without a
restart or direct display evidence.

### New or removed photos

The sync downloads new photos and deletes cached items absent from a
successfully enumerated **nonempty** album. The timer checks shortly after boot
and five minutes after each sync finishes. The renderer picks up the new
playlist at the next cycle boundary; timer activation alone does not mean new
photos are already visible. Offline operation cannot detect remote edits;
cached photos keep playing.

Request an immediate check, without sudo:

```sh
systemctl --user start --no-block photo-frame-sync.service
```

**Important exceptions:** empty/inaccessible albums retain the old cache;
existing IDs are not redownloaded merely because their remote photo was edited;
an already-drawn image may remain visible until replaced. See setup.md for exact
cache/playlist behavior.

## Change the album update schedule

Edit `OnUnitInactiveSec` in
`~/.config/systemd/user/photo-frame-sync.timer` (currently `5min`). It counts
from completion of the previous sync, so a long sync does not overlap the
next run. `OnBootSec=45s` and `AccuracySec=30s` are unchanged. The service's
five-minute retry after failure is a separate setting.

Apply and verify as `fabio`, without sudo or a display restart:

```sh
systemctl --user daemon-reload
systemctl --user restart photo-frame-sync.timer
systemctl --user show photo-frame-sync.timer -p ActiveState -p UnitFileState -p TimersMonotonic
systemctl --user list-timers photo-frame-sync.timer --no-pager
```

## Keyboard and console access

| Shortcut | Destination |
|---|---|
| Ctrl+Alt+F1 | Original text login console |
| Ctrl+Alt+F2 | Second text login console |
| Ctrl+Alt+F7 | Slideshow |

Some keyboards require Fn to generate F1/F2/F7. On an attached keyboard Linux may
also accept Alt+Fn from a text console, but use Ctrl+Alt+Fn as the normal guidance.
The slideshow does not provide next/previous/pause keyboard controls.

If photo rendering overwrites a terminal, check the installed source and unit:
that was a bug of the retired renderer, not intended behavior.

```sh
head -1 /sys/class/tty/tty0/active
systemctl status getty@tty1.service getty@tty2.service --no-pager -n 4
journalctl -u photo-frame-display.service -n 12 --no-pager
```

Normal logs show release (“framebuffer writes paused”) when leaving tty7, and
acquire (“restoring photo”) when returning. Do not send SIGUSR1/SIGUSR2 manually:
they are part of the kernel VT handoff protocol, not public slideshow controls.

## Pause, restart and disable

```sh
# Stop display and restore tty1; start it again
sudo systemctl stop photo-frame-display.service
sudo systemctl start photo-frame-display.service

# Inspect the separate sync schedule
systemctl --user list-timers photo-frame-sync.timer

# Disable display and future scheduled sync, then stop an in-progress sync
sudo systemctl disable --now photo-frame-display.service
systemctl --user disable --now photo-frame-sync.timer
systemctl --user stop photo-frame-sync.service

# Re-enable boot operation
sudo systemctl enable --now photo-frame-display.service
systemctl --user enable --now photo-frame-sync.timer
```

Stopping the display does not necessarily stop a download. An inactive,
successfully completed oneshot sync is normal. `systemctl status` can return
exit code 3 for an inactive service without implying a failed sync.

## Safe reboot / screen replacement

A reboot requires authorization; do not reboot merely to inspect the system.
For a different HDMI screen, power it on and connect it before starting the Pi.
A clean reboot gives more reliable mode detection than switching screens while
the framebuffer mapping is in use.

```sh
sudo reboot
# For physical cable/power work where shutdown is appropriate:
sudo poweroff
```

The display starts without login. The sync timer starts without login through
`Linger=yes`. Cached photos work without the internet, including after boot.
Do not confuse internet access with LAN connectivity: SSH needs a reachable LAN
address, while cached display needs neither.

## Wi-Fi recovery

A previous reboot left wlan0 disconnected and no saved Wi-Fi profile. The
operator recovered it using NetworkManager. The final active profile was
`Kronos_IOT`; another profile `Kronos` also existed. Treat names as historical
inventory, not universal defaults.

```sh
nmcli -f DEVICE,TYPE,STATE,CONNECTION device status
nmcli -f NAME,TYPE,AUTOCONNECT connection show
ip -br address
rfkill list
```

`172.17.0.1/16` (docker0) and `172.18.0.1` (a br-* Docker bridge) were **not**
the Wi-Fi LAN address. Leave Docker bridges alone. Use wlan0/eth0, or look in the
router's connected-device list. Ethernet to the router is the simplest recovery
option when available.

### Saved profile exists

```sh
sudo rfkill unblock wifi
sudo nmcli radio wifi on
sudo nmcli --ask connection up id "EXACT_SAVED_PROFILE_NAME" ifname wlan0
```

### No profile exists

First rescan and verify the actual network name:

```sh
nmcli device wifi list ifname wlan0 --rescan yes
sudo nmcli --ask device wifi connect "EXACT_SSID" ifname wlan0
```

Enter passwords only at the terminal prompt. Never put them into a skill,
transcript, command argument, config example, or supervisor message.

An earlier `nmcli device connect wlan0` failed with “A 'wireless' setting is
required if no AP path was given.” Do not keep retrying that generic command
without a Wi-Fi profile or SSID. For a normal WPA-PSK home network, explicit
profile creation is another option (choose a nonconflicting local label):

```sh
sudo nmcli connection add type wifi ifname wlan0 con-name photo-frame-wifi ssid "EXACT_SSID"
sudo nmcli connection modify photo-frame-wifi wifi-sec.key-mgmt wpa-psk connection.autoconnect yes
sudo nmcli --ask connection up photo-frame-wifi
```

`photo-frame-wifi` is only a suggested **profile label**, not an actual SSID or
a profile guaranteed to exist. Do not tell the operator to activate it unless
it was created. Enterprise/open networks need their actual authentication type;
do not assume WPA-PSK for them.

### Persist and retry automatically

For the actual active profile:

```sh
profile=$(nmcli -g GENERAL.CONNECTION device show wlan0)
# Check that the value is a real profile, not empty or --, before changing it.
sudo nmcli connection modify "$profile" connection.autoconnect yes connection.autoconnect-retries 0
nmcli -f connection.id,connection.autoconnect,connection.autoconnect-retries connection show "$profile"
```

`0` retries means forever in NetworkManager. Verify a root-only keyfile exists
under `/etc/NetworkManager/system-connections` **without printing its contents**.
This fixes persistence/retry configuration, not every possible Wi-Fi hardware
or power issue. A subsequent reboot did reconnect successfully during this setup.

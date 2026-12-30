# Elna eXpressive 830L — direct USB connection plan

## Goal and current status

Build a small Linux/Raspberry Pi client that transfers an existing embroidery file through the Elna's **computer-connection USB Type-B port**. This is Direct PC-Link, not USB flash-drive emulation. The Pi acts as the USB host; gadget-mode hardware is not required for this approach.

**Research only.** The workshop machine is not connected. No Linux client, hardware enumeration, successful transfer or sewing validation exists yet. Windows support is documented; Linux compatibility is not established. Do not describe this plan as an implemented capability.

Start with standard JEF, the [workshop fallback format](../machines.md). Keep transport separate from digitization and export. Recreating EmbroideryEditor's design tools, adding JEF+ support or sewing a design is not required for the first transfer milestone.

## Evidence baseline

The following comes from official documentation and download inspection during the initial research, not measurements from the owner's machine.

| Finding | Evidence and limits |
| --- | --- |
| Direct PC-Link exists | The 830L manual, printed page 63 / PDF page 65, describes USB Type-A at the PC, Type-B at the machine, EmbroideryEditor and a separate USB driver. |
| Software is available without the original CD | Elna's EmbroideryEditor page provides the Windows application, installation instructions and a separate USB driver download. The inspected application download was version 4.10. |
| Driver is from Janome | The driver package contains `Jsmc864Installer/32-bit/Jsmc864.inf` and `Jsmc864Installer/64-bit/Jsmc864.inf`, identifying JANOME Corporation and `JSMC864 USB Device`. |
| Candidate device identity | Both inspected INF files match `USB\VID_0a77&PID_0007` (Linux notation `0a77:0007`). Confirm on the actual 830L; do not assume every Elna/Janome uses it. |
| Windows USB stack | The INF includes `WINUSB.INF`, `UmdfDispatcher = WinUsb`, and the user-mode driver `Jsmc864.dll`. The inspected driver version is `1.02.0000`, dated 2024-01-26. |
| Protocol specification | No public 830L/JSMC864 command specification, SDK or verified open-source USB client was found in the initial search. This is a search result, not proof none exists. |

**Working hypothesis:** Linux can probably access the relevant USB interface with libusb, without a custom kernel driver. WinUSB is a useful transport lead, not a description of the application protocol or proof that uploading will work. Interface classes, endpoint addresses/types, session setup, framing, lengths, acknowledgements and completion semantics remain unknown. Do not assume mass storage, serial, HID or bulk transfers before inspection.

### Sources

- [Elna 830L specifications](https://usa.elna.com/produit/expressive-830l/).
- [830L instruction manual — Direct PC-Link, printed page 63](https://usa.elna.com/wp-content/uploads/sites/14/2019/11/IM_eXpressive830L_EN_Final.pdf#page=65).
- [Elna EmbroideryEditor and USB driver downloads](https://global.elna.com/embroidery-editor/) — prefer this page for current versions.
- [Driver archive inspected](https://global.elna.com/wp-content/uploads/sites/3/2025/12/USBdriver-for-elna.zip): outer archive contains `USBdriver for elna/Jsmc864Installer.zip` and installation instructions; the inner archive contains the INF files above. INF text was inspected; driver behavior was not verified.
- [Application archive inspected](https://global.elna.com/wp-content/uploads/sites/3/2026/03/EmbroideryEditorVer.4.10-1.zip): contains `EmbroideryEditor410.exe`. The installer was not executed and bundled help was not yet inspected.
- [libusb](https://libusb.info/), [PyUSB documentation](https://pyusb.readthedocs.io/en/latest/), [USBPcap for Windows](https://github.com/desowin/usbpcap), and [Linux usbmon](https://docs.kernel.org/usb/usbmon.html).

Elna Air Artist Wi-Fi clients, vintage Janome serial bridges, and Brother/Baby Lock mass-storage bridges concern different devices or transports. They do not establish 830L USB compatibility.

## Scope and safety boundaries

- No hardware commands during documentation work or normal design export. Obtain explicit owner approval before any hardware session, including read-only diagnostics and official reference transfers.
- Keep capture files, machine identifiers, installers and experimental outputs in a dedicated project directory outside the skill, for example `./blender/elna-direct-connect-research/`. Keep reusable instructions and source references here; do not commit proprietary binaries or unreviewed full USB captures.
- Use official downloads and legitimately available documentation/software. Check applicable terms before inspecting software internals or redistributing material. Do not bypass authentication, encryption or licensing protections.
- Back up existing user designs through a supported method before experimental writes, and establish sufficient free machine memory. Start with a new short ASCII filename and no overwrite. Use stable power and a known-good data cable, with the machine idle and an operator present.
- No firmware updates, factory resets, formatting, deletion, guessed vendor commands, fuzzing, needle/hoop motion, or remote sewing controls. Read-only protocol requests must also be documented or supported by evidence; USB enumeration is not permission to probe arbitrary commands.
- The manual warns that disconnecting USB or switching off during transfer can lose data and damage machine memory. Software cannot guarantee protection from power loss. Do not intentionally interrupt a real transfer to test recovery; simulate faults offline.
- Do not automatically retry a write after an ambiguous acknowledgement or disconnect: it may already have completed. Require operator review and safe, evidenced status checks.

## Milestones and completion gates

### 0. Preserve evidence and request documentation — offline

- [x] Locate the official manual, software and separate driver download; inspect the driver INF files.
- [ ] Create an evidence index with retrieval dates, source URLs, archive/member names, versions and SHA-256 integrity hashes. Record that initial research did not retain captures or a complete evidence bundle.
- [ ] Ask Elna/Janome for a **Direct PC-Link / JSMC864 USB protocol specification, SDK or Linux integration guidance** for the eXpressive 830L. Ask whether `0a77:0007` applies to this model and whether developers may redistribute an interoperable client.
- [ ] Inspect available help and documentation for supported PC-Link operations, destination folders, filename/size limits, machine state requirements, transfer completion and error handling. Inspect driver/application interfaces only as permitted; distinguish host-side API names from actual USB messages.
- [ ] Document findings and uncertainties without inventing endpoint numbers, packet formats or commands. If new evidence contradicts the baseline, retain the correction and its source.

**Gate:** reproducible source inventory and a precise list of what still requires hardware observation. A documented SDK may replace later protocol-discovery work.

### 1. Enumerate the actual machine — approved hardware session

- [ ] Record Raspberry Pi model, OS/architecture, machine model/firmware, cable and physical port. Use the machine's Type-B computer port, not its Type-A flash-drive socket.
- [ ] Compare `lsusb` before/after connection; collect `lsusb -v -d 0a77:0007` if that ID matches, plus relevant kernel logs. If it differs, record the real ID and stop assuming the published match.
- [ ] Record descriptors, configurations, interface/alternate-setting numbers, endpoints, direction, transfer type and maximum packet sizes. Redact serial numbers from shared artifacts.
- [ ] Identify any bound kernel driver and the least-privilege access needed. Do not detach drivers, change alternate settings or send vendor requests as part of basic discovery. Stop if unexpected storage automounting could cause writes.

**Gate:** actual descriptors are recorded and the transport hypothesis is updated. Detection alone is not a successful connection or transfer.

### 2. Establish an official reference exchange

- [ ] Use a temporary supported Windows environment with the official application and matching driver. Confirm USB passthrough/driver compatibility before relying on a VM; otherwise use a supported Windows PC. This is a research reference, not a dependency of the proposed Linux client.
- [ ] Capture only the relevant device/session with USBPcap/Wireshark. Keep unrelated keyboard, storage and other USB traffic out of shared captures.
- [ ] Record connection/idle behavior, documented status or directory operations if available, then a completed official upload of a small known-good JEF under a unique name. No sewing is needed.
- [ ] Compare a few controlled successful transfers, varying one factor at a time: filename, file size and payload. Use safe design files whose input bytes are retained. Avoid deliberate errors or disconnects on hardware.
- [ ] Record the application's actions, machine screen messages, timings, endpoint traffic, final acknowledgement, filename and local payload hash for each case. Distinguish machine acceptance from merely sending all bytes.

**Gate:** reproducible, annotated successful official transfers, with enough evidence to describe session setup and completion. Captured behavior on a different model is only a lead.

### 3. Write the protocol specification and offline tests

- [ ] Document observed requests/responses, framing, byte order, lengths, sequencing, metadata, payload chunking, acknowledgements, any non-cryptographic integrity checks, status/error codes and transfer finalization. Label each field **documented**, **observed** or **hypothesized**.
- [ ] Cross-check candidate message formats against captures not used to derive them. Unknown commands and fields remain unknown; do not guess by sending variants to the machine.
- [ ] Build sanitized fixtures and a fake transport/simulator. Cover valid transcripts, truncated and malformed responses, wrong lengths, unknown status, timeouts, duplicate responses and ambiguous completion without hardware.
- [ ] Document which operations are confirmed and which are not exposed by the observed protocol. Do not assume directory listing, download, readback or status polling exists.

**Gate:** offline encoder/decoder and session-state tests reproduce the reference exchanges and fail safely on unsupported or ambiguous input. No guessed write command is enabled.

### 4. Implement a minimal Linux client

Prefer Python + PyUSB/libusb for initial iteration, consistent with the embroidery tooling. Reassess only if the actual interface or an official SDK requires another approach.

- [ ] Separate device discovery/access, protocol encoding/decoding, session state, and file preflight. Use an injectable transport so all routine tests run without a machine.
- [ ] Provide a descriptor-only inspection command, then evidenced read-only identification/status operations if supported. Use explicit device selection and a narrow udev rule rather than running the entire client as root. Test access on the Pi's actual architecture.
- [ ] Add file preflight: validate standard JEF using existing inspection/readback, check physical bounds and confirmed filename/file-size limits, compute an integrity hash, and require a new destination name. Keep digitization outside the transfer client.
- [ ] Make upload an explicit opt-in command with a final device/file/destination summary. Serialize access, respect evidenced timeouts and completion semantics, release resources safely, and never retry writes blindly or overwrite silently.
- [ ] Keep USB payload logging opt-in. Expose useful typed/structured errors for unsupported device, permissions, busy state, rejected file, timeout and unknown outcome. Do not treat successful USB writes as successful machine acceptance.

**Gate:** simulated end-to-end transfers and fault tests pass; default operations perform no design writes and cannot trigger sewing. Do not ship a placeholder uploader as functioning support.

### 5. Validate direct transfer on the 830L

- [ ] Obtain explicit approval, then demonstrate discovery and evidenced read-only operations without changing machine contents.
- [ ] Upload the reference JEF under a new name. Confirm machine acceptance and its on-screen file entry, stitch count where available, dimensions, orientation and thread-block order against the original/reference import. If supported, compare downloaded file bytes; otherwise state that byte-for-byte readback was unavailable.
- [ ] Repeat completed transfers across fresh idle sessions and machine reconnects, and demonstrate useful permission/busy errors through safe preflight or simulation. Do not force failures during real writes.
- [ ] Record software versions, model/firmware, fixture hashes, commands, results, remaining limits and operator observations. No autonomous hardware tests in CI.

**Gate:** a repeatable, operator-verified Linux-to-830L upload with explicit acceptance evidence. Label this **transfer validated**, not **sewn/physically validated**. Any later sew-out follows the existing [embroidery validation workflow](evolution-plan.md#2-validate-on-the-elna-expressive-830l), requires separate approval and includes the required PDF guide.

## Deliverables and decision points

1. Source/evidence inventory and hardware descriptor report.
2. A versioned protocol note with field-level confidence labels and sanitized test fixtures.
3. An offline-tested, minimal Linux client plus installation, permissions and safe-use instructions.
4. An operator-verified transfer report with a supported model/firmware matrix and known limits.

Only after direct transfer works should we consider a network service or laptop integration. Network access must not implicitly trigger USB writes or sewing. A USB mass-storage gadget remains a separate fallback project, not evidence that Direct PC-Link works; do not switch approaches silently.

**Next action while disconnected:** milestone 0 — preserve the downloadable evidence, inspect the available help, and request the JSMC864 integration documentation. Do not start by inventing transfer packets.

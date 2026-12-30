# Workshop machines

## 3D printer — Bambu Lab A1 with AMS Lite

| Equipment | Workshop profile |
| --- | --- |
| Build volume | 256 × 256 × 256 mm |
| Installed nozzle | 0.4 mm hardened steel |
| Other nozzles | Standard 0.4 mm and 0.2 mm |
| Filaments | PLA by default; black PETG also available |
| Filament system | AMS Lite, up to four spools |

## Laser cutter — SCULPFUN S9

| Equipment | Workshop profile |
| --- | --- |
| Model | SCULPFUN S9 (S9GJU17AS) |
| Maximum optical output | 5.5 W |
| Electrical input | 12 V, 3 A |
| Wavelength | 450 ± 5 nm |
| Firmware | GRBL 1.1h, build 20220925 |
| USB-to-serial controller | CH340 |
| Stock | Plywood and MDF, typically 5–6 mm thick; not a verified cutting capacity |
| Connection | Not currently connected to a computer |

## Embroidery — Elna eXpressive 830L

| Equipment | Workshop profile |
| --- | --- |
| Usual hoop | Likely 140 × 140 mm; use as a design default and confirm before stitching |
| Maximum machine embroidery area | 200 × 360 mm with the appropriate hoop |
| Main projects | Children's clothing and decorative illustrations |
| Transfer | USB flash drive or documented Windows Direct PC-Link; Linux direct transfer is research only |
| Preferred format | JEF+ (editable JEF) when a verified JEF+ writer is available |
| Fallback format | Standard JEF, which includes thread colour information |
| Other supported formats | JPX and DST (DST omits thread colours) |

See [Elna’s machine specifications](https://usa.elna.com/produit/expressive-830l/) and the [instruction manual, page 62](https://usa.elna.com/wp-content/uploads/sites/14/2019/11/IM_eXpressive830L_EN_Final.pdf#page=64). Direct PC-Link is described on [printed page 63 / PDF page 65](https://usa.elna.com/wp-content/uploads/sites/14/2019/11/IM_eXpressive830L_EN_Final.pdf#page=65).

The [Elna direct USB connection plan](embroidery/elna-direct-connect-plan.md) records the official Janome JSMC864 driver evidence (`0a77:0007`, to be confirmed on the workshop machine), open protocol questions, and approval-gated Linux/Raspberry Pi implementation milestones. No direct Linux transfer has been tested.

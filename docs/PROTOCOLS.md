# Nitrokey 3 firmware update — wire-level implementation spec (Android, raw USB)

Derived by reading the code of the Nitrokey Python SDK `nitrokey` 0.5.2 and `pynitrokey` 0.15.1
(Apache-2.0 OR MIT), installed in `~/sandbox/nitropy/lib/python3.13/site-packages/`.
Paths below are relative to that directory. `fido2` 2.3.0 (Yubico, BSD-2) is installed too and
was read for CTAPHID framing; where something comes from a standard or OS behaviour rather than
from this code, it is marked **[standard]** or **[OS behaviour]**.
Container facts were checked against the real release asset `firmware-nk3-v2.0.0.zip`
(GitHub release `v2.0.0`, fetched 2026-12-18) and parsed with the SDK itself.

Notation: `LE`/`BE` = little/big endian. `u8/u16/u32` unsigned. Hex bytes in `xx` form.

---

## 0. End-to-end sequence (what `nitropy nk3 update` does)

Source: `nitrokey/trussed/updates.py:265-345` (`Updater.update`), `pynitrokey/cli/trussed/update.py:148-162`.

1. Find exactly one NK3 (normal or bootloader mode) by VID/PID (§1).
2. Normal mode: open the CTAPHID interface, `INIT` (§2.1), `STATUS` (done once on open,
   `nitrokey/trussed/_device.py:42`), then `VERSION` (§2.3) and `STATUS` again (§2.4).
   Bootloader mode: no version known; raise warning `update-from-bootloader` (abort unless ignored).
3. Obtain and parse the firmware container (§3); version checks (§6.1); SDK check (§3.3).
4. If no `STATUS` support and image version > 1.3.1: warning `missing-status` (abort unless ignored).
5. Ask user confirmation; compute migrations (§6.2) using the variant from `STATUS` (or bootloader).
6. Normal mode: send admin `UPDATE` (reboot to bootloader, needs a **touch**, §2.5);
   sleep 1 s; poll for the bootloader (§6.3); up to 3 attempts on mboot connection errors.
7. Check the container has an image for `bootloader.variant`; validate that image (§3.4/§3.5).
8. Flash: LPC55 → §4; nRF52 → §5.
9. Poll for the device in normal mode (60 tries, or 500 for the nRF IFS migration, 0.5 s apart),
   read `VERSION`, require equality with the container version, read `STATUS` (§6.4).

---

## 1. USB identification

Sources: `nitrokey/__init__.py:5`, `nitrokey/nk3/__init__.py:17-19`, `nitrokey/nk3/_bootloader.py:23-82`,
`nitrokey/nk3/_device.py:55-63`, `nitrokey/trussed/_bootloader/lpc55_upload/utils/interfaces/device/usb_device.py:145-174`,
`nitrokey/trussed/_bootloader/nrf52.py:188-207`, `fido2/hid/base.py:35-36,95-131`.

| Mode | VID | PID | Interface used by nitropy | How nitropy finds it |
|---|---|---|---|---|
| NK3 firmware (all variants) | `0x20A0` | `0x42B2` | HID, FIDO usage page `0xF1D0`, usage `0x01` (CTAPHID) | `fido2` lists HID devices whose report descriptor has usage page `0xF1D0`/usage `0x01`, then filters VID/PID |
| NK3 LPC55 bootloader (NXP ROM, "mboot") | `0x20A0` | `0x42DD` | HID with numbered reports (§4.1) | `hidapi` `hid.enumerate(vid, pid)` |
| NK3 nRF52 bootloader (Nordic serial DFU) | `0x20A0` | `0x42E8` | Serial port → USB **CDC-ACM** | `pyserial` `list_ports.comports()`, filtered on VID/PID; port must have a USB serial number |

- The NK3 firmware also exposes CCID; nitropy matches it by ATR `3B8F01805D4E6974726F6B657900000000006A`
  (`nk3/_device.py:63`). Not needed for updating.
- **Raw-USB mapping (Android) — [standard]/implementer note**: CTAPHID = interface class `0x03` with
  one interrupt IN and one interrupt OUT endpoint; confirm by fetching the HID report descriptor
  (`bmRequestType 0x81, bRequest 0x06 GET_DESCRIPTOR, wValue 0x2200, wIndex <iface>`) and checking
  `06 D0 F1 09 01` (usage page F1D0, usage 1). LPC55 bootloader = class `0x03` interface.
  nRF52 bootloader = CDC communication interface (class `0x02`, subclass `0x02`) + CDC data
  interface (class `0x0A`) with two bulk endpoints.
- The PID changes at each mode switch, so Android sees a new `UsbDevice` each time and needs USB
  permission again (an `USB_DEVICE_ATTACHED` intent filter listing the three VID/PIDs avoids the
  dialog) — Android behaviour, not from this code.

### Telling variants apart
- In the bootloader: **by PID only** — `0x42DD` ⇒ `Variant.LPC55` (`"lpc55"`), `0x42E8` ⇒ `Variant.NRF52` (`"nrf52"`)
  (`nitrokey/trussed/_bootloader/lpc55.py:48`, `nrf52.py:124`).
- In firmware mode: byte 4 of the admin `STATUS` reply: `0`=USBIP (simulator; update refused), `1`=LPC55, `2`=NRF52
  (`nitrokey/trussed/admin_app.py:85-89,284-287`; `updates.py:108-116`). If the firmware is too old for
  `STATUS`, the variant is only known once the bootloader enumerates.
- Hardware naming in the code: image file names use `nk3xn` for LPC55 and `nk3am` for nRF52
  (FIDO cert comments `"NK3xN/lpc55"`, `"NK3AM/nrf52"`, `nk3/_device.py:79-81`). The code does not
  name retail models; mapping "NFC/3C/3A NFC → xN (LPC55)" and "3A mini → AM (nRF52)" is outside it.
- Anything else (other PID, USBIP variant, multiple devices) → nitropy refuses
  (`pynitrokey/cli/trussed/__init__.py:101-113`; `updates.py:110`).
- UUIDs: LPC55 bootloader = property `0x12` (4×u32, word-swapped, `lpc55.py:73-84`); nRF52 bootloader
  = USB serial number string parsed as hex (`nrf52.py:201`); firmware = admin `UUID` (16 bytes BE).
  None is used in the update path. (`updates.py:476` does `_ = bootloader.uuid` without calling it,
  so no traffic is generated there.)

---

## 2. Normal mode: CTAPHID and the admin app

### 2.1 CTAPHID framing — from `fido2/hid/__init__.py:101-248` (matches CTAP 2.1 §11.2.4 [standard])

- Report size: `descriptor.report_size_out` from the HID report descriptor (64 for full-speed FIDO
  devices [standard]). Every OUT/IN packet is exactly one report, zero-padded (`:194`).
- No HID report ID on the wire. (On Linux hidraw, fido2 prepends a `00` report-ID byte, `fido2/hid/linux.py:43-45`;
  with raw interrupt transfers, send the 64 bytes as-is.)
- **Initialization packet**: `CID (4, BE) | CMD|0x80 (1) | BCNT (2, BE) | data (≤ size-7)`.
- **Continuation packet**: `CID (4, BE) | SEQ (1, 0x00..0x7F) | data (≤ size-5)`; SEQ starts at 0.
  Max message = (64-7) + 128×(64-5) = 7609 bytes [standard].
- Response parsing: CID must equal ours; first packet cmd byte:
  - `0x80|cmd` → payload, length BCNT; continuation SEQ must be 0,1,2… (`& 0x7F`);
  - `0xBB` (KEEPALIVE) → 1 status byte (`1` PROCESSING, `2` UPNEEDED = waiting for touch,
    `fido2/ctap.py:37-41`); ignore and keep reading;
  - `0xBF` (ERROR) → 1 error byte (`fido2/ctap.py:118-166`): `0x01` INVALID_COMMAND, `0x02` INVALID_PARAMETER,
    `0x03` INVALID_LENGTH, `0x04` INVALID_SEQ, `0x05` TIMEOUT, `0x06` CHANNEL_BUSY, `0x0B` INVALID_CHANNEL, `0x7F` OTHER;
  - anything else → treated as INVALID_COMMAND.
- On `CHANNEL_BUSY` fido2 waits 0.1 s and retries the whole call (`:164-181`).
- fido2 sets **no read timeout** on CTAPHID reads (blocking `os.read`, `fido2/hid/base.py:78-79`).
  CANCEL (`0x91`, i.e. `0x80|0x11`, no payload) exists but nitropy never sends it.

**INIT** (`:113-127`): on broadcast CID `FF FF FF FF`, cmd `0x86`, data = 8 random nonce bytes.
Reply (≥17 bytes): `nonce (8) | new CID (4, BE) | CTAPHID protocol version (1) | major | minor | build (1 each) | capabilities (1)`.
Reject if the nonce differs. Capabilities bits: `0x01` WINK, `0x04` CBOR, `0x08` NMSG.

### 2.2 Vendor commands used (`nitrokey/trussed/_connection/__init__.py:30-46`, `admin_app.py:19-36,219-240`, `_connection/ctaphid.py:46-68`)

Two calling conventions, both plain CTAPHID messages on our CID:
- **Legacy admin commands**: CTAPHID command = the admin code itself, data = arguments.
  `UPDATE 0x51`, `REBOOT 0x53`, `RNG 0x60`, `VERSION 0x61`, `UUID 0x62`, `LOCKED 0x63`.
- **Admin-app namespace**: CTAPHID command `0x72` (App.ADMIN), data = `[admin code] + arguments`.
  `STATUS 0x80`, `TEST_SE050 0x81`, `GET_CONFIG 0x82`, `SET_CONFIG 0x83`, `FACTORY_RESET 0x84`,
  `FACTORY_RESET_APP 0x85`, `LIST_AVAILABLE_FIELDS 0x86`.
  (Other vendor commands: `0x70` SECRETS, `0x71` PROVISIONER.)
- A CTAPHID ERROR `0x01` (INVALID_COMMAND) on any admin command means "not supported by this
  firmware" → nitropy treats the result as absent (`admin_app.py:234-240`).
- On the wire the request is fully sent as CTAPHID frames, e.g. VERSION:
  `CID | E1 | 00 01 | 01 | 00…` (cmd `0x61|0x80 = 0xE1`, BCNT 1, data `01`).

### 2.3 VERSION (`admin_app.py:312-320`, `_utils.py:189-217`)
Request: CTAPHID cmd `0x61`, data `01` (one byte; asks for the string form).
Reply:
- **exactly 4 bytes** → `v = u32 BE`; `major = v >> 22`, `minor = (v >> 6) & 0xFFFF`, `patch = v & 0x3F`;
  pre-release unknown → version is **incomplete** (`complete = false`).
- otherwise → UTF-8 string `MAJOR.MINOR.PATCH[-PRE][+BUILD]` (no `v` prefix), e.g. `1.8.2-rc.1`;
  parsed with `Version.from_str` → **complete** (`complete = true`).

### 2.4 STATUS (`admin_app.py:92-100,273-298,60-82`)
Request: CTAPHID cmd `0x72`, data `80`. Reply (variable length; empty reply = error):

| Offset | Size | Field |
|---|---|---|
| 0 | 1 | `init_status` bit flags: `0x01` NFC_ERROR, `0x02` INTERNAL_FLASH_ERROR, `0x04` EXTERNAL_FLASH_ERROR, `0x08` MIGRATION_ERROR, `0x10` SE050_ERROR, `0x20` CONFIG_ERROR, `0x40` RNG_ERROR, `0x80` EXT_FLASH_NEED_REFORMAT |
| 1 | 1 | `ifs_blocks` (free internal-FS blocks) — only if len ≥ 4 |
| 2 | 2 | `efs_blocks` u16 **BE** — only if len ≥ 4 |
| 4 | 1 | variant: 0 USBIP, 1 LPC55, 2 NRF52 (unknown values ignored) — if len ≥ 5 |
| 5 | 1 | model: 0 = Nitrokey 3, 1 = Nitrokey Passkey — if len ≥ 7 |
| 6 | 1 | hardware revision — if len ≥ 7 |

CTAPHID ERROR `0x01` ⇒ firmware has no STATUS (pre-1.3.1).
After update, nitropy shows a critical message if bit `0x80` is set
("EFS is corrupted…", `pynitrokey/cli/trussed/__init__.py:534-550`).

### 2.5 Reboot into bootloader — UPDATE (`admin_app.py:247-266`, `updates.py:455-466`)
Request: CTAPHID cmd `0x51`, **no data** (BCNT 0). The device asks for a touch (LED; KEEPALIVE
`0xBB` with status `02` UPNEEDED while waiting [standard keepalive semantics]).
Outcomes:
- touch given → device reboots into its bootloader; the HID connection drops. Any I/O error
  (OSError in Python) is swallowed as success (`admin_app.py:263-265`). Do not expect a reply.
- touch not given in time → CTAPHID ERROR **`0x03` INVALID_LENGTH** (CCID equivalent SW `6985`)
  ⇒ "The reboot was not confirmed with the touch button" (`updates.py:462-463`).
- The touch-wait duration is decided by the firmware; it is not in this code.

Then nitropy sleeps **1 s** ("needed for udev", `updates.py:466`) before searching for the bootloader.

(`REBOOT 0x53` with no data = reboot to firmware, no touch; not used by the update.)

---

## 3. Firmware container and release assets

### 3.1 Which asset (`nitrokey/trussed/updates.py:131-138`, `nitrokey/updates.py:17,99-146`, `nk3/__init__.py:21-23`)
- Latest: `GET https://api.github.com/repos/Nitrokey/nitrokey-3-firmware/releases/latest`;
  specific: `GET …/releases/tags/<tag>` (404 ⇒ "Failed to find firmware release").
- Release `tag_name` must be `v`-prefixed semver (`Version.from_v_str`).
- Asset = the unique `browser_download_url` matching regex `firmware-nk3-v.*\.zip$`
  (0 or >1 matches ⇒ error). E.g. `firmware-nk3-v2.0.0.zip`. The release also carries loose
  `firmware-nk3xn-lpc55-vX.bin`, `firmware-nk3am-nrf52-vX.ihex`, `sha256sum`, `manifest.json`,
  provisioner images: **not** used by the update.
- After download, `container.version` must equal the tag version (`updates.py:403-407`).

### 3.2 Container format (`nitrokey/trussed/_bootloader/__init__.py:65-109`)
A ZIP. Contents of v2.0.0 (verified):
```
manifest.json
firmware-nk3xn-lpc55-v2.0.0.sb2
firmware-nk3am-nrf52-v2.0.0.zip
sha256sums
```
`sha256sums`: UTF-8 lines `<sha256 lowercase hex><two spaces><file name>`. Every file read
(manifest and each image) must be listed and its SHA-256 must match, else reject.

`manifest.json` (v2.0.0):
```json
{ "device": "Nitrokey 3", "version": "v2.0.0", "pynitrokey": "v0.8.0", "sdk": "v0.3.0",
  "images": { "lpc55": "firmware-nk3xn-lpc55-v2.0.0.sb2", "nrf52": "firmware-nk3am-nrf52-v2.0.0.zip" } }
```
- `device` must equal `"Nitrokey 3"` (`Model.NK3`, `_base.py:20-32`).
- `version`, `pynitrokey` (optional), `sdk` (optional): `v`-prefixed semver.
- `images`: map variant (`"lpc55"`/`"nrf52"`) → file name inside the ZIP. Unknown variant key ⇒ error.
- Image for LPC55 = an NXP **SB2.1** file; for nRF52 = a Nordic DFU **zip package** (§5.1).

### 3.3 Minimum tool version (`updates.py:411-439`)
- If `sdk` present: compare with the installed `nitrokey` SDK version; if `sdk` > SDK ⇒ warning
  `sdk-version` (abort unless ignored). This spec was written from SDK **0.5.2**; an app built from
  it can reasonably treat itself as SDK 0.5.2 (implementer decision).
- Else if `pynitrokey` present and > `v0.4.49` ⇒ abort (or confirm if `--ignore-pynitrokey-version`).

### 3.4 LPC55 image validation (`lpc55.py:25-28,128-174`, `lpc55_upload/sbfile/sb2/headers.py:27-170`, `.../images.py:76-81,265-331`, `.../utils/crypto/cert_blocks.py`, `.../utils/crypto/rkht.py`)
nitropy fully parses the SB2.1 (KEK = 32×`AA`, RFC 3394 key unwrap) and checks:
1. **Product version** (plaintext SB2 header, 96 bytes, all LE except where noted):

   | Off | Size | Field |
   |---|---|---|
   | 0 | 16 | nonce |
   | 20 | 4 | `"STMP"` |
   | 24/25 | 1/1 | header version major/minor (2.1) |
   | 26 | 2 | flags (`0x8000` = SHA-256 present) |
   | 28 | 4 | image_blocks |
   | 32 | 4 | `first_boot_tag_block` (used in §4.3) |
   | 40 | 4 | offset_to_certificate_block (= 208) |
   | 52 | 4 | `"sgtl"` |
   | 56 | 8 | timestamp |
   | 64, 68, 72 | 2 each | product version major/minor/patch, each u16 **BE** holding BCD (pad u16 after each) |

   nitropy: `swap16(LE u16)` → hex string → `int(text, 16)` ⇒ the **raw BCD value** is used as the
   component (`lpc55.py:164-165`). Identical to decimal for 0-9; for ≥10 nitropy would yield 16
   for "10" — see Uncertainties. Must equal `container.version.core()` (`_bootloader/__init__.py:160-165`).
2. **Signer**: cert block at offset 208 (= 96 header + 32 HMAC + 80 key blob): header `"cert"`,
   format `<4s2H6I` (32 bytes: sig, major u16, minor u16, header length u32 = 32, flags, build,
   image_length, cert_count, cert_table_length); then `cert_count` × (`u32 LE len` + X.509 DER);
   then RKHT = 4 × 32-byte root-key hashes. **RKTH = SHA-256(concat of the 4 hashes)** must be
   `050aad3e77791a81e59c5b2ba5a158937e9460ee325d8ccba09734b8fdebb171`, else "not signed by Nitrokey".
   (nitropy also verifies the RSA signature against the cert and decrypts the boot section; the
   ROM re-verifies everything anyway, so a minimal app may stop at the header + RKTH check.)

### 3.5 nRF52 image validation (`nrf52.py:33-115,217-228`, `nk3/__init__.py:24-35`)
See §5.1 for the package. Checks:
1. `manifest.json` → `manifest.application.{bin_file,dat_file}` must exist.
2. Parse `.dat` as protobuf `dfu.Packet` (`nrf52_upload/dfu/dfu-cc.proto`); InitCommand =
   `signed_command.command.init` (or `command.init` if unsigned).
3. `init.app_size == len(bin)`.
4. `init.hash.hash == reverse(SHA-256(bin))` (byte-reversed digest).
5. Version = `init.fw_version` decoded like §2.3 (`>>22`, `>>6 & 0xFFFF`, `& 0x3F`); must equal
   `container.version.core()`. v2.0.0 has `fw_version = 0x00800000`.
6. Signature: `signed_command.signature` (64 bytes) = r‖s each **little-endian**; reverse each 32-byte
   half to get big-endian r, s; verify ECDSA-P256-SHA256 over the **serialized InitCommand bytes**
   (identical to the raw `init` sub-message bytes inside the `.dat`, verified on v2.0.0) with the
   official key (SubjectPublicKeyInfo DER):
   `3059301306072a8648ce3d020106082a8648ce3d03010703420004a0849b19007ccd4661c01c533804b7fd0c4d8c0e7583653f1f36a8331afff298b542bd00a3dc47c16bf428ac4d2864137d63f702d89e5b42674e0549b4232618`.
   A second key "Nitrokey Test" (`…0493e461ab…cdd5d`, `nk3/__init__.py:30-34`) is recognised but
   `is_official = false` ⇒ rejected.
   v2.0.0 init values for reference: `hw_version 52`, `sd_req [0]`, `type 0` (APPLICATION), `hash_type 3` (SHA256),
   `.dat` 209 bytes, `.bin` 510 720 bytes.

### 3.6 FirmwareChecksum (`nitrokey/checksum.py:1-35`, `nitrokey/updates.py:65-67`, `nrf52_upload/dfu/ihex_parser.py:19-71`)
Not used by the update path; used by `Asset.checksum()` on loose release assets, chosen by URL suffix:
- `*.bin` → SHA-256 of the file bytes.
- `*.ihex` → convert Intel HEX to a flat binary, then SHA-256. Conversion: records type `00` data,
  `01` EOF, `02` extended segment address (base = value << 4); any other type (incl. `04`) ⇒ error;
  per-line checksum = two's complement of the byte sum; output spans `[min addr, max addr)` with gaps
  filled with `FF`.
- (Docstring says ".bin for NRF52, .ihex for LPC55"; the actual release assets are the opposite:
  `nk3xn-lpc55-*.bin`, `nk3am-nrf52-*.ihex`. The code only looks at the suffix.)
Related "inner checksum" (`FirmwareMetadata.inner_checksum`): nRF52 = SHA-256(`.bin`); LPC55 = SHA-256 of
the single SB2 load-command payload (MBI) truncated at the u32 LE at MBI offset `0x28`, with bytes
`0x20..0x2A` (11 bytes) replaced by zeros; requires MBI byte `0x24 == 0x04` (`lpc55.py:128-159`).

---

## 4. LPC55 bootloader (NXP ROM "mboot" over USB HID)

### 4.1 HID transport (`lpc55_upload/mboot/protocol/bulk_protocol.py:24-120`, `.../utils/interfaces/device/usb_device.py:44,98-136`)
Numbered HID reports; every frame (OUT and IN) is:
```
report_id (u8) | 0x00 (u8) | payload_len (u16 LE) | payload (payload_len bytes)
```
Report IDs: `0x01` CMD_OUT, `0x02` DATA_OUT, `0x03` CMD_IN, `0x04` DATA_IN.
- OUT: nitropy writes **exactly 4 + payload bytes, no padding** (hidapi `write`; on Linux the
  interrupt OUT transfer is that long). On raw USB: interrupt OUT transfer of those bytes, report ID
  first. (Padding with zeros to the report size should be harmless since the length is explicit —
  inference, not tested by this code.)
- IN: read up to 1024 bytes, **timeout 2000 ms** (default for every read). First byte = report id.
  `payload_len == 0` ⇒ "data aborted by sender" error. Report `0x03` ⇒ command response (§4.2);
  report `0x04` ⇒ raw data.
- `allow_abort`/`check_errors` is **false** for nitropy: no IN polling between data chunks.

### 4.2 Command and response packets (`lpc55_upload/mboot/commands.py:25-79,188-385,486-523`)
Command (payload of a CMD_OUT report; nitropy sends it **unpadded**):
```
tag (u8) | flags (u8) | reserved=0 (u8) | param_count (u8) | params (param_count × u32 LE)
```
flags: `0x00` none, `0x01` has data phase.
Response (payload of a CMD_IN report):
```
tag (u8) | flags (u8) | reserved (u8) | param_count (u8) | status (u32 LE) | further params (u32 LE)…
```
- `0xA0` GenericResponse: params = `status`, `command tag` (u32).
- `0xA7` GetPropertyResponse: params = `status`, `value0`, `value1`… (param_count includes status).
- Status `0` = success. A read timeout is mapped to status `10004` NoResponse.

Command tags used: `0x07` GET_PROPERTY, `0x08` RECEIVE_SB_FILE, `0x0B` RESET.
Property tags used: `0x0B` MAX_PACKET_SIZE, (`0x12` UNIQUE_DEVICE_IDENT for UUID only)
(`lpc55_upload/mboot/properties.py:148-166`).

### 4.3 Exact sequence (`lpc55.py:86-96,64-71`, `mcuboot.py:104-133,194-286,629-644,658-703,730-766`)
Open the HID interface (no commands are sent on open). Then:

1. **GET_PROPERTY MAX_PACKET_SIZE** (issued inside `receive_sb_file` *before* the SB command):
   OUT `01 00 0C 00 | 07 00 00 02 | 0B 00 00 00 | 00 00 00 00`
   IN  `03 00 0C 00 | A7 00 00 02 | <status u32> | <max_packet_size u32>`
   If status ≠ 0, wrong response tag, or no response ⇒ use default **32**.
2. **RECEIVE_SB_FILE**: OUT `01 00 08 00 | 08 01 00 01 | <sb2 length u32 LE>`
   IN `03 00 0C 00 | A0 00 00 02 | <status u32> | 08 00 00 00`. Proceed only if status = 0,
   else the update fails ("Firmware update failed with status …").
3. **Data phase**: split the SB2 file into chunks of `max_packet_size` bytes (last chunk shorter);
   each chunk → OUT `02 00 <len u16 LE> | chunk`. No per-chunk reply.
   Pause once: when the cumulative bytes sent first exceed `first_boot_tag_block × 16`
   (SB2 header offset 32), sleep **100 ms** (`mcuboot.py:224-226,687-688`).
4. **Final status**: read one CMD_IN: GenericResponse `A0 … | status | 08 00 00 00`.
   status 0 ⇒ success. Timeout (2 s) ⇒ "No Response from Device". Non-zero ⇒ failure.
5. **RESET**: OUT `01 00 04 00 | 0B 00 00 00`; read the reply (2 s timeout); success **or** no
   response are both accepted; then close the interface. (`reopen=False`.) Non-Windows: other
   status ⇒ "Failed to reboot Nitrokey 3 bootloader".
6. Device boots the new firmware and re-enumerates as `20A0:42B2` (§6.4).

### 4.4 Status codes worth showing (`lpc55_upload/mboot/error_codes.py:23-160`)
`0` Success · `1` Fail · `4` InvalidArgument · `5` Timeout · `10000` UnknownCommand ·
`10001` SecurityViolation · `10002` AbortDataPhase · `10004` NoResponse ·
`10100` ROM Loader: SectionOverrun · `10101` Signature error · `10102` SectionLength ·
`10103` UnencryptedOnly · `10104` EOF reached · `10105` Checksum · `10106` CRC32 error ·
`10107` UnknownCommand · `10108` IdNotFound · `10109` DataUnderrun · `10110` JumpReturned ·
`10111` CallFailed · `10112` KeyNotFound · `10113` SecureOnly · `10114` ResetReturned ·
`10115` **RollbackBlocked** (downgrade refused by ROM) · `10116` InvalidSectionMacCount ·
`10117` UnexpectedCommand · `10118` BadSBKEK · `10119` PendingJumpCommand ·
`10200..10214` memory errors (10201 read failed, 10202 write failed, 10207 verify failed,
10208 write protected) · `10300` UnknownProperty · `100..152` flash driver errors
(e.g. `104` ProtectionViolation, `132` OutOfDateCfpaPage, `149` CfpaVersionRollbackDisallowed).

---

## 5. nRF52 bootloader (Nordic Secure Serial DFU over CDC-ACM)

### 5.1 DFU package (inner zip, `nrf52.py:76-92`, `nrf52_upload/dfu/manifest.py:197-230`)
v2.0.0 content (verified): `manifest.json`, `firmware-nk3am-nrf52-v2.0.0.bin`, `firmware-nk3am-nrf52-v2.0.0.dat`.
```json
{ "manifest": { "application": { "bin_file": "firmware-nk3am-nrf52-v2.0.0.bin",
                                 "dat_file": "firmware-nk3am-nrf52-v2.0.0.dat" } } }
```
`.dat` = init packet (protobuf, sent as-is), `.bin` = application image (sent as-is).

### 5.2 Serial settings (`nrf52_upload/dfu/dfu_transport_serial.py:162-237`)
- pyserial: **115200 baud, RTS/CTS flow control on, read timeout 1.0 s**, 8N1 defaults.
  pyserial asserts DTR on open (`serial/serialposix.py:335-336`); Linux cdc-acm raises DTR+RTS on open
  [OS behaviour].
- Raw-USB equivalent [CDC standard, not from this code]: on the CDC control interface send
  `SET_LINE_CODING` (`bmRequestType 0x21, bRequest 0x20`, 7 bytes: `00 C2 01 00 | 00 | 00 | 08` =
  115200, 1 stop, no parity, 8 bits) and `SET_CONTROL_LINE_STATE` (`0x21, 0x22, wValue 0x0003` = DTR|RTS);
  then bulk OUT/IN on the data interface. Baud/flow control have no physical meaning over USB.
- Overall response timeout `DEFAULT_TIMEOUT = 30 s` (used for "wait for port" and the ping loop).

### 5.3 SLIP (`dfu_transport_serial.py:71-159`)
Encode: `C0` → `DB DC`, `DB` → `DB DD`, other bytes verbatim, then append terminator `C0`
(no leading `C0`). Decode: read byte by byte until `C0`; `DB DC`→`C0`, `DB DD`→`DB`; an invalid
escape discards bytes up to the next `C0`. A 1 s read timeout with no byte ⇒ "no message".

### 5.4 Opcodes and responses (`dfu_transport_serial.py:170-181,360-542`, `dfu_transport.py:73-104`)
Requests (before SLIP): `01` CreateObject, `02` SetPRN, `03` CalcChecksum, `04` Execute,
`05` ReadError, `06` ReadObject(Select), `07` GetSerialMTU, `08` WriteObject, `09` Ping.
Response frame: `60 | request opcode | result | payload…`.
Result codes: `00` Invalid, `01` Success, `02` NotSupported, `03` InvalidParameter,
`04` InsufficientResources, `05` InvalidObject, `06` InvalidSignature, `07` UnsupportedType,
`08` OperationNotPermitted, `0A` OperationFailed, `0B` ExtendedError (+1 byte ext code).
Extended codes (index in the code's list): `00` none, `01` invalid code, `02` wrong command format,
`03` unknown command, `04` init command invalid, `05` **firmware version too low** (downgrade refused),
`06` hardware version mismatch, `07` SoftDevice version mismatch, `08` signature missing,
`09` wrong hash type, `0A` hash failed, `0B` wrong signature type, `0C` verification failed (hash mismatch),
`0D` insufficient space, `0E` firmware already present.
Response with wrong first byte or opcode ⇒ error; no reply (timeout) ⇒ `None` (caller asserts/raises).

| Request | Bytes (pre-SLIP) | Success payload |
|---|---|---|
| Ping | `09 id` (id = 1,2,… mod 256) | `id` |
| SetPRN | `02 prn(u16 LE)` — nitropy: `02 00 00` (PRN = 0, no receipts) | — |
| GetSerialMTU | `07` | `mtu u16 LE` |
| Select | `06 type` (`01` command, `02` data) | `max_size u32 LE, offset u32 LE, crc u32 LE` |
| Create | `01 type size(u32 LE)` | — |
| Write | `08 data…` | none (PRN = 0) |
| CalcChecksum | `03` | `offset u32 LE, crc u32 LE` |
| Execute | `04` | — |

### 5.5 Exact sequence (`nrf52.py:144-163`, `dfu_transport_serial.py:207-327,471-509`)
1. Parse/validate the package (§3.5). **Sleep 3 s.**
2. Wait (0.5 s polls, ≤ 30 s) until the port is enumerated; open it (§5.2).
3. **Ping loop** for up to 30 s: send `09 id`, read one frame. Success if
   `60 09 01 id`; also success if `60 09 <non-01>` ("bootloader is up"). Otherwise retry.
   Fails ⇒ "No ping response after opening COM port".
4. **SetPRN** `02 00 00` → expect `60 02 01`.
5. **GetSerialMTU** `07` → `60 07 01 <mtu u16 LE>`.
   Write chunk size `n = (mtu - 1) // 2 - 1` data bytes (so that the SLIP-escaped `08`+chunk fits).
6. **Init packet** (`.dat`):
   - Select `06 01` → `max_size, offset, crc`. Require `len(dat) ≤ max_size`.
   - Resume attempt: if `0 < offset ≤ len(dat)` and `crc == CRC32(dat[:offset])`: stream
     `dat[offset:]` (step "stream" below, starting crc/offset from there) then Execute; done.
   - Otherwise: Create `01 01 <len(dat) u32 LE>`; stream all of `dat` from crc 0, offset 0;
     Execute `04`. A CRC/offset mismatch ⇒ "Failed to send init packet".
7. **Firmware** (`.bin`):
   - Select `06 02` → `max_size` (object size), `offset`, `crc`.
   - Resume (`offset > 0`): if `CRC32(bin[:offset]) ≠ crc`, roll `offset` back to the previous
     object boundary (`offset -= offset % max_size`, or `-= max_size` if already aligned) and
     recompute crc; if it matches and offset is mid-object, stream the rest of that object; then
     Execute. (`dfu_transport_serial.py:283-314`)
   - Loop `i` from `offset` to `len(bin)` step `max_size`: obj = `bin[i : i+max_size]`;
     Create `01 02 <len(obj) u32 LE>`; stream obj with running crc and offset `i`; Execute `04`.
     Progress += len(obj).
   - Note: the running crc starts from the `crc` returned by Select (0 on a fresh device).
8. **stream(data, crc, offset)**: for each `n`-byte slice, send `08 | slice` (SLIP), update
   `crc = CRC32(slice, crc)` (zlib/IEEE CRC-32, `binascii.crc32` chaining, `& 0xFFFFFFFF`),
   `offset += len(slice)`; no reads. Then CalcChecksum `03` → must return exactly
   (expected offset, expected crc), else ValidationException.
9. Close the port. Nothing else is sent: `reboot()` returns False and is not called. The Nordic
   bootloader activates the image and resets by itself after the last Execute [Nordic DFU behaviour,
   not in this code]. Device returns as `20A0:42B2`.

---

## 6. Version checks, migrations, waiting, post-update

### 6.1 Downgrade / same version (`updates.py:441-453`, `_utils.py:27-187`)
Version = (major, minor, patch, pre, build, complete). `complete` is true only when parsed from a
string (device string reply, release tag, manifest); false when decoded from the 4-byte int or from
the image header/init packet.
- Equality: (major,minor,patch) equal **and**, if both complete, `pre` equal. `build` ignored.
- Ordering: if cores equal and both complete: release > pre-release; pre-releases compared by
  dot-separated identifiers, numeric ones as integers. Otherwise compare cores.
- `current.core() > new.core()` ⇒ abort "The firmware image is older than the firmware on the device."
  (no override in nitropy).
- `current == new` ⇒ ask "same version, continue anyway?".
- Device-side guards also exist: LPC55 status `10115` RollbackBlocked; nRF52 ext error `05`.

### 6.2 Migrations and warnings (`updates.py:41-128,141-163,492-515`)
- Warnings (abort unless the user opts in): `update-from-bootloader`, `missing-status`
  (no STATUS and new > 1.3.1), `sdk-version`, `ifs-migration-v2`.
- NRF IFS migration: variant NRF52 and (`current` unknown or (`current ≤ 1.2.2` and `new ≥ 1.3.0`)).
  Note Python precedence: `current is None or (current <= 1.2.2 and new >= 1.3.0)`. Shows:
  "…internal filesystem will be migrated… not more than 45 Resident Keys… up to 3 minutes for the
  first boot… Never unplug the device while the LED is active!" and needs confirmation;
  post-update wait becomes 500 tries.
- IFS migration v2: `current < 1.8.2 ≤ new` and STATUS `ifs_blocks < 5` ⇒ warning `ifs-migration-v2`
  ("Not enough space on the internal filesystem… see release notes v1.8.2").

### 6.3 Waiting for the bootloader (`updates.py:466-486`, `pynitrokey/cli/trussed/__init__.py:96-138`, `pynitrokey/helpers.py:228-246`)
After UPDATE: sleep 1 s; then search up to **30 times, 0.5 s apart** (first try immediate) for exactly one
bootloader (either PID); more than one ⇒ error. The whole open/flash is retried up to 3 times
(0.5 s apart) only on `McuBootConnectionError`. Failure ⇒ "Failed to connect to Nitrokey 3 bootloader"
(+ on Linux "Are the Nitrokey udev rules installed and active?").

### 6.4 After flashing (`updates.py:334-345,156-163`)
Search for the firmware device (`20A0:42B2`) up to **60 tries × 0.5 s** (≈ 30 s), or **500** tries if the
NRF IFS migration applies; progress = `i / retries`. Then CTAPHID `INIT`, `STATUS` (on open),
`VERSION`; it must equal the container version (§6.1 semantics; an int reply compares core only),
else "The firmware update to X was successful, but the firmware is still reporting version Y."
Then `STATUS` again and display it (`init_status` non-zero = error flags; `0x80` ⇒ critical EFS message).

---

## Uncertainties / not in the code

- Firmware-side touch timeout for `UPDATE 0x51`: not in nitropy; only the resulting error `0x03` is known.
- LPC55 `MAX_PACKET_SIZE` value and HID report length: read at runtime; not hard-coded (fallback 32).
  Whether the ROM accepts zero-padded OUT reports: not exercised by this code (Linux sends unpadded).
- SB2 product version: nitropy uses the raw BCD value; correct only for components 0–9.
- nRF52 auto-reset after the last Execute, CDC line-coding/DTR needs: Nordic/OS behaviour, not in this code.
- `FirmwareChecksum` for `.ihex` rejects record type `04` (extended linear address); not checked
  against the actual nRF52 `.ihex` asset.

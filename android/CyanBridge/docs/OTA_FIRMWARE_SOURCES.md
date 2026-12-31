# OTA Firmware Sources

The Glasses dashboard's OTA section presents one combined update action. The normal
flow never exposes a chip selector, so users cannot choose BLE-first or flash only
one component:

- **Personal firmware files** opens Android's document picker twice. It requires a
  Wi-Fi/V821 `.swu` followed by a Bluetooth/JieLi `.bin`; both are copied into
  app-private storage before any OTA command is sent.
- **Stealth server copy** makes two requests with `channel=stealth`, one for each
  chip's exact current base.
- **Debug server copy** makes two requests with `channel=debug`. The relay rejects
  either request unless the authenticated relay account has the explicit
  `debugFirmwareAccess` entitlement.

The picker requires acknowledgement that the images match the connected glasses
model and both chips. It does not treat a filename extension as proof of image
compatibility.

For either server source, CyanBridge reads all four identifiers in one
`syncDeviceInfo` response, then makes one target-specific request for each chip. The
relay returns an artifact only when its catalog declares that exact base firmware
version, SHA-256 digest, and byte size. The app checks all three for both artifacts
before it starts OTA. A hardware-family match by itself is rejected. If either
request or download fails, neither component is flashed.

## Targets And Order

- V821 Wi-Fi/Linux firmware uses `.swu` via BLE OTA mode, Wi-Fi Direct, and the
  phone's HTTP server.
- JieLi BLE firmware uses `.bin` through the vendor `DfuHandle` state machine.

The official HeyCyan app's OTA screen starts Wi-Fi OTA first. On a successful
Wi-Fi completion notification (`loadData[6] == 0x07` and `loadData[7] == 1`), its
*app* explicitly requests and starts the BLE `.bin` update. The glasses do not
autonomously begin BLE DFU because a `.swu` succeeded. The official activity has no
manual picker or chip-target selector in that normal path.

CyanBridge stages and validates the pair before starting. A successful `.swu` is
followed by P2P teardown and route cleanup, a fresh BLE/device-info readiness check,
and only then the `.bin` DFU. A Wi-Fi failure or an unavailable companion artifact
never starts BLE. After successful BLE finalization, the app invalidates stale BLE
firmware state, disconnects/reconnects, and requires another fresh device-info read
before reporting the pair ready. Personal files remain recovery/lab-only unless
their supplier documents compatibility.

When the relay returns HTTP `409` with
`error: "firmware_patch_unavailable"` for an exact-base lookup, CyanBridge offers a
Material 3 patch request dialog instead of substituting another version. The user may
cancel or enter a contact email. Sending the request uses the authenticated
`/logs/submit` relay endpoint and includes the requested target, both chip version
pairs, the relay response, and OTA/BLE/P2P logcat diagnostics. Other relay failures
do not open this dialog. The dialog explains that compatibility between unknown Wi-Fi
and BLE versions cannot be assumed and that review normally requires up to roughly
48 hours.

## Lifecycle Safeguards

- OTA owns the exclusive glasses session for the entire pair workflow, including
  catalog resolution, Wi-Fi teardown, BLE readiness checks, and final verification.
  This prevents concurrent media sync, preview, ADB debug, and background BLE
  command flows.
- The file types are bound to their transports: `.swu` cannot enter BLE DFU and
  `.bin` cannot enter Wi-Fi OTA.
- Server artifacts must match the reported base version, expected byte size, and
  SHA-256 before the OTA manager receives the staged file.
- The OTA manager holds a bounded partial wake lock for the active session, matching
  the official app's wake protection, and releases it after teardown.
- Hardware model, cryptographic signature, and cross-chip compatibility cannot be
  proved from arbitrary local files. Use only recoverable lab hardware for unvetted
  firmware.

## EyeVue And TuneBuds (dashboard family section)

EyeVue and TuneBuds use their own section (`ota/family/FamilyOtaCoordinator`, shared `FamilyOtaMachine`
and `FamilyFirmwareRules`); the HeyCyan section above is unchanged. Both install only the Bluetooth chip's
firmware; the camera (Wi-Fi) chip keeps its firmware.

- **Install a firmware file.** EyeVue accepts a catalogued `.ufw` whose SHA-256, size and model match,
  or the Pro customization `.zip`. The bundle loader verifies the manifest's SHA-256; the family checks
  require a matching base firmware version and a complete file envelope. The glasses validate the image
  during installation. Other standalone EyeVue images are refused. TuneBuds accepts the customization
  `.zip` only, checks its container checksums, and requires a matching base firmware version. A bare
  TuneBuds `.fot` names no model, so it is refused.
- **Update to the latest official firmware (EyeVue).** The vendor server is public and anonymous:
  `GET https://platform.eyevue-glass.com/api/app/ota/getNewOtaPackage?deviceVersion=<v>&code=<model>`
  (fallback host `api.eyevueai.com`). Only a newer BLE package on an `*.aliyuncs.com` HTTPS URL is offered.
  The download must match the server's Content-Length and Content-MD5/ETag. Installation also requires
  a matching model, size and SHA-256 in `FamilyFirmwareRules.knownEyevueImages`; newly published images
  need a catalog entry before installation is supported.
- **TuneBuds official updates** are not offered. The vendor server (`api.hetangsmart.com`
  `/v2/project/checkVersionV2`) is public, but it is keyed by a 4-hex project number taken from the BLE
  advert, whose byte layout has never been captured from real glasses; a wrong number would fetch another
  model's firmware.
- **Battery:** at least 50% (the EyeVue app's own limit; no TuneBuds limit is known). **Busy:** no update
  while media sync, live preview, another update (the `GlassesSession.OTA` lease) or a voice question,
  Gemini Live or a recording (`AudioSessionCoordinator`) runs. **Cancel:** before the transfer always; during
  it only where the glasses keep their firmware (EyeVue dual-bank via E4, TuneBuds always: it resumes).

## MoYoung And HeyCyan Update Servers Compared

Read from the vendor apps and the MoYoung SDK 0.0.7 (`com.moyoung.*` in `app/libs`). CyanBridge did not call
these servers while this was written, so status codes and limits below are what the apps handle, not what a
server was seen to answer.

| | HeyCyan | MoYoung (W620 and other `MOY-…` glasses, Da Echo app) |
|---|---|---|
| Check | `POST https://www.qlifesnap.com/glasses/app-update/last-ota` | `POST https://altair.moyoung.com/api/v1/firmware/check-upgrade` |
| Requests | One per chip (Bluetooth `hardwareVersion`, then the `WIFI…` one) | One for all chips |
| Sent | Hardware and firmware version of one chip, app and phone data | `mac`, `fw1_ver` (JieLi main chip), `fw2_ver` (AllWinner camera chip); Da Echo also sends `fw3_ver` (audio) |
| Sign-in | `token` header of a signed-in account. Newer app versions send encrypted bodies through `hwapi1.qcwxwire.com` | None in the SDK. Da Echo first does an encrypted handshake and sends an `Authorization` token |
| Answer | Codes `0`, `401`, `46001` (nothing newer), `60001` | `firmware_ver`, `firmware_file`, `firmware_md5`, `firmware_size`, `firmware_num`, `has_upgrade`, `type` |
| Which chip | The one that was asked for | `firmware_num`: `1` main chip, `2` camera chip |
| File check | SHA-256 | MD5 and size |
| Files on | `api2.qcwxkjvip.com/download/ota`, `qcwxwatchface.oss-cn-hangzhou.aliyuncs.com/ota` | The URL in the answer |
| Install, main chip | JieLi DFU through the vendor `DfuHandle` | JieLi RCSP over GATT service `AE00`, the protocol EyeVue uses |
| Install, camera chip | Phone serves the `.swu` over Wi-Fi Direct | Phone serves the file over the glasses' Wi-Fi and sends its URL (commands 4/8 and 4/5) |

The MoYoung check sends the glasses' Bluetooth address to MoYoung. CyanBridge must never do that on its own:
only after the user asks for it, with a note that says so. MoYoung firmware has no published signature, so an
MD5 from the same server proves a complete download, not who made the file.

### What CyanBridge Does For MoYoung (Android And iPhone)

Section "Firmware" on the dashboard, the shared `shared/.../ota/MoyoungFirmwareInstaller.kt` with the rules in
`shared/.../devices/firmware/MoyoungOfficialFirmware.kt`. Written from the SDK; no real glasses and no real server answer
have been tried yet.

- The server is asked only when the user taps the check. The section says what is sent.
- The request is CyanBridge's own: the SDK 0.0.7 in `app/libs` renames the fields of the answer, so its own check cannot
  read them.
- Offered: only a newer version of the same model (`MOY-A253` of `MOY-A253-0.0.8`), over HTTPS, with MD5 and size, for
  chip `1` or `2`. Files picked by the user are refused; they name neither a model nor a checksum.
- Main chip: `EyevueRcspUpdate` over a second Bluetooth connection (`JieliRcspGattLink`, iPhone `IosRcspLink`). Glasses that report no second
  firmware copy are refused, because a broken transfer would leave them without firmware.
- Camera chip: the glasses open their Wi-Fi and fetch the file from the phone's `SingleFileServer`. Until its address is sent,
  stopping leaves them unchanged.
- Success is only reported once the restarted glasses name the new version. At least 50 % battery is needed.
- Both platforms share the check, download, camera update (`MoyoungCameraUpdate.kt`) and confirmation; only the SDK port differs
  (Android `ota/family/MoyoungFirmwareInstaller.kt`, iPhone `IosMoyoungOta.kt` and `MoyoungGlassesBridge.swift`).

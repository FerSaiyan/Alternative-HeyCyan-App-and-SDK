# Microwear W AI 3 Pro / W AI 4 (NJY protocol)

These glasses are sold next to the HeyCyan "W AI 3" but are a different product: their official app is
**MActive Pro** (`com.njj.mactivepro`) and they speak the NJY ("RuiYu") BLE protocol, not the HeyCyan one. The
HeyCyan SDK connects and then fails with `initTheCharacteristic: can't find service`.

Everything below was captured on a W AI 3 Pro (firmware `NJ-W0A-0.2.3`, Allwinner V821 camera coprocessor) by
reading MActive Pro's own log (`adb logcat -s njjLog`, which prints every BLE write and notification in hex) and
checked by replaying frames with nRF Connect.

## What CyanBridge supports

| Feature | State |
|---|---|
| Pairing, reconnect, connection status | Supported |
| Battery, firmware version, media counts | Supported |
| Photo, video and audio capture from the dashboard | Supported |
| Media sync over Wi-Fi Direct (JPG, MP4, WAV) | Supported |
| Clock sync on connect | Supported |
| Glasses button asks a voice question | Supported |
| Photos for AI questions, OTA | Not supported |

Code: `shared/.../devices/njy/` (frame codec, state, manifest; unit-tested) and `app/.../devices/njy/`
(`NjyGattClient`, `NjyManager`, `NjyP2pTransport`, `NjyMediaTransfer`, `NjyMediaSync`).

## BLE

- Advertised name: `W AI 3 Pro_XXXX` (last four hex digits of the MAC).
- Service `000001ff-3c17-d293-8e48-14fe2e4da212`; write `0000ff02-…` (write without response); notify `0000ff03-…`.
- Also present and unused here: `0xAE00` (JieLi RCSP OTA).

### Frame

```
BC <command> <control> <length> <payload…> <checksum>
```

`control`: 1 read, 2 write, 3 reply or notification. `checksum` is the low byte of the payload sum. Replies can
span several notifications (the device-info reply is 205 bytes).

### Commands

| Purpose | Frame |
|---|---|
| Device info request | `BC 01 01 01 00 00` |
| Device info reply | `BC 01 03 C8 <battery> "NJ-W0A-0.2.3" 00… <sum>` |
| Battery (pushed by the glasses) | `BC 07 03 01 <percent> <percent>` |
| Capture | `BC 0B 02 01 <code> <code>`: photo `09`, video start `0A` / stop `0B`, audio start `0D` / stop `0E` |
| Set time | `BC 11 02 09 01 <UTC epoch seconds LE32> <UTC offset seconds LE32> <sum>` |
| Media count request | `BC 0C 02 01 06 06` |
| Media count reply | `BC 0C 03 0D 06 <photos LE32> <videos LE32> <audio LE32> <sum>` |
| Start Wi-Fi Direct | `BC 0C 02 42 02 <name, 32 bytes> <password, 33 bytes> <sum>` |
| Wi-Fi Direct status poll | `BC 0C 02 01 0A 0A` (every 3 s while waiting) |
| Wi-Fi Direct started | `BC 0C 03 02 02 01 03` |
| Media URL (pushed after the phone joins) | `BC 0C 03 2B 04 <IPv4> <port LE16> 00 00 "/files/" 00… <sum>` |
| File downloaded | `BC 0C 02 <n> 09 "<file name>" <sum>` |
| Media end | `BC 0C 02 01 05 05` |
| Camera mode (pushed) | `BC 11 03 06 03 <mode> 00 00 00 00 <sum>`: 0 idle, 2 photo, 3 video, 4 transfer, 6 counting, 8 audio |

The camera chip is off most of the time. A media count request boots it (mode 6) and the reply takes about two
seconds, so never ask for the count in response to a frame of the glasses: that loop keeps the chip awake and it
then ignores the capture commands. The other `BC 11 03 …` notifications (sub-commands `FD` / `FE`, "AW" payloads)
are the chip's own status and are ignored.

### Assistant button

| Purpose | Frame |
|---|---|
| Button pressed (pushed) | `BC 03 03 01 <button> <button>`: `01` is the button that calls the assistant |
| End the assistant on the glasses | `BC 03 02 01 02 02` then `BC 03 02 01 05 05` |

- The glasses push the button frame once per press and again while the wearer keeps pressing; no release frame was
  seen. `NjyManager` counts presses within two seconds as one. The button and the wake word were not told apart in
  the capture. Button `02` is known only from another project's notes on similar glasses.
- A press asks the same voice question as the dashboard's Test voice button, with or without the main screen
  (`NjyGlasses.onSelectedForDashboard`, `GlassesButtonQuestions.onVoiceButton`).
- The official app sends the two end frames when it stops its assistant (its log calls the step `GlassesEndStop`).
  CyanBridge sends them where other families get the HeyCyan "stop AI audio" command
  (`GlassesQuestions.stopGlassesAiAudio`): these glasses never answer that command, and the unanswered command used
  to block the next media sync until Bluetooth reconnected.
- `BC 17 03 02 00 00` arrived twice a few seconds after a voice question from the dashboard; meaning unknown.
- `NjyManager` logs the payload of every frame it cannot decode (`Undecoded payload: …`, tag `NjyManager`).

## Media sync

1. Send Start Wi-Fi Direct with the name `AiGlassLASS` + last four hex digits of the BLE MAC and the password
   `Aa123456`, then poll the status until the glasses confirm.
2. The glasses appear as a Wi-Fi Direct peer under that name and become the **group owner** (`192.168.6.1`). The
   phone joins as a client (push button, group owner intent 0); no prompt is shown.
3. The glasses push the media URL (`http://192.168.6.1:80/files/`).
4. `GET <url>/media.config` is a plain list, one file name per line; `GET <url>/<name>` downloads one. Names are
   timestamps such as `20261213181638014.jpg` (photos, videos) and `20261213200401.wav` (recordings). The one
   request made with a media count of zero answered HTTP 500 (`processing failed!.`).
5. Confirm each stored file with File downloaded. CyanBridge confirms a file after it reached the gallery.
6. Send Media end and remove the Wi-Fi Direct group. The glasses then report a media count of zero.

On a Galaxy S24 Ultra (Android 17) the group interface (`p2p-wlan0-0`, phone `192.168.6.2`) is not listed by
`ConnectivityManager`, so there is no `Network` to bind to; the subnet is reachable through the default routing,
which is what `NjyP2pTransport` falls back to. A whole import of one photo takes about 14 seconds.

## Testing notes

Checked on a W AI 3 Pro with a Galaxy S24 Ultra (Android 17) on 2026-12-13: capture of a photo, a video and a
recording from the dashboard, and their import (954 KB JPG, 6.5 MB MP4 in two seconds, 117 KB WAV).

- An import cut short after the phone joined (app killed, no Media end) left the files on the glasses.
- Not settled: three imports that failed before the file list was read, and then sent Media end, were followed by
  a media count of zero and the earlier test files were not listed again. Whether Media end without any File
  downloaded removes files still needs a controlled test, so treat a failed import as possibly destructive.
- A HeyCyan SDK command sent while these glasses are selected (seen with the phone-assistant voice query) times
  out and keeps `GlassesSessionCoordinator` from giving the media sync its lease until Bluetooth reconnects.

- The glasses accept one BLE central: force-stop MActive Pro before connecting CyanBridge.
- The plain name `W AI 3` (no "Pro") stays a HeyCyan model; `BleDeviceClassifier.isNjyName` only matches the Pro
  and the W AI 4.

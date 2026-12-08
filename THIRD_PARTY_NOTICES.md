# Third-party notices

CyanBridge is a mixed-license repository. The root Apache-2.0 license covers
CyanBridge-authored material unless a file or directory carries a different
license or copyright notice. Third-party material keeps its original terms.

The entries below call out the components that are easy to mistake for
CyanBridge-owned code. This is a licensing map, not a replacement for the
upstream license texts.

| Component | Where it appears | License or terms | Upstream |
| --- | --- | --- | --- |
| Meizu MYVU Client by Panny777 | `android/CyanBridge/app/src/main/myvu-upstream/` | MIT. The submodule keeps the upstream license and copyright notice. | [Panny777/Meizu-Myvu-Client](https://github.com/Panny777/Meizu-Myvu-Client) |
| MoYoung glasses SDK | `android/CyanBridge/app/libs/moyoung_glasses_sdk_0.0.7_20260624.aar` and `android/CyanBridge/third_party/moyoung_glasses_sdk/` | GPL-3.0 upstream. The GPL text is kept beside the component. | [liangqian609/moyoung_glasses_ble_plugin](https://github.com/liangqian609/moyoung_glasses_ble_plugin) |
| HeyCyan Android SDK | `android/glasses_sdk_20250723_v01.aar` and `android/CyanBridge/app/libs/glasses_sdk_20250723_v01.aar` | Vendor material. It is not relicensed under Apache-2.0 by this repository. | Vendor-supplied SDK |
| QCSDK iOS framework | `ios/QCSDK.framework/` | Vendor material with upstream copyright notices. It is not relicensed under Apache-2.0 by this repository. | Vendor-supplied SDK |
| Vendor SDK guides | `android/Android_SDK_Development_Guide_CN.pdf` and `ios/iOS_SDK_Development_Guide.pdf` | Vendor documentation. It is not covered by the CyanBridge Apache-2.0 license. | Vendor-supplied documentation |
| Meta Wearables Device Access Toolkit | Resolved as Android dependencies when Meta support is enabled | Subject to the Meta Wearables Developer Terms and related policies, not the CyanBridge license. | [facebook/meta-wearables-dat-android](https://github.com/facebook/meta-wearables-dat-android) |
| MentraOS miniapp runtime pieces | `android/CyanBridge/app/src/main/assets/mentra/startup.js` (verbatim polyfill, `mobile/modules/jspolyfill/assets/startup.js`) and `ui-shim.js` (ported from `mobile/modules/engine/src/services/mentraUiShim.ts`), MentraOS commit f500314 | Apache-2.0, Copyright Mentra Labs. The license text ships as `assets/mentra/LICENSE-startup.txt`. | [Mentra-Community/MentraOS](https://github.com/Mentra-Community/MentraOS) |
| LibVLC 3.7.7, trimmed (VLC 3.0.x and libvlcjni, with ffmpeg libavcodec 8.1.2, live555 2026.06.24 and libdvbpsi 1.3.3 linked in) | `android/CyanBridge/app/libs/libvlc-cyan-3.7.7.aar`; build recipe, source revisions and patches in `android/CyanBridge/third_party/libvlc-trim/` | LGPL-2.1-or-later (VLC, libvlcjni, ffmpeg, libdvbpsi) and LGPL-3.0-or-later (live555), so the native library is distributed under LGPL-3.0-or-later. It can be rebuilt from the recorded sources with `build.sh`. | [VideoLAN vlc-android](https://code.videolan.org/videolan/vlc-android) |
| LiteRT-LM 0.20.0, CyanBridge-patched (on-device Gemma runtime) | Built into the app from the pinned GitHub release asset `litertlm-0.20.0-cyanbridge-22ef37b966.aar` ([release `litertlm-0.20.0-cyanbridge.1`](https://github.com/FerSaiyan/Alternative-HeyCyan-App-and-SDK/releases/tag/litertlm-0.20.0-cyanbridge.1), sha256 ad3f3993...); patches and build script in `android/CyanBridge/third_party/litert-lm-cyanbridge/` | Apache-2.0, Copyright Google LLC. Modified by CyanBridge (Reset fix, lazy vision executor, GPU weight config, conversation state save/load); modified files carry notices. | [google-ai-edge/LiteRT-LM](https://github.com/google-ai-edge/LiteRT-LM) |
| quickjs-kt (QuickJS for Android) | Android dependency `io.github.dokar3:quickjs-kt-android:1.0.3` | Apache-2.0; QuickJS itself is MIT. | [dokar3/quickjs-kt](https://github.com/dokar3/quickjs-kt) |
| Mentra miniapps installed by users | Downloaded at runtime into app storage | Each miniapp keeps its publisher's license and terms. | Miniapp-specific |
| SpeechBrain ECAPA-TDNN speaker model (`speechbrain/spkrec-ecapa-voxceleb`, LiteRT export) | Downloaded or staged at runtime for "Answer only my voice" (`ai/speaker/SpeakerModels.kt`) | Apache-2.0, Copyright SpeechBrain authors. Converted to LiteRT; weights unchanged. | [speechbrain/spkrec-ecapa-voxceleb](https://huggingface.co/speechbrain/spkrec-ecapa-voxceleb) |
| WeSpeaker ResNet34-LM speaker model (`Wespeaker/wespeaker-voxceleb-resnet34-LM`, LiteRT export) | Same | CC BY 4.0, WeNet community (WeSpeaker). Modified: converted to LiteRT with the filterbank in the graph; ResNet weights int8. | [Wespeaker/wespeaker-voxceleb-resnet34-LM](https://huggingface.co/Wespeaker/wespeaker-voxceleb-resnet34-LM) |
| NVIDIA Parakeet-TDT-0.6B-v3 speech recognition model (`nvidia/parakeet-tdt-0.6b-v3`, LiteRT export) | Vocabulary in `android/CyanBridge/app/src/main/assets/parakeet/`; encoder and decoder downloaded at runtime for local transcription (`ai/transcription/parakeet/`) | CC BY 4.0, NVIDIA. Modified: converted to LiteRT as a 5 s encoder window and a single-step TDT decoder; LayerNorm inputs rescaled for fp16 (exact); NPU builds w8a16 with attention in float, CPU builds int8 weights. | [nvidia/parakeet-tdt-0.6b-v3](https://huggingface.co/nvidia/parakeet-tdt-0.6b-v3) |
| Downloadable AI models | Downloaded or imported through CyanBridge model features | Each model keeps its upstream model license. A model download is not relicensed as Apache-2.0. | Model-specific |

## Referenced projects

CyanBridge also names projects that informed parts of the design without making
their code part of the CyanBridge license:

- [OpenVision](https://github.com/rayl15/OpenVision) is MIT-licensed.
- [private-agent](https://github.com/orailnoor/private-agent) was reviewed as
  architectural inspiration for the Local Agent work. No explicit root license
  was found during the licensing review, so its code should not be copied into
  CyanBridge without separate permission or a clear license.

Other package-manager dependencies keep their upstream licenses. Their presence
in an Android, iOS, or desktop build does not make them Apache-2.0.

## GPL note

The MoYoung AAR is linked directly by the Android app today. A mixed-license
source tree does not cancel GPL obligations that may apply to a distributed
combined work. The Apache-2.0 license covers CyanBridge-owned code; it does not
turn the MoYoung SDK into Apache-2.0 code or settle the licensing of a binary
that combines it with vendor SDKs.

For the repository-wide rules, see [LICENSING.md](LICENSING.md).

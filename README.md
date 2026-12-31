<p align="center">
  <img src="android/CyanBridge/CyanBridge_parrot_logo.png" alt="CyanBridge app icon" width="120">
</p>

# CyanBridge: the AI app for smart glasses, on Android and iPhone

CyanBridge connects your AI smart glasses to the assistant you choose. Ask what you're looking at, translate a conversation, caption speech, take meeting notes and sync your photos and videos, on **Android and iPhone**.

CyanBridge helps **blind and visually impaired** people use camera smart glasses: it describes what is in front of you, reads text aloud and warns about obstacles, with AI that can run privately on your phone, even offline. [Accessible mode](https://cyanbridgelabs.com/accessibility/ai-glasses) works with TalkBack and VoiceOver.

On-phone AI is **free and unlimited**: it runs on your phone, works offline and keeps your questions private. When you want more, CyanBridge Pro adds cloud AI, and new subscribers can **try it free for a month**.

[![Latest release](https://img.shields.io/github/v/release/FerSaiyan/Alternative-HeyCyan-App-and-SDK)](https://github.com/FerSaiyan/Alternative-HeyCyan-App-and-SDK/releases/latest)
[![GitHub stars](https://img.shields.io/github/stars/FerSaiyan/Alternative-HeyCyan-App-and-SDK?style=flat)](https://github.com/FerSaiyan/Alternative-HeyCyan-App-and-SDK/stargazers)

[**Get it on Google Play**](https://play.google.com/store/apps/details?id=com.fersaiyan.cyanbridge) ·
[**Download on the App Store**](https://apps.apple.com/us/app/cyanbridge/id6828121274) ·
[Website](https://cyanbridgelabs.com/) ·
[Compatible glasses](https://cyanbridgelabs.com/smart-glasses/compatibility)

## Why CyanBridge

- **Ask your glasses anything.** Say the wake word or press the button and ask about what's in front of you. The answer plays in your glasses.
- **Private AI on your phone.** Gemma and Qwen models run on the phone itself, with no account and no internet needed.
- **Free Gemini Live.** Talk in real time with Google's Gemini, 25 minutes a day for free, with your glasses' camera when the glasses support it.
- **One app for many glasses.** HeyCyan, Ray-Ban Meta, EyeVue, TuneBuds, Mentra, Even Realities and more.
- **Your photos and videos, on your phone.** Fast media sync from the glasses straight to your gallery.
- **Made for everyday use, and for blind and low-vision users.** Accessible mode, spoken answers and Walking Aid.
- **In your language.** English, Portuguese, Spanish, French, German, Italian, Russian, Korean and Chinese.

## Works with your smart glasses

| Glasses | What works |
| --- | --- |
| **HeyCyan glasses** (and HeyCyan-compatible models) | Wake word and button questions, photo questions, photo, video and audio sync, glasses settings |
| **Ray-Ban Meta** | Camera photos and live video for AI questions, Visual Diary and Walking Aid |
| **EyeVue** | Photo and video capture, AI photo questions, audio recording, live preview, media sync |
| **TuneBuds** | Live video preview, AI questions, media sync |
| **Mentra Live** *(experimental, via MentraOS)* | Photo and video capture, AI photo questions, live preview and streaming, gallery sync, firmware updates |
| **Even Realities G1 / G2** *(experimental, via MentraOS)* | Answers, text and notifications on the display, microphone, touch and head-up input |
| **NIMO** and **Xingyi AR99** *(experimental, via MentraOS)* | Answers, text and notifications on the display, microphone |
| **MemoMind** *(experimental)* | Early support |
| **Ray-Ban Display** *(experimental, untested)* | Answers, captions, translations and reminders on the display |
| **Meizu MYVU / Star Air**, **MoYoung / W620** | Early support; models with a display also show answers, captions and translations *(untested)* |

See the full, up-to-date list on the [compatibility page](https://cyanbridgelabs.com/smart-glasses/compatibility).

### Connecting Ray-Ban Meta

Open **Ray-Ban Meta** in CyanBridge and choose one of two ways:

- **Developer Mode:** in the Meta AI app, go to Settings → App info and tap the app version 5 times, then tap **Register** in CyanBridge.
- **Request access:** send the email linked to your Meta account at [cyanbridgelabs.com/beta](https://cyanbridgelabs.com/beta). After you accept Meta's invite, turn Developer Mode off in Meta AI and tap **Register**.

## Built-in tools

- **Hands-Free Translator** and **Live Captions**
- **Meeting Notes** with summaries
- **Walking Aid** for people with low vision
- **Visual Diary**, **Auto Diary** and **Auto Audio**
- **Errand Brain** and **Local Agent** for phone tasks

What each tool can do depends on your glasses' camera, microphone and display.

## iPhone

CyanBridge for iPhone is fully working, with on-phone AI, Gemini Live and your glasses. The built-in tools are being brought over from Android one by one.

[**Download CyanBridge on the App Store**](https://apps.apple.com/us/app/cyanbridge/id6828121274).

## Install on Android

- [**Google Play**](https://play.google.com/store/apps/details?id=com.fersaiyan.cyanbridge): the easiest way, with automatic updates.
- [**APK download**](https://github.com/FerSaiyan/Alternative-HeyCyan-App-and-SDK/releases/latest): signed APKs with SHA-256 checksums for each release.

## CyanBridge Pro

On-phone AI stays free. Pro adds cloud AI for your questions, custom glasses sounds and wake words, accessibility options and priority support. New subscribers get the first month free, and you can cancel anytime. See [plans and prices](https://cyanbridgelabs.com/pricing).

## For developers

CyanBridge is open source. The Android app lives in [`android/CyanBridge/`](android/CyanBridge/) and the iPhone app in [`ios/`](ios/), sharing code through Kotlin Multiplatform.

```bash
git clone https://github.com/FerSaiyan/Alternative-HeyCyan-App-and-SDK.git
cd Alternative-HeyCyan-App-and-SDK/android/CyanBridge
./gradlew assembleDebug   # Java 17+; Meta support needs GitHub Packages credentials
```

More detail: [local models](android/CyanBridge/docs/local-models.md) (LiteRT-LM, llama.cpp, your own server), [Ray-Ban Meta integration](android/CyanBridge/meta_rayban_mvp.md), [HeyCyan protocol and media sync](android/AGENTS.md), [shared HeyCyan modules](heycyan-core/).

## Help us support more glasses

Have a pair of AI glasses that doesn't work well yet? Open an [issue](https://github.com/FerSaiyan/Alternative-HeyCyan-App-and-SDK/issues) with the model, firmware version, phone and what happened. Device reports are the fastest way to new support. Code contributions are welcome too.

If CyanBridge helps you, a ⭐ helps other people find it.

## Thanks

CyanBridge learned from these open-source projects: [Meizu MYVU Client](https://github.com/Panny777/Meizu-Myvu-Client) by Panny777, [OpenVision](https://github.com/rayl15/OpenVision) by rayl15 and [private-agent](https://github.com/orailnoor/private-agent) by orailnoor.

## License

Original CyanBridge code is licensed under the [Apache License 2.0](LICENSE). Third-party SDKs, binaries and models keep their own licenses (for example, the GPL-3.0 MoYoung SDK). See [LICENSING.md](LICENSING.md) and [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).

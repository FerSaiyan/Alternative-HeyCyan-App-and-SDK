# Glasses displays

Every feature that shows something on glasses goes through one shared session, `GlassesBridge.display` (`shared/.../display/`), on Android and iPhone. A feature says what it wants to show; the connected glasses decide how.

**Status:** covered by unit tests against fake glasses. Nothing here has run on real glasses yet, and the Swift part has not been built in Xcode. Steps: "Glasses display session" in `HARDWARE_TEST_CHECKLIST.md`.

## Using it

```kotlin
// A single message: an answer, a reminder.
GlassesBridge.display.show("reminder", DisplayContent.Card(title, text), DisplayPriority.ALERT, GlassesDisplay.ALERT_MS)

// Something that stays and changes: captions, directions, a miniapp.
val session = GlassesBridge.display.open("directions") { input -> false }
session.update(DisplayContent.Navigation(Turn.LEFT, "Main Street", "120 m"))
session.close()
```

- **Who is on the glasses:** the highest `DisplayPriority`, and of the same the newest. When it is over, what it covered comes back.
- **Long texts** turn their own pages at a reading pace. The wearer's page speed counts.
- **Updates** are thinned to what the glasses take (`DisplayProfile.minUpdateMs`).
- **Input:** a tap turns the page or picks the marked choice, swipes turn pages, a double tap closes (and brings a hidden session back), a long press asks the assistant. A session's `onInput` sees the input first.
- **Disconnects:** messages fail, sessions wait and are drawn again after the reconnect.
- `GlassesCaptions` (captions and translator plugins) and `LiveSubtitles` (Gemini Live) sit on top of it.

## Content per family

| Content | MemoMind | Mentra models | MYVU (Android) | MoYoung | Ray-Ban Display |
|---|---|---|---|---|---|
| Answer | teleprompter pages | text pages | assistant page | assistant page, with the question | card with Next / Back / Close |
| Captions | teleprompter | text | teleprompter, updated in place | assistant page, updated in place | plain text |
| Translation | translation screen | text | teleprompter | translation screen | text, original below |
| Notification, reminder card | notification card | text, 10 s | notification / teleprompter | notification screen / assistant page | card with Close |
| Navigation | text | text | text | navigation screen | text |
| Choice | marked list | marked list | marked list | marked list | one button per option |
| Script | text | text | teleprompter | text | text with Next / Back |

`Navigation`, `Choice` and `Script` have no feature yet. `Script` is the base for a teleprompter: whoever shows it moves its offset.

New glasses need a `DisplayRenderer` (profile, `handling`, `show`, `clear`) behind a `GlassesDeviceAdapter`; `DisplayOnlyAdapter` is enough when another manager owns the connection.

## Settings

The glasses screen shows a "Glasses display" card (`GlassesDisplayCard`) while glasses with a display are connected: what is on them now, page buttons, and settings for answers, Gemini Live subtitles, phone notifications (Android) and page speed. They are stored in `AppPrefs.GlassesDisplay`.

## MoYoung

Some MoYoung glasses have a display; their camera-only siblings have the same name and protocol. After connecting, CyanBridge asks (group 1, command 11) and only shows something when the glasses say they have one. The commands are group 6 of the FEA8 service (`MoyoungDisplay.kt`), recovered from MoYoung's own app for display glasses.

- MoYoung's SDK has no display functions. Android sends the packets through the SDK's own queue (`MoyoungSdkTap`). iPhone opens a second Core Bluetooth connection to the same glasses for them (`IosMoyoungDisplay`) and closes it when they have no display.
- There is no known command that closes the assistant page; clearing ends the dialogue with an empty text.

## Ray-Ban Display

"Turn display on" in the Ray-Ban Meta panel opens the display in the device session. Shared code builds each screen (`MetaDisplayView`); Kotlin (`MetaDisplayContent.kt`) and Swift (`MetaGlassesBridge.swift`) only draw it. iPhone uses the `MWDATDisplay` product of the toolkit version already in the project (1.0.0).

What to know before building more for it:

- **Two ways to build.** The Device Access Toolkit draws from the phone app, which fits CyanBridge. Web Apps are HTML pages that run on the glasses (600 x 600, arrow keys and Enter), for separate experiences.
- **Back cannot be caught:** the wristband's back gesture ends the session. Screens therefore bring their own Back and Close buttons.
- **No keep-awake.** Idle sessions reportedly end after 40-90 s. It is unknown whether a new screen wakes a sleeping display.
- **One screen a second** is what captions should stay at. Photos hold back display updates.
- **Design:** three text styles, two text colours, cards with one main action. Black is transparent; no bright full-screen fills.
- **Release:** toolkit 1.0.0 asks for Meta AI v290 and glasses v128. Developer Mode needs a verified developer account since 2026-12-09, and production review opened 2026-12-10. Whether display features may be published yet is unclear.

Sources: [Wearables Developer Center](https://wearables.developer.meta.com/docs/develop/), [iOS toolkit](https://github.com/facebook/meta-wearables-dat-ios), [Android toolkit](https://github.com/facebook/meta-wearables-dat-android).

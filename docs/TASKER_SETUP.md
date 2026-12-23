# Tasker + AutoInput setup for CyanBridge

CyanBridge uses Tasker as the Android/external-app executor and AutoInput for UI observation and interaction. CyanBridge remains responsible for model decisions, safety policy, memory/facts/RAG and glasses logic.

## Install

1. Install **Tasker** from the Play Store account that owns the app.
2. Install **AutoInput**.
3. If AutoInput actions silently do nothing even though AutoInput is installed, install/open the official **AutoApps** app and restore the existing AutoInput entitlement through the normal Play/AutoApps flow.
4. Open Tasker at least once and allow external access when requested by the CyanBridge profiles.

## Accessibility permissions

Two separate services are required for the UI-automation integrations:

- Tasker Accessibility Access
- AutoInput Accessibility Access

Tasker's own Accessibility Access must be granted through Tasker's disclosure/permission flow. HIL testing showed that writing Android's secure accessibility setting directly is reverted and does not set Tasker's internal consent state.

AutoInput Accessibility is required for screen observation, clicks and typing.

## Import CyanBridge Tasker projects

Open **CyanBridge → Plugins** for the current downloads, or open **Settings → AI → Tasker integrations** for diagnostics and the Gemini/ChatGPT repair flow.

Current projects include:

- Gemini / ChatGPT assistant automation
- Local Agent
- AutoDiary
- Visual Diary

After importing a project, accept Tasker's import prompt and ensure its profiles are enabled.

## Local Agent screenshots (optional, off by default)

The Local Agent normally plans from the screen text and structure that AutoInput reports. You can also let it see a screenshot of each step:

1. In Tasker, open **Vars** and add the global variable `%CB_LocalAgentScreenshot` with the value `1`. Set it to `0`, or delete it, to turn screenshots off again.
2. Run a Local Agent task. On the first capture, Android may ask you to allow Tasker to capture the screen. Some Android versions ask every time. Allow it, or the step stays text-only.
3. Open **Local Agent settings** and check **Screenshot status**. It reads "Screenshot attached to the planner for this step." when a screenshot was used, and "Text-only planning" when none was.

**Privacy:** turning this on means each planning screenshot goes to the planner you selected. With the Pro relay or another cloud planner, the screenshot is sent to that provider. With an on-device model, it stays on the phone. Apps listed in `%CB_LocalAgentBlocked` are never captured. Tasker deletes its temporary files in `/sdcard/Tasker/cyanbridge/` right after each capture, and CyanBridge deletes its copy after the planning step. Screenshots are not saved in Local Agent history or memory.

## Gemini / ChatGPT version verification

The assistant projects expose a version handshake:

- Gemini requires `gemini-v4` (profile **CyanBridge Gemini v4**)
- ChatGPT uses `chatgpt-v2` (profile **CyanBridge ChatGPT v2**); `chatgpt-v1` still works

Open **Tasker integrations**, select the desired assistant as Android's default assistant, then verify the profile. CyanBridge stores the verified version separately for Gemini and ChatGPT so both profiles can coexist.

Each version has its own profile name and its own event, and CyanBridge only opens Tasker's importer when the current profile does not answer.

## Questions to the phone's assistant

Photo questions need all of these:

1. The assistant is Android's default digital assistant.
2. For Gemini, the **Gemini app** is installed. The Google app alone opens shared photos in Google Lens.
3. Tasker, AutoInput with its accessibility access, and the current profile.
4. The phone is unlocked. For questions while CyanBridge is not on the screen, CyanBridge also needs Android's **Display over other apps** permission.
5. Once, with the phone in your hand: ask a photo question and answer Gemini's own question about sharing the photo. CyanBridge and its Tasker profile never answer that question for you.

Voice questions start the assistant with Android's voice command. The Google app refuses that command from other apps, Tasker included, on many phones. CyanBridge checks whether the assistant opened, says so through the glasses when it did not, and shows the last result in **Tasker integrations**.

### Coming from an older profile

If CyanBridge says the profile is unverified or outdated (an old `Tasker_AI.xml`, **CyanBridge Gemini v3** or **CyanBridge ChatGPT v1**):

1. Open **Tasker integrations** and import the profile of the selected assistant.
2. In Tasker, answer Yes to the import, choose **Base**, and answer Yes when it asks to enable the profile. If it asks to overwrite an earlier copy, answer Yes. Tasker may show "Couldn't try to import" at the very end although the import worked.
3. Return to CyanBridge and verify the profile.

The old profile can stay. It listens to an event CyanBridge no longer sends once the new profile has answered, so it does nothing. To delete it, hold it in Tasker's **Profiles** tab and delete it, then hold **CyanBridge Gemini Handler** (or **CyanBridge ChatGPT Handler**) in the **Tasks** tab and delete that too.

If the new profile still does not answer, delete it in the **Profiles** tab, restart the phone and import once more. (Force stopping Tasker instead would also switch off its accessibility access.)

Do not troubleshoot this as a Tasker package-name issue. CyanBridge intentionally targets the standard Tasker package `net.dinglisch.android.taskerm`.

## Diagnostics meanings

- **Tasker missing** — install Tasker from the licensed Play account.
- **Tasker Accessibility missing** — grant it through Tasker's own permission flow.
- **AutoInput missing** — install AutoInput; restore entitlement through AutoApps if necessary.
- **AutoInput Accessibility missing** — enable AutoInput in Android Accessibility settings.
- **Profile needs setup** — import/update the current project and verify again.
- **Profile outdated** — the reported version differs from CyanBridge's required version.
- **Wrong profile** — another assistant answered/was last verified; verify the intended assistant profile.
- **Local Agent / AutoDiary / Visual Diary says profile not versioned** — their projects do not yet expose a version handshake. The environment status is real, but CyanBridge intentionally does not claim a project version it cannot verify. Re-import the current project from Plugins if execution/scheduling fails.

## When asking for support

Open **Settings → AI → Tasker integrations** first and include the failed check, Tasker/AutoInput versions, selected assistant and reported profile version. This is more useful than a generic "Tasker is configured" report.

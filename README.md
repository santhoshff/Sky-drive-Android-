# Skydive for Android

Control your Android phone by voice. A port of
[skydive-ios](https://github.com/JuanQuenga/skydive-ios) (build 76). Unofficial, and not affiliated with OpenAI.

Uses the official OpenAI Realtime API with your own API key. The original Skydive endpoint refused this
client with HTTP 403, so it was removed.

**Status:** core tests pass and the APK builds. The voice flow has not yet been confirmed on a phone.

## Build

Push this folder to a GitHub repository. The **Build APK** workflow runs the tests and uploads
`skydive-debug-apk`. Or open the folder in Android Studio, or run `./gradlew :core:test :app:assembleDebug`
with JDK 17 and Android SDK 35.

## Set up (Android 11 or later)

1. Install the APK.
2. Open Skydive, tap **Add API key** and paste a key from platform.openai.com (billed per use).
3. Tap **Set up phone control** and turn Skydive on under Accessibility. For a sideloaded APK on
   Android 13+, first use App info → ⋮ → **Allow restricted settings** if the switch is blocked.
4. Tap **Start session**, allow the microphone and notifications, and speak.

## How it works

Speech streams over WebRTC to `gpt-realtime-2.1`. After you speak, the app attaches a screenshot and the
model replies with a tool call (tap, swipe, scroll, type, Home, Back, open app). The app performs it,
sends a fresh screenshot and repeats. Replies are text, shown as notifications.

## Safety

- Screen and microphone, including visible notifications, go to OpenAI during a session.
- Turning the screen off pauses the session.
- It will not type into password fields or operate Android permission and installer dialogs.
- "Never send, purchase or delete" is an instruction to the model, not something the app can enforce. Watch it.
- Google Play restricts Accessibility automation, so treat this as a sideloaded personal app.

## Test checklist

Add the API key · start a session · "open Calculator and tap seven" · scroll a long list ·
drag an icon · dictate into a search box · pause, resume, stop · lock the screen mid-session.

Apache-2.0. See `LICENSE` and `NOTICE`.

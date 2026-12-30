# Skydive for Android

Control your Android phone by voice. A port of
[skydive-ios](https://github.com/JuanQuenga/skydive-ios) (build 76). Unofficial, and not affiliated with OpenAI.

**Status:** the `core` module passes its unit tests. The `app` module has not yet been compiled or run on a device.

## Build

Push this folder to a GitHub repository. The **Build APK** workflow runs the tests and uploads
`skydive-debug-apk`. Or open the folder in Android Studio, or run `./gradlew :core:test :app:assembleDebug`
with JDK 17 and Android SDK 35.

## Set up (Android 11 or later)

1. Install the APK.
2. Open Skydive and **Connect ChatGPT** (an account with Skydive access is required).
3. Tap **Set up phone control** and turn Skydive on under Accessibility. For a sideloaded APK on
   Android 13+, first use App info → ⋮ → **Allow restricted settings** if the switch is blocked.
4. Tap **Start session**, allow the microphone and notifications, and speak.

## How it maps to the iOS app

| iOS | Android |
|---|---|
| Developer Mode pairing, local VPN, DeviceHub | One Accessibility service |
| Screenshot stream | `takeScreenshot`, about 3 frames a second, 720 px wide |
| HID touch and keyboard | `dispatchGesture`, `ACTION_SET_TEXT` |
| Direct launch for Spotify, Clock, Maps | Any installed app, by name |
| Spotlight | App drawer swipe |
| Live Activity, Dynamic Island | Ongoing and heads-up notifications |
| Action Button shortcut | Quick Settings tile |
| Keychain | Android Keystore |

Not ported: run-history diagnostics, the alarm shortcut, microphone auto-recovery, the Metal glass
animation and the original artwork.

## Safety

- Screen and microphone, including visible notifications, go to OpenAI during a session.
- Turning the screen off pauses the session.
- It will not type into password fields or operate Android permission and installer dialogs.
- "Never send, purchase or delete" is an instruction to the model, not something the app can enforce. Watch it.
- The sign-in client ID and session endpoint are reused from the iOS project. They are undocumented,
  may stop working, and using them may be against OpenAI's terms.
- Google Play restricts Accessibility automation, so treat this as a sideloaded personal app.

## Test checklist

Sign in (browser, then code) · start a session · "open Calculator and tap seven" · scroll a long list ·
drag an icon · dictate into a search box · pause, resume, stop · lock the screen mid-session.

Apache-2.0. See `LICENSE` and `NOTICE`.

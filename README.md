# Bike Call Assistant

A small Android app for riders. With **Bike mode** on and Bluetooth earphones connected, an
incoming call is announced in your earphones ("Call from Rahul"), and you answer hands-free by
saying **"receive"** (or **"reject"** to decline). Voice recognition runs fully offline.

**Download the latest APK:**
https://github.com/shashankbasava1234-prog/call-pick-up-assistant/releases/latest/download/BikeCallAssistant.apk

## What v1 does
- **Phone calls:** reads the caller's name from your contacts and answers or rejects the call.
- **WhatsApp calls:** reads WhatsApp's incoming-call notification and presses its Answer or Decline button.
- **Offline voice:** understands only *receive / answer / accept / pick up* and *reject / decline / cut*,
  which makes it more reliable with helmet and wind noise. Uses the earphone microphone when possible.
- **End call:** say *"end call"* or *"hang up"* during a call (needs the app's accessibility service,
  because Android only lets accessibility apps use the mic during a call), or tap the red End call button
  in the app or the notification.
- A beep tells you when to speak; commands are picked up while you are still speaking.
- **Auto-off:** bike mode switches itself off a few seconds after your earphones disconnect (can be turned off).
- Options: mute the ringtone while announcing, only announce saved contacts.
- **Test voice command** button to check your earphone mic before riding.

## Install and set up
1. Download the APK on your phone and open it. Allow "Install unknown apps" for your browser if asked.
2. Open **Bike Call Assistant**, switch on **Phone calls** and/or **WhatsApp calls**, and allow the permissions it asks for.
3. For WhatsApp, turn on notification access for the app. On Android 13+ if it says *restricted setting*:
   App info → ⋮ menu → **Allow restricted settings**, then try again.
4. Connect your earphones, tap **Test voice command**, then tap the big **BIKE MODE** button.

## Building
The APK is built by GitHub Actions on every push (`.github/workflows/build-apk.yml`) and published as a release.
Locally: `./scripts/fetch-model.sh && ./gradlew assembleRelease` (needs the Android SDK).

The signing key in `app/app-signing.keystore` is a shared, non-secret key so each new build installs
over the previous one. It is only for personal sideloading, not for the Play Store.

## Known limits
- WhatsApp has no official API, so WhatsApp support may break if WhatsApp changes its call notification.
- Signal is planned for v2.

# Voice Bridge for Home Assistant

An experimental Android voice client for Home Assistant Assist. The goal is a fast, local wake word with audio sent to the user's own Home Assistant instance only after activation.

## Current state

This is an early developer preview. The Android project builds an installable debug APK and currently supports:

- mDNS discovery of Home Assistant instances on the local network.
- Separate primary, internal, and external server URLs, with per-Wi-Fi routing fields in the profile model.
- Android Assistant role registration and a minimal setup screen.
- Tap-to-talk capture at 16 kHz mono PCM, local silence cutoff, and streaming to the Assist WebSocket pipeline.
- Encrypted on-device storage of a Home Assistant access token using Android Keystore.
- The microWakeWord native runtime and the included English “Hey Jarvis” model, ready for always-on integration.

Always-on background listening and wake-word-to-command pre-roll are not enabled yet. OAuth browser sign-in is also not implemented; this preview asks for a Home Assistant long-lived access token. Do not treat this preview as a production-ready or community release.

## Build

Requires JDK 17 or 21, Android SDK 36, Android NDK 29.0.14206865, CMake 4.1.2, and network access for Gradle and native source downloads.

```sh
./gradlew :app:assembleDebug
```

The APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

## Set up

1. Install the debug APK on an Android 8.0+ device with a microphone.
2. Enter the Home Assistant URL, or select an instance found by local mDNS discovery.
3. Create a long-lived access token in your Home Assistant user profile, paste it into the app, and save the connection. The token is stored encrypted on the device.
4. Grant microphone permission. Selecting Voice Bridge as the Android assistant is optional for this preview; the current interaction is started from the app's “Talk to Home Assistant” button.
5. Tap the button, speak a command, and pause. The client sends mono 16 kHz PCM to the configured Assist pipeline and displays the recognized/returned text.

For remote access, configure an HTTPS external URL. Internal/external selection uses the configured Wi-Fi SSID list when the platform allows access to the SSID; otherwise it falls back to the primary URL and checks candidate URLs for reachability.

## Architecture

- `app`: Android app, Home Assistant discovery, credential storage, audio capture, and Assist WebSocket client.
- `microwakeword`: native microWakeWord implementation adapted from the Home Assistant Android Companion App.
- `app/src/main/assets/wakeword`: sample “Hey Jarvis” model and its upstream metadata.

See [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) for source and license notices.

## Roadmap

- OAuth authorization-code sign-in with a project-owned public client-ID metadata URL.
- Continuous low-power microphone capture while Android has selected Voice Bridge as its assistant.
- Local wake-word detection with ring-buffer pre-roll so speech immediately following “Hey Jarvis” is retained.
- Stream TTS audio from Assist and add enrollment/configuration for wake-word alternatives.
- Android device validation, reconnect handling, accessible setup, and a release build/signing workflow.

## Contributing

Issues and pull requests are welcome. Device details, Android version, Home Assistant version, configured pipeline providers, and logs with tokens removed are useful when reporting problems.

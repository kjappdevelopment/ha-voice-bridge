# Voice Bridge for Home Assistant

[![Android debug build](https://github.com/kjappdevelopment/ha-voice-bridge/actions/workflows/android-debug.yml/badge.svg?branch=main)](https://github.com/kjappdevelopment/ha-voice-bridge/actions/workflows/android-debug.yml)

An experimental Android voice client for Home Assistant Assist. The goal is a fast, local wake word with audio sent to the user's own Home Assistant instance only after activation.

## Current state

This is an early developer preview. The Android project builds an installable debug APK and currently supports:

- mDNS discovery of Home Assistant instances on the local network.
- Separate primary, internal, and external server URLs, with per-Wi-Fi routing fields in the profile model.
- Android Assistant role registration and a minimal setup screen.
- Tap-to-talk capture at 16 kHz mono PCM, local silence cutoff, and streaming to the Assist WebSocket pipeline.
- Local “Hey Jarvis” detection while Voice Bridge is the selected Android assistant, with short on-device pre-roll and a 420 ms end-of-speech silence cutoff. Audio remains on the device until a local wake-word match; after that match, the app streams pre-roll and live microphone chunks to Assist.
- Home Assistant OAuth authorization-code login with token refresh and encrypted token storage using Android Keystore.
- The microWakeWord native runtime and the included English “Hey Jarvis” model.

This remains an early developer preview. Continuous listening is available only while Voice Bridge is selected as the Android assistant, microphone permission is granted, and the device permits the selected assistant to capture audio. Android may show its microphone indicator, and continuous capture uses battery. OAuth sign-in requires the project metadata page to be served over HTTPS. Do not treat this preview as a production-ready release.

## Build

Requires JDK 17 or 21, Android SDK 36, Android NDK 29.0.14206865, CMake 4.1.2, and network access for Gradle and native source downloads.

```sh
./gradlew :app:assembleDebug
```

The APK is written to `app/build/outputs/apk/debug/app-debug.apk`.
GitHub Actions also builds the debug APK for pushes and pull requests; each build artifact is available from its workflow run for 7 days.

## Set up

1. Install the debug APK on an Android 8.0+ device with a microphone.
2. Enter the Home Assistant URL, or select an instance found by local mDNS discovery.
3. Save the connection, then choose **Sign in to Home Assistant** and authorize the app in the browser. Access and refresh tokens are stored encrypted on the device.
4. Grant microphone permission and select Voice Bridge as the Android assistant to enable local “Hey Jarvis” detection. Say the wake phrase followed immediately by a command. PCM is streamed to Assist as you speak and the stream closes after 420 ms of silence.
5. If Voice Bridge is not selected as the Android assistant, use the app's “Talk to Home Assistant” button for manual operation.

For remote access, configure an HTTPS external URL. Plain HTTP is accepted only for local hostnames and private IP addresses; public hosts require HTTPS so credentials are not sent in cleartext. To choose URLs by Wi-Fi network, enter the home SSID and grant nearby Wi-Fi access when prompted (Android 13+; older versions use location permission). If permission is declined, the app probes the configured URL candidates for reachability.

## Architecture

- `app`: Android app, Home Assistant discovery, credential storage, audio capture, and Assist WebSocket client.
- `microwakeword`: native microWakeWord implementation adapted from the Home Assistant Android Companion App.
- `app/src/main/assets/wakeword`: sample “Hey Jarvis” model and its upstream metadata.

See [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) for source and license notices.

## OAuth client ID

Home Assistant requires an HTTPS page at the app's OAuth client ID URL that declares `voicebridge://auth-callback`. This repository includes that page at `docs/oauth/index.html`. The default client ID URL is `https://kjappdevelopment.github.io/ha-voice-bridge/oauth/`; GitHub Pages must serve the `docs/` directory for OAuth sign-in to work. Forks should publish their own page and build with `-PhaClientIdUrl=https://<owner>.github.io/<repository>/oauth/`.

## Roadmap

- Validate always-on capture and wake-to-STT timing across Android tablet vendors and OS versions.
- Add configuration for wake-word alternatives and user-selected Assist pipeline options.
- Publish signed release builds and add a CI release workflow.
- Android device validation, reconnect handling, accessible setup, and a release build/signing workflow.

## Contributing

Issues and pull requests are welcome. Device details, Android version, Home Assistant version, configured pipeline providers, and logs with tokens removed are useful when reporting problems.

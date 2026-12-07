# Third-party notices

## Home Assistant microWakeWord Android implementation

The `microwakeword` module is adapted from the Home Assistant Android Companion App, Copyright Home Assistant Contributors. Licensed under Apache License 2.0. The module's license text is in `microwakeword/LICENSE-APACHE-2.0.md`.

## “Hey Jarvis” microWakeWord model

`app/src/main/assets/wakeword/hey_jarvis.tflite` was obtained from the ESPHome microWakeWord model collection. The accompanying `hey_jarvis.json` credits Kevin Ahrendt. Model source: [esphome/micro-wake-word-models](https://github.com/esphome/micro-wake-word-models). The model collection is distributed under Apache License 2.0; see the upstream repository for current notices.

## Native build dependencies

The microWakeWord CMake build retrieves TensorFlow Lite Micro, KissFFT, FlatBuffers, gemmlowp, and related dependencies at pinned revisions. Their source licenses and notices are available in each upstream project and are downloaded into the local Gradle/CMake build tree; those build outputs are not vendored in this repository.

## Android and Kotlin libraries

This project uses AndroidX, Jetpack Compose, Kotlin, OkHttp, and kotlinx.coroutines. Refer to each dependency's upstream license and the Gradle dependency metadata for the exact versions in use.

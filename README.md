# TKLiveTrans

TikTok Live Translator: LSPosed module + Android companion app.

## Current implementation

- Android 10+ playback audio capture through `AudioPlaybackCapture`.
- Local streaming speech recognition powered by sherpa-onnx Java API (CPU).
- Initial downloadable streaming model packs:
  - Small Chinese + English bilingual streaming Zipformer (int8 encoder).
  - Korean Zipformer.
- First use downloads the selected model pack from the official sherpa-onnx GitHub release and installs it under the app's private files directory. The model is not bundled in the APK.
- Google Translate's public web endpoint is used for Chinese translation; translation therefore still requires an Internet connection.
- Live captions overwrite the previous utterance. Late translations are discarded if a newer utterance has arrived.
- Floating subtitle view displays only actual subtitle text; model download/recognition/filter status is kept out of the live overlay.

## Important limitations

- This first local-ASR integration supports only the language models listed above. Select the model matching the host's spoken language; there is no automatic multilingual model selection yet.
- The first model download can be large and should be done on Wi-Fi.
- Real-time speed, heat, memory use, and accuracy must be tested on the target phone. Older devices may need a smaller model or fewer CPU threads.
- VAD and true music/vocal source separation are not integrated yet. Streaming ASR can still recognize lyrics or background voices, especially when they overlap with the host.
- Audio capture depends on TikTok's Android playback-capture policy and may be unavailable for protected audio.
- LSPosed/TikTok compatibility still needs device-side testing.

## Build

GitHub Actions workflow: `.github/workflows/build-apk.yml`.

The app uses sherpa-onnx Android Java package from JitPack and Apache Commons Compress to install the downloaded model archive.

## Model storage and overlay permission

- The app lets the user choose between private internal app storage and the app-specific external storage directory (`Android/data/<package>/files/sherpa_models`). The exact resolved absolute path is displayed in the app.
- Changing the storage location does not move existing model files; the selected model pack is downloaded again into the newly selected directory if it is not already present there.
- When the user grants Android's “Display over other apps” permission in Settings and returns to the app, the pending floating-subtitle request is resumed automatically from `onResume()`; the user does not need to close and reopen the app.

<!-- Re-trigger GitHub Actions build after queued runner delay; no application behavior change. -->

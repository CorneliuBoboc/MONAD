# Diarix Desktop

Tauri desktop app for local audio/video transcription. The UI is shared by
macOS and Linux; Whisper runs in-process through `whisper-rs` and `whisper.cpp`.
No Flask server or remote transcription service is used.

## GPU selection

- macOS builds use whisper.cpp's Metal backend.
- Linux builds use whisper.cpp's Vulkan backend and select an integrated or
  discrete Vulkan GPU when one is available.
- CPU inference is selected only when the platform reports no supported GPU.
- If a detected GPU backend cannot initialize during transcription, the app
  reports the failure instead of silently switching to CPU.

The app displays its selected backend. Large models may still exceed a device's
available memory. macOS Metal behavior must be verified on a Mac; this Linux
development build cannot validate it.

## Develop

Install Node.js, Rust, FFmpeg, and the platform's Tauri prerequisites. On Ubuntu,
the native packages include GTK 3, WebKitGTK 4.1, Vulkan development libraries,
`glslc`, Clang/libclang, and `pkg-config`. On macOS, install Xcode Command Line
Tools; Metal support is enabled in the macOS Rust build.

```sh
npm install
npm run tauri dev
```

Build a native package for the current host:

```sh
npm run tauri build
```

The `Diarix macOS Metal` GitHub Actions workflow runs on an Apple Silicon
runner. It builds and verifies a Tiny-model transcription with GPU use enabled
before packaging an unsigned `.dmg` as a workflow artifact. The hosted runner
is an M1, so it checks the Apple Silicon Metal path but not the tester's
specific Mac or M5 performance. Unsigned builds may trigger Gatekeeper warnings.

Model files are downloaded on demand into the operating system's application
data directory and SHA-256 verified before use. Tiny and Base are small
downloadable options; Medium is about 1.43 GiB and Large-v3 about 2.88 GiB.
Downloads can resume after interruption. Audio/video decoding requires FFmpeg
to be installed and available on `PATH`.

## First desktop scope

- Select multiple audio and video files.
- Choose Tiny, Base, Medium, or Large-v3 and download models on demand.
- Transcribe locally with timestamps and edit each transcript section.
- Export included sections as a timestamped UTF-8 text file.

Speaker diarization and selected-section audio export are not implemented in
this first desktop iteration. The Android app remains the reference for those
features. Application signing/notarization and testing on macOS are also still
required before distributing a Mac build.

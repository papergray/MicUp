<div align="center">

# 🎙️ MicUp

**Real-time microphone audio processing for Android**

[![Release](https://img.shields.io/github/v/release/papergray/MicUp?style=flat-square&color=blue)](https://github.com/papergray/MicUp/releases/latest)
[![Android](https://img.shields.io/badge/Android-8.0%2B-green?style=flat-square&logo=android)](https://github.com/papergray/MicUp/releases/latest)
[![License](https://img.shields.io/badge/License-MIT-yellow?style=flat-square)](LICENSE)

[Download APK](https://github.com/papergray/MicUp/releases/latest) · [Report Bug](https://github.com/papergray/MicUp/issues)

</div>

---

## What is MicUp?

MicUp is a real-time microphone processing app for Android. It captures a selected microphone input, runs it through a DSP effects chain, and lets you monitor the processed audio locally.

No PC required. No monthly subscription.

---

## Features

-  **Built-in DSP chain** — Noise Gate, 10-band EQ, Compressor, Reverb, Pitch Shifter
-  **Plugin support** — Load LV2, CLAP, and VST3 native plugins (`.so`, `.clap`, `.lv2`)
-  **Open plugin files** — Tap a plugin file in your file manager to import it directly
-  **Monitor toggle** — Hear your processed audio through headphones
-  **Bluetooth microphone routing** — Select supported Bluetooth HFP/SCO and LE Audio inputs
-  **Shizuku support** — Checks whether the device already exposes writable ALSA loopback nodes
-  **Routing modes** — Local monitoring, software loopback, Shizuku, or root diagnostics
-  **Live VU meters** — Input, output, and gain reduction metering
-  **Preset system** — Save and load your effect configurations
-  **Built-in crash reporter** — Crash logs auto-shared for easy bug reporting

---

## Download

Grab the latest signed APK from the [Releases page](https://github.com/papergray/MicUp/releases/latest).

No Play Store. No sign-in. Just install and go.

> **Enable "Install from unknown sources"** in Android Settings → Apps → Special app access before installing.

---

## How to Use

1. Install the APK
2. Grant microphone permission when prompted
3. Tap the **power button** to start audio processing
4. Adjust effects with the sliders and knobs
5. Choose an input device under **Settings → Input Device** and use wired or Bluetooth headphones for monitoring.

### Known limitations (read this if other apps don't hear your processed voice)

- Android does not let an ordinary app register a virtual microphone or inject PCM into another app's `AudioRecord`. On non-rooted Android, Discord, calls, and other apps cannot receive MicUp's processed audio as their microphone.
- Shizuku runs as the Android shell user. It cannot load protected kernel modules or write ALSA nodes unless the ROM already exposes writable loopback devices. MicUp checks for a writable ALSA pair but does not stream processed samples into it.
- The experimental Root tier can stream processed PCM to an already-loaded `snd-aloop` playback node using `tinyplay` when the rooted shell exposes that tool and the device node. It does not install or load a kernel module automatically.
- Root routing is opt-in. MicUp requests root only after you select the Root tier; it does not change kernel modules, SELinux policy, or audio-policy files.
- Writing PCM to ALSA is only the first half of a virtual microphone. Android's Audio HAL and audio policy must also expose the loopback capture side as a microphone input; those parts vary by device/ROM and MicUp does not modify them. Root-tier availability therefore does not guarantee that Discord or other apps will receive the processed audio.
- Software Loopback and VoIP modes are for local playback/monitoring. VoIP apps may apply acoustic echo cancellation (AEC) and noise suppression (such as Krisp), which suppress acoustic speaker-to-microphone bleed.
- ASHA hearing aids are playback-only on Android. A hearing aid microphone is available only when the device supports bidirectional Bluetooth LE Audio or HFP/SCO.

### Capability matrix

| Mode | Requires root? | Live monitoring / local recording | Virtual mic in Discord / calls |
|------|----------------|-----------------------------------|--------------------------------|
| Standard / Monitor | No | Yes for live monitoring; no built-in file recorder | No |
| Software Loopback | No | Yes for live monitoring; no built-in file recorder | No; Android sandboxing and VoIP AEC prevent this |
| Shizuku | No (ADB) | Yes for live monitoring; no built-in file recorder | No on stock/non-rooted Android; MicUp does not currently inject PCM into ALSA |
| Root + ALSA / HAL integration | Yes | Yes for live monitoring; no built-in file recorder | MicUp can stream to `snd-aloop` when `tinyplay` and a compatible kernel endpoint exist; Discord still needs ROM-specific Audio HAL/audio-policy exposure |

- Processed audio is available through MicUp's monitor. Apps such as imo, Telegram, and Instagram cannot receive it as microphone input unless the device provides compatible system-level audio routing.

### Loading Plugins

- Open your file manager, navigate to your plugin `.so` / `.clap` / `.lv2` file
- Tap it → select **MicUp** → plugin is imported and added automatically
- Or go to **Settings → Manage Plugin Paths → Import plugin files…** (works on Android 11+; files are copied into the app's private storage because Android blocks loading code from shared storage)
- Folders you add by path are scanned too, and plugins found there are copied internally when you add them to the chain

### Shizuku (optional, no root needed)

Shizuku gives MicUp ADB-level access to inspect ALSA routing. It cannot bypass Android's audio sandbox or create a virtual mic on a non-rooted device:

1. Install [Shizuku](https://play.google.com/store/apps/details?id=moe.shizuku.privileged.api) from Play Store
2. Start Shizuku via wireless debugging (Android 11+)
3. Open MicUp → Settings → Shizuku → tap **Grant**

---

## Building from Source

**Requirements:** Android Studio, NDK 26, CMake 3.22, JDK 17

```bash
git clone https://github.com/papergray/MicUp.git
cd MicUp
./gradlew assembleDebug
```

APK will be at `app/build/outputs/apk/debug/app-debug.apk`.

---

## Supported Formats

| Format | Extension | Notes |
|--------|-----------|-------|
| LV2 | `.lv2` `.so` | Requires `liblilv` |
| CLAP | `.clap` `.so` | CLAP 1.2.1 |
| VST3 | `.so` | Experimental |
| APK Plugin | installed app | Via AIDL interface |

---

## Requirements

- Android 8.0+ (API 26)
- ARM64, ARMv7, or x86_64
- Microphone permission
- For Shizuku tier: Android 11+
- For Root tier: Magisk

---

## License

MIT License — see [LICENSE](LICENSE)

---

<div align="center">
Made for Android · Built with Oboe, C++17, Jetpack Compose
</div>

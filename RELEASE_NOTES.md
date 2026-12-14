# Release Notes

## Unreleased

### Added

- Select microphone inputs including built-in, wired, USB, Bluetooth SCO, and Bluetooth LE Audio devices.
- Refresh the input-device list automatically when audio devices connect or disconnect.
- Request Bluetooth connection permission on Android 12 and newer.
- Activate Bluetooth communication routing before opening Oboe input, and restore normal routing when MicUp stops.

### Improved

- Open Bluetooth capture at the device-supported sample rate, retrying shared mode when exclusive low-latency mode is unavailable.
- Log the actual Oboe input device and report selected-device open failures instead of silently switching to the phone microphone.
- Check Shizuku-shell access to writable ALSA loopback playback/capture nodes before enabling that routing mode; show a warning when unavailable.
- Make compressor knobs easier to use with a larger touch target and cumulative drag handling.
- Clarify hearing-aid, VoIP echo-cancellation, Shizuku, and virtual-microphone limitations in Settings and the README.

### Limitations

- MicUp currently supports local capture and monitoring; it does not inject processed PCM into Discord, calls, or other apps as a virtual microphone.
- Shizuku cannot create protected ALSA devices on non-rooted Android. Root alone is also insufficient without compatible system-level ALSA/HAL integration, which MicUp does not currently provide.
- ASHA hearing aids are playback-only. Microphone input requires bidirectional Bluetooth LE Audio or HFP/SCO support.

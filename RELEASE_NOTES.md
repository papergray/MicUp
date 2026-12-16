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
- Add an experimental rooted PCM bridge that streams processed audio to an existing ALSA loopback playback node when `tinyplay` is available.
- Keep rooted audio routing opt-in; do not load kernel modules or patch device audio policy automatically.
- Make compressor knobs easier to use with a larger touch target and cumulative drag handling.
- Clarify hearing-aid, VoIP echo-cancellation, Shizuku, and virtual-microphone limitations in Settings and the README.

### Limitations

- MicUp currently supports local capture and monitoring; it does not inject processed PCM into Discord, calls, or other apps as a virtual microphone.
- Shizuku cannot create protected ALSA devices on non-rooted Android. The Root tier can stream to ALSA loopback, but a compatible Audio HAL/audio-policy route is still required before Discord can use it as a microphone.
- ASHA hearing aids are playback-only. Microphone input requires bidirectional Bluetooth LE Audio or HFP/SCO support.

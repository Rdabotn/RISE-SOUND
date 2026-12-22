# RISE SOUND — Android 0.7.0 (independent AudioPolicy engine)

Native Android app written in Kotlin + Jetpack Compose.

## Implemented in source
- Black/gold RISE interface.
- Media3 music player with seek bar, +/-10 seconds, pause, resume and stop.
- A Media3 PCM tap forwards the same decoded music frames to the Shizuku mixer while the player continues normal local playback. Pause/seek therefore follow the player's decoded stream.
- Soundboard library: import and delete audio clips; imported clips are decoded with MediaCodec and streamed as PCM.
- Shizuku UserService binding; the audio service runs as the shell UID.
- Shell-side checks for `MODIFY_AUDIO_ROUTING` and `RECORD_AUDIO`.
- AudioPolicy injector mix scoped to the selected target app UID, created through reflection because the relevant framework APIs are hidden from the public SDK.
- 48 kHz mono PCM mixer: physical microphone (`VOICE_COMMUNICATION`) + music + soundboard clips.
- Bounded sample-based PCM FIFOs preserve audio across arbitrary Binder and microphone chunk sizes.
- AudioTrack output handles partial writes instead of silently dropping the remainder.
- Acoustic Echo Canceler and Noise Suppressor are enabled when available.
- Independent voice and media volume controls.
- Targets: PUBG Mobile variants, Telegram, Instagram and Discord when installed.
- Stop unregisters AudioPolicy and releases the audio resources.

## Version 0.7 changes
- Added a foreground media-playback service while the microphone route is active, improving client-process importance during app switching. This is not a guarantee against OEM process termination.
- Prevented already-queued Media3 PCM chunks from continuing to forward after routing is disabled.

## Version 0.6 changes
- Replaced fixed 480-sample packet queues with bounded sample FIFOs (3 seconds per media source).
- Preserved sample continuity across arbitrary PCM chunk boundaries and short microphone reads.
- Added a loop for partial AudioTrack writes.
- Updated GitHub Actions to clean-build and publish a versioned APK artifact.

## Important test status
The independent engine and PCM pipeline are now implemented in source, but **this snapshot has not been compiled or tested on a physical phone**. The user's successful MemeMic test on the same Galaxy S25 Ultra / Shizuku setup is a strong compatibility signal, not proof that this new implementation is bug-free. Hidden AudioPolicy API behavior can vary by Android/One UI build.

The floating overlay is not yet implemented. App-by-app compatibility for PUBG, Telegram, Instagram and Discord still requires device testing. The target app must open its microphone after the route is registered; if its mic was already open, close and reopen voice chat.

## Device test procedure
1. Build and install the debug APK from the GitHub Actions artifact.
2. Start Shizuku and grant RISE SOUND its Shizuku permission.
3. Select one target app and tap **بدء مسار المايك**.
4. Wait for the status to confirm AudioPolicy registration.
5. Open the target app's voice chat / microphone after route registration.
6. Play a music track or tap a soundboard clip. Your real mic should pass through while the media is mixed into the same stream.
7. Confirm with a second account/device that the other side hears both your voice and the media.
8. Tap Stop. The app unregisters AudioPolicy and restores the normal microphone path.

If the service reports `MODIFY_AUDIO_ROUTING` or `RECORD_AUDIO` unavailable, the Shell environment cannot run the engine. If AudioPolicy registration fails, save the exact error text shown in the app.

## Build requirements
- JDK 17
- Android SDK platform 36 / build-tools 36.0.0
- Gradle 8.13
- Android Gradle Plugin 8.10.1
- Kotlin 2.1.20

Build with `assembleDebug`, or use `.github/workflows/build-apk.yml` from GitHub Actions.

## Package
- Application ID: `com.rise.sound`
- Version: `0.7.0`

## Technical references
- MemeMic architecture and its Shizuku/AudioPolicy design: https://github.com/XTelegram/MemeMic
- Shizuku UserService model: https://github.com/RikkaApps/Shizuku-API
- AOSP AudioPolicy injector mix (`MIX_ROLE_INJECTOR`, UID matching and `createAudioTrackSource`): https://android.googlesource.com/platform/prebuilts/fullsdk/sources/+/refs/heads/androidx-metrics-release/android-35/android/companion/virtual/audio/VirtualAudioSession.java
- Media3 custom audio processor path: https://developer.android.com/media/implement/editing-app

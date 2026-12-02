# Bubble Depth ASMR (Android)

Native Android app built with Kotlin + Jetpack Compose hosting a custom hardware-accelerated `View` renderer. The renderer is intentionally a single view rather than 800–1,000 composables, so drawing and touch dispatch remain lightweight.

## Experience

- Dense field of translucent, glassy bubbles on a muted midnight-plum background.
- Every bubble is a 20-layer stack. The visible surface layer is golden yellow; successive revealed layers transition through yellow-orange, orange, coral/red, magenta and violet into dark purple.
- Color is determined by depth and never changes as a result of touch or hold progress.
- Hold a bubble for 10 seconds to pop it. Progress advances only while a pointer remains inside that bubble's collider; lifting or moving away pauses the saved progress.
- Multiple fingers can hold separate bubbles simultaneously.
- Hiss begins immediately on hold and its filtered-noise cutoff descends during the ten-second hold.
- Pop is a short procedurally synthesized transient.
- Haptics are disabled on the surface layer. Once a deeper layer is exposed, active touching produces gentle pulses whose amplitude rises slightly with depth. Releasing cancels vibration.
- Ambient music is an original, procedural slow pad generated in real time; there are no third-party or copyrighted audio files.
- Long-press the top-right corner for independent ambient and effect volume controls.

## Build in Android Studio

1. Install Android Studio (current stable) with Android SDK Platform 35 and JDK 17.
2. Open this folder as an existing Gradle project.
3. Let Gradle sync, then select **Build → Build Bundle(s) / APK(s) → Build APK(s)**.
4. The debug APK is created at `app/build/outputs/apk/debug/app-debug.apk`.
5. Install it on an Android 8.0+ device. The app supports portrait and landscape and hides system bars for an immersive experience.

## Build without Android Studio using GitHub Actions

1. Create a GitHub repository and push this project to its `main` branch.
2. Open **Actions → Build Android APK → Run workflow** (or let a push trigger it).
3. Download the `Bubble-Depth-ASMR-debug-apk` artifact from the completed workflow run. It contains `app-debug.apk`.

The included workflow installs Gradle 8.9 and builds with JDK 17 on a GitHub-hosted Android-capable runner.

## Audio assets

No audio assets need to be added. `AsmrAudioEngine.kt` synthesizes the ambient pad, filtered air hiss and pop transient using PCM float samples streamed through Android `AudioTrack`. This keeps the APK self-contained and avoids licensing issues. For a future recorded sound pack, place properly licensed, loop-clean WAV/OGG files under `app/src/main/res/raw/` and replace the procedural sources with a low-latency player; retain the procedural fallback for offline use.

## Important implementation notes

- `BubbleFieldView.kt`: bubble grid, 20-layer stack state, rendering, collider checks, multi-touch ownership, hold timing, haptics and hidden settings gesture.
- `AsmrAudioEngine.kt`: real-time generated audio mix.
- `MainActivity.kt`: immersive activity and Compose-to-View host.
- `app/src/main/AndroidManifest.xml`: vibration permission and orientation support.

The first version is a functional implementation baseline. Device-level profiling is still required to certify 60 fps on the target handset; rendering load depends on screen resolution, refresh rate and GPU.

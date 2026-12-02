# Bubble Depth ASMR — Android 1.2.0

Native Kotlin / Android View renderer hosted by a small Jetpack Compose activity.

## Version 1.2.0 changes

- Finger contact uses an expanded elliptical footprint, so one fingertip can activate a cluster of nearby bubbles. Multiple pointer IDs are tracked independently.
- Every covered bubble accumulates its own active hold time. The pop threshold is five seconds.
- A popped cell advances to the next depth while the original finger remains down. The next layer starts immediately; a continuous 20-second hold can move through four layers without lifting.
- Each cell contains a 21-step fixed color progression: vivid yellow, gold, orange, red, magenta, violet, and near-black purple.
- Three differently colored under-layers are drawn behind each front bubble. Touch pressure displaces the front field and fans nearby bubbles outward, making the colored layers visible as a bowl-shaped indentation. A released finger leaves a fading impression for 2.5 seconds.
- Haptics begin after the surface layer and increase gradually with depth.
- The pressurized-air release sound from 1.1 is retained. Ambient audio has been rewritten as a more audible original four-bar ambient electronic loop with synth pads, a repeating pluck sequence, kick, snare/clap, and closed hi-hats.
- Ambient music and bubble effects retain separate volume controls. Long-press the top-right corner to open settings.

## Build

The GitHub Actions workflow is `.github/workflows/android.yml`. It uses a GitHub-hosted Ubuntu runner, JDK 17, Android SDK 35, and Gradle 8.9. It runs `clean assembleDebug`, verifies the APK, and uploads `Bubble-Depth-ASMR-debug-apk`.

Local build command (optional, not needed on the Raspberry Pi):

```bash
gradle --no-daemon clean assembleDebug
```

APK output:

```text
app/build/outputs/apk/debug/app-debug.apk
```

Package: `com.cart3r.bubbleasmr.debug`
Version: `1.2.0-debug` (debug build)

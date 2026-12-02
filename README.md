# Bubble Depth ASMR — Android v1.1.0

Native Android app written in Kotlin. A single hardware-accelerated custom `View` draws the bubble field so the app can maintain a dense screen without creating hundreds of Compose nodes.

## Version 1.1 improvements

- **Five-second pop time:** each bubble accumulates five seconds of actual touch time. Lifting a finger or moving away pauses progress; returning resumes it.
- **Real contact-patch multi-touch:** each finger is treated as a touch footprint rather than a one-bubble lock. One finger can activate every bubble inside its contact area, and several fingers can work independently at once.
- **Layer reveal:** every bubble has 21 depth levels. Popping advances to the next level while the finger remains down, so the next bubble can immediately begin receiving pressure. A smaller, offset under-layer makes the next hue visible around the surface bubble.
- **Clearer colors:** the surface is a visible saturated yellow, followed by yellow-gold, orange, coral/red, magenta, violet and near-black purple. Hue is fixed by depth and never changes because of touch.
- **Pressed-in field:** bubbles near a finger compress and shift outward/downward to create a soft depression. Releasing leaves a temporary indentation that eases back over about 1.65 seconds. Multiple dents blend together.
- **New procedural audio:** a breathy, pressurized-air release with a descending airy tone replaces the plain hiss. The ambient bed now includes evolving synth pads, a gentle electronic kick/snare/hat groove, soft bass pulses and quiet synth plucks. The composition is generated locally and loops continuously without external files.
- **Haptics:** remain off at the surface and begin on deeper layers while a finger is actively touching.
- **Independent volume controls:** long-press the top-right corner for ambient and bubble-effect volume sliders.

## Project details

- Application ID: `com.cart3r.bubbleasmr`
- Version: `1.1.0` (versionCode 2)
- Minimum Android: 8.0 (API 26)
- Compile/target SDK: 35
- JDK: 17
- Gradle: 8.9

## Build with GitHub Actions (recommended)

The included workflow builds on a GitHub-hosted Ubuntu runner. No Android SDK or local Android compilation is required on the Raspberry Pi.

1. Upload the contents of this project folder to the root of a GitHub repository.
2. Open **Actions → Build Android APK → Run workflow**.
3. Wait for the workflow to complete successfully.
4. Download the `Bubble-Depth-ASMR-debug-apk` artifact.
5. Extract `app-debug.apk` and install it on your Android phone. If prompted, allow installation from the app used to download the APK.

A push to `main` or `master` also triggers the workflow automatically.

## Source layout

- `app/src/main/java/com/cart3r/bubbleasmr/BubbleFieldView.kt` — bubble rendering, depth stack, multi-touch footprints, five-second progress, indentation physics, haptics and settings gesture.
- `app/src/main/java/com/cart3r/bubbleasmr/AsmrAudioEngine.kt` — procedural air-release effect, pop transient and ambient electronic beat.
- `app/src/main/java/com/cart3r/bubbleasmr/MainActivity.kt` — immersive Android activity and custom-view host.
- `.github/workflows/android.yml` — cloud APK build and artifact upload.

## Testing note

The project package can be statically inspected here, but a real Android device/emulator is required to validate tactile contact geometry, audio balance, vibration behavior and frame rate. The GitHub Actions build verifies compilation and APK creation; it does not replace your on-phone experience test.

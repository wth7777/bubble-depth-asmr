# Bubble Depth ASMR — Android 1.3.0

Native Kotlin / Android View renderer hosted by a small Jetpack Compose activity.

## Version 1.3.0 changes

- Bubble breakthrough time is **2 seconds per layer**. The finger remains latched after a pop, so the next layer immediately begins progressing without lifting.
- The surface color is now a restrained pearl/champagne tint instead of vivid yellow. Deeper layers move through apricot, coral, rose, violet, blue, teal, sage, and deep plum.
- Surface fills and three rear layers are much more translucent. Softer rims and highlights preserve the glass/soap-bubble appearance without making the field look opaque.
- The visible indentation and slow recovery after lifting are preserved.
- Haptics now begin on the first active touch instead of waiting until the first layer has popped. A short double pulse becomes stronger with depth; devices without amplitude control use their default vibration strength.
- The existing pressurized-air / tire-deflation sound is preserved. The ambient loop has a wider evolving chord pad, gentler plucks, and occasional glassy bell accents while retaining its soft rhythmic pulse.
- Ambient music and bubble effects retain separate volume controls. Long-press the top-right corner to open settings.

## Build

The GitHub Actions workflow is `.github/workflows/android.yml`. Use the currently working workflow from the existing repository; do not replace a newer working SDK/signing setup with an older copy from this archive. Build on a GitHub-hosted Ubuntu runner, not on the Raspberry Pi.

The install identity must remain:

- Package: `com.cart3r.bubbleasmr`
- Version code: `5`
- Version name: `1.3.0`

The debug APK must use the same signing certificate as the currently installed 1.2.0 app or Android will reject it as an update. Preserve the existing persistent signing configuration and verify the certificate fingerprint before delivery.

APK output: `app/build/outputs/apk/debug/app-debug.apk`

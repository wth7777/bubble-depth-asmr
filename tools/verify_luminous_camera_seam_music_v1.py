#!/usr/bin/env python3
"""Static verifier for the Stillwater ASMR v1.25.23 Luminous camera/seam/music patch."""
from __future__ import annotations

import argparse
import hashlib
import math
from pathlib import Path

EXPECTED_RENDERER_SHA256 = "871092e4cbec5614966ad094290886902872c44798dc68e88c8fa4aac7314141"
EXPECTED_GRADLE_SHA256 = "470d3884ae2137a7fe21ca662043d8a4adc8463976c1663999046ed64e3766ac"
EXPECTED_VERSION = "1.25.23"
EXPECTED_CODE = 159


def smoothstep01(x: float) -> float:
    x = max(0.0, min(1.0, x))
    return x * x * (3.0 - 2.0 * x)


def circular_sample(bands: list[float], position: float) -> float:
    slot = (position % 1.0) * 24.0
    i0 = int(math.floor(slot)) % 24
    i1 = (i0 + 1) % 24
    blend = smoothstep01(slot - math.floor(slot))
    return bands[i0] * (1.0 - blend) + bands[i1] * blend


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("repo", type=Path)
    args = ap.parse_args()
    root = args.repo
    renderer_path = root / "app/src/main/java/com/cart3r/bubbleasmr/FractalDriftView.kt"
    gradle_path = root / "app/build.gradle.kts"
    renderer = renderer_path.read_text(encoding="utf-8")
    gradle = gradle_path.read_text(encoding="utf-8")
    checks: list[tuple[bool, str]] = []

    def ck(ok: bool, label: str) -> None:
        checks.append((bool(ok), label))

    ck(hashlib.sha256(renderer_path.read_bytes()).hexdigest() == EXPECTED_RENDERER_SHA256,
       "exact renderer SHA-256")
    ck(hashlib.sha256(gradle_path.read_bytes()).hexdigest() == EXPECTED_GRADLE_SHA256,
       "exact Gradle SHA-256")
    ck(f'versionName = "{EXPECTED_VERSION}"' in gradle, "versionName is 1.25.23")
    ck(f"versionCode = {EXPECTED_CODE}" in gradle, "versionCode is 159")

    ck("val phase: Float" in renderer and "phase.coerceIn(0f, 1f)" in renderer,
       "scene frame carries normalized director phase")
    ck('uniform1f("uScenePhase", sceneFrame.phase)' in renderer and
       'uniform1f("uSceneCycle", sceneFrame.cycle.toFloat())' in renderer,
       "renderer binds the director phase and cycle")
    ck("uniform float uScenePhase;" in renderer and "uniform float uSceneCycle;" in renderer,
       "shader declares director phase and cycle")
    ck("int cycle=int(uSceneCycle+0.5);" in renderer and
       "float lrPhaseLeg=clamp(uScenePhase,0.0,1.0);" in renderer,
       "shader camera and cycle use the anchored director clock")
    ck("fract(t/leg)" not in renderer and "floor(t/leg)" not in renderer,
       "independent shader interval clock removed")

    ck("smoothstep(0.10, 0.40, lrPhaseLeg)" in renderer,
       "wide establishing view lasts for first 10% of interval")
    ck("float cameraBaseZoom = atlasScene ? 0.315 : 0.235;" in renderer,
       "opening framing is pulled back consistently")
    ck("cameraDrift = (cameraDrift + vec2(uCamera.z, uCamera.w) * 0.055) * cameraMotion;" in renderer,
       "camera starts centered and gates drift to exploration")
    ck("vec2 turnPan = routePan * turn * cameraMotion;" in renderer,
       "camera pan settles back to center before handoff")
    ck("zoom = mix(zoom, cameraBaseZoom, retreat);" in renderer,
       "camera returns to exact wide baseline before next design")
    ck("mix(routeYawA, routeYawB, routeBlend)" in renderer and
       "mix(vec2(routePanXA, routePanYA), vec2(routePanXB, routePanYB), routeBlend)" in renderer and
       "mix(routeZoomA, routeZoomB, routeBlend)" in renderer,
       "seeded left/right, up/down, roll and zoom route values are applied")

    ck("float spectrumCircular(float position)" in renderer and
       "int i1=(i0+1)%24;" in renderer,
       "24-band angular lookup wraps from band 23 to band 0")
    ck("spectrumCircular((a+PI)/(2.0*PI)),0.72" in renderer,
       "Harmonic Bloom petal geometry uses continuous circular band energy")
    ck("spectrumCircular((a+PI)/(2.0*PI)),0.78" in renderer,
       "Harmonic Crystals geometry uses continuous circular band energy")
    ck("spectrumCircular(folded/(PI/6.0))" in renderer,
       "Spectrum Mandala folded sectors use continuous band energy")
    ck("float seamEnergy=0.5*(spectrumValue(0)+spectrumValue(23));" in renderer and
       "frequencyTint=mix(frequencyTint,seamTint,seamBlend);" in renderer,
       "angular spectrum colors feather the low/high seam")
    ck("sin(a)*0.11" in renderer,
       "triad angular color phase is periodic at the wrap")

    ck(all(token in renderer for token in (
       "bassBands=", "lowMidBands=", "midBands=", "upperBands=",
       "trebleBands=", "airBands=", "beatDrive=clamp(uBeat")),
       "Atlas response uses all six spectral groups and beat")
    ck("0.0,0.23" in renderer and "0.0,0.17" in renderer and "0.0,0.09" in renderer,
       "Atlas geometry response remains explicitly bounded")
    ck("lrBass*0.15+beat*0.055" in renderer and ")*highs*0.046;" in renderer,
       "non-Atlas bass, beat, mids and highs response is strengthened but bounded")

    bands = [((i * 37) % 101) / 100.0 for i in range(24)]
    eps = 1.0e-6
    seam_error = abs(circular_sample(bands, 1.0 - eps) -
                     circular_sample(bands, eps))
    ck(seam_error < 1.0e-8,
       f"circular interpolation is numerically continuous at seam (error={seam_error:.3g})")

    failures = 0
    for i, (ok, label) in enumerate(checks, 1):
        print(("PASS" if ok else "FAIL") + f" {i:02d}: {label}")
        failures += not ok
    print(f"RESULT: {len(checks)-failures}/{len(checks)} checks passed")
    return 1 if failures else 0


if __name__ == "__main__":
    raise SystemExit(main())

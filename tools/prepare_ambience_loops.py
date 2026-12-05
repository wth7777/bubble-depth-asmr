#!/usr/bin/env python3
"""Create loop-clean OGGs by crossfading each track's tail into its head.

Requires ffmpeg + ffprobe with libvorbis support. Originals are replaced only
when a complete, non-empty output has been created and probed successfully.
"""
from pathlib import Path
import json
import os
import hashlib
import subprocess
import sys
import tempfile

TRACKS = (
    "background_beat.ogg",
    "alien_engine_room.ogg",
    "industrial.ogg",
    "engine_room.ogg",
    "lofi.ogg",
    "summer_love.ogg",
    "air_pass.ogg",
)
CROSSFADE_SECONDS = 0.060


def run(args):
    return subprocess.run(args, check=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)


def probe(path: Path) -> dict:
    return json.loads(run([
        "ffprobe", "-v", "error", "-show_entries", "format=duration:format_tags",
        "-of", "json", str(path)
    ]).stdout)


def duration_of(path: Path) -> float:
    return float(probe(path)["format"]["duration"])


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def main() -> int:
    raw_dir = Path(__file__).resolve().parents[1] / "app" / "src" / "main" / "res" / "raw"
    missing = [name for name in TRACKS if not (raw_dir / name).is_file()]
    if missing:
        print("Missing ambience files: " + ", ".join(missing), file=sys.stderr)
        return 2
    state_path = Path(__file__).resolve().with_name(".ambience-loop-state.json")
    try:
        state = json.loads(state_path.read_text()) if state_path.is_file() else {}
    except (OSError, json.JSONDecodeError):
        state = {}

    for name in TRACKS:
        source = raw_dir / name
        current_hash = sha256(source)
        if state.get(name) == current_hash:
            print(f"SKIP {name}: already loop-prepared (SHA-256 unchanged)")
            continue
        duration = duration_of(source)
        fade = CROSSFADE_SECONDS
        if duration <= fade * 4:
            raise RuntimeError(f"{name} is too short for a {fade:.3f}s loop crossfade")

        # Split into a middle section and a 150ms tail/head pair. Crossfading
        # the tail into the head, then appending that seam to the middle, makes
        # the final decoded sample meet the first decoded sample continuously.
        with tempfile.TemporaryDirectory(prefix=".stillwater-loop-", dir=raw_dir) as work:
            work = Path(work)
            middle = work / "middle.wav"
            tail = work / "tail.wav"
            head = work / "head.wav"
            seam = work / "seam.wav"
            output = work / "loopclean.ogg"
            middle_duration = duration - (2.0 * fade)

            run(["ffmpeg", "-hide_banner", "-loglevel", "error", "-y",
                 "-i", str(source), "-ss", f"{fade:.6f}", "-t", f"{middle_duration:.6f}",
                 "-c:a", "pcm_f32le", str(middle)])
            run(["ffmpeg", "-hide_banner", "-loglevel", "error", "-y",
                 "-i", str(source), "-ss", f"{duration - fade:.6f}", "-t", f"{fade:.6f}",
                 "-c:a", "pcm_f32le", str(tail)])
            run(["ffmpeg", "-hide_banner", "-loglevel", "error", "-y",
                 "-i", str(source), "-t", f"{fade:.6f}", "-c:a", "pcm_f32le", str(head)])
            run(["ffmpeg", "-hide_banner", "-loglevel", "error", "-y",
                 "-i", str(tail), "-i", str(head),
                 "-filter_complex", f"[0:a][1:a]acrossfade=d={fade:.6f}:c1=qsin:c2=qsin[seam]",
                 "-map", "[seam]", "-c:a", "pcm_f32le", str(seam)])
            run(["ffmpeg", "-hide_banner", "-loglevel", "error", "-y",
                 "-i", str(middle), "-i", str(seam),
                 "-filter_complex", "[0:a][1:a]concat=n=2:v=0:a=1[out]",
                 "-map", "[out]", "-vn", "-c:a", "libvorbis", "-q:a", "7", str(output)])

            if not output.is_file() or output.stat().st_size < 1024:
                raise RuntimeError(f"FFmpeg produced an invalid output for {name}")
            new_duration = duration_of(output)
            expected = duration_of(middle) + duration_of(seam)
            if abs(new_duration - expected) > 0.04:
                raise RuntimeError(
                    f"Unexpected output duration for {name}: {new_duration:.3f}s; expected about {expected:.3f}s"
                )
            os.replace(output, source)
            state[name] = sha256(source)
            state_path.write_text(json.dumps(state, indent=2, sort_keys=True) + "\n")
            print(f"OK {name}: {duration:.3f}s -> {new_duration:.3f}s; {fade*1000:.0f}ms circular crossfade")

    print("All seven ambience loops are prepared. Original filenames and Android resource IDs are unchanged.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

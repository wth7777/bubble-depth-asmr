from pathlib import Path
p = Path(__file__).parents[1] / 'app/src/main/java/com/cart3r/bubbleasmr/MainActivity.kt'
s = p.read_text()
checks = {
    'Sound & Sleep renamed': 'SOUND & SLEEP' in s,
    'four independent sections': all(f'expandedSoundSection == "{key}"' in s for key in ('healing','atmosphere','timer','binaural')),
    'healing frequency controls retained': 'HEALING FREQUENCIES' in s and 'SoundPad(pad.first' in s,
    'atmosphere OGG controls retained': 'ATMOSPHERE SOUNDS' in s and 'SoundPad(oggNames[index].uppercase()' in s,
    'colored noise grouped under atmosphere': s.index('if (expandedSoundSection == "atmosphere")') < s.index('COLORED NOISE') < s.index('ATMOSPHERE SOUNDS'),
    'sleep timer panel retained': 'Start Sleep Timer' in s and 'sleepService?.startTimer' in s,
    'binaural panel retained': 'BinauralBeatPanel(' in s,
    'consistent category button click sound': 'audio.playUiClick()' in s[s.index('SoundCategoryButton('):s.index('if (expandedSoundSection == "healing")')],
    'timer choices persist across collapse': 'sleep_timer_duration_choice' in s and 'sleep_timer_fade_choice' in s,
    'quartz drift no longer selectable': 'CRYSTAL SINGING BOWLS' not in s and 'CrystalSingingBowlView' not in s,
    'metal bowl drift selected': 'METAL SINGING BOWLS' in s and 'MetalSingingBowlView(context)' in s,
    'legacy crystal selection migrates': 'if (saved == "crystal") "metal" else saved' in s,
    'no old monolithic accordion state': 'expandedSound by remember' not in s,
}
for name, ok in checks.items(): print(('PASS' if ok else 'FAIL') + ': ' + name)
if not all(checks.values()): raise SystemExit(1)

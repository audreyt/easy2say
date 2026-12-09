# Dual-lane zh→en validation (Android hardware checklist)

`DualSpeechSession` runs two on-device `SpeechRecognizer` instances (zh
primary, en secondary) into one engine session's dual lanes. Whether two
recognizers can share the mic is OEM-dependent — the supervisor degrades
to single-lane whenever the English lane fails or never starts — so this
checklist must pass on hardware before dual-lane is claimed working.

## Setup

- Pixel (reference device), Android 14+, Play Services updated, network
  available for the one-time model downloads.
- Install the debug APK, open Easy2Say (not the probe), set primary
  `zh-TW`, target `en-US`, caption mode.

## Checks

1. **Dual engages.** Tap START. After both models report ready, the status
   line reads `… · dual-lane zh+en`. Speak Mandarin with embedded English
   ("我們來做一個 demo"); the English span must appear as its own row in
   the translation half (dual composer routing), not as pinyin in the
   Chinese row.
2. **Single-lane fallback (secondary missing).** Remove the English speech
   pack (Settings → System → Languages → on-device models, or test on a
   device whose pack never downloaded). START shows a fallback toast and
   `… · single-lane`; Mandarin captions continue normally.
3. **Secondary death mid-session.** With dual engaged, revoke nothing —
   instead background/foreground the app and take a phone call; the
   session must either stay dual or demote to single-lane with a toast,
   never freeze or duplicate rows. (Exact behavior is OEM-dependent;
   record what the device does.)
4. **No double recognition.** With dual engaged, speak English-only: the
   English row must appear once. Speak Mandarin-only: no ghost English
   rows from the secondary lane.
5. **Restart stability.** STOP → START three times; dual re-engages each
   time with no leaked recognizers (no "recognizer busy" within 30 s).

## Recording results

Export a capability receipt (button below the transcript) on each tested
device and file it with the result (`docs/oem-coverage.md`): device,
build fingerprint, dual/single outcome, and any OEM-specific behavior.

## Emulator note

The Android emulator (even GMS images) does not provide downloadable
on-device speech packs, so it only validates the *fallback* path: START
must fail loudly per recognizer with a clear status, never hang. Dual
success requires hardware.

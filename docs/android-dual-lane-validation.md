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

## Recorded result: Pixel 11 Pro Fold, Android 17 (2026-12-09)

Device fingerprint `google/yogi/yogi:17/CD1A.260905.001.B1/16238327:user/release-keys`
(SDK 37). Receipt: `docs/android-pixel-11-pro-fold-receipt.json`.

- **Models and translation: PASS.** Android reported `cmn-Hant-TW` and `en-US`
  installed. The app now maps `cmn` to Mandarin and puts the actual installed
  tag into recognizer intents. The Traditional Chinese system translation pack
  was added through Android's model UI; the receipt reports `zh-Hant → en` on
  device. A real Mandarin prompt produced `我們來做一個` and `Let's do one`.
- **Dual startup and secondary callbacks: PASS after fixes.** Both recognizers
  reach `onReadyForSpeech`; the secondary initially retried `recognizer busy`
  for about five seconds. Real recorded Harvard speech then produced secondary
  partials and finals. The status no longer engages dual at the earlier
  `startListening` call.
- **Microphone ownership: FIXED.** The first parallel Silero `AudioRecord`
  caused `com.google.android.as` to become `silenced:true`. System recognition
  now uses recognizer speech bounds without that second recorder; Silero stays
  inline in the single-owner Taigi path.
- **English-only rows: FIXED at the composer, not replayed acoustically.**
  Secondary-only finals exposed the composer's missing no-primary-Latin path.
  Standalone final and volatile rows now have red/green unit coverage. The
  exact embedded `demo` span was not observed, and no final acoustic replay was
  made because the owner explicitly requested no further sound.
- **Lifecycle: PASS after fixes.** HOME/relaunch retained the dual-ready state;
  three STOP/START cycles all re-engaged. STOP clears the lane suffix. When
  post-ready contention persisted, the app demoted to single-lane, stopped the
  secondary, recreated the primary after a local service disconnect, and after
  30 seconds showed `Listening on device · single-lane` with Google speech
  capture unsilenced.
- **Still not exercised:** removing the English pack for the missing-secondary
  case, a phone call while dual, and a fresh final-build speech/row-duplication
  run. Those remain required for a broader claim, not silent PASSes.

## Emulator note

The Android emulator (even GMS images) does not provide downloadable
on-device speech packs, so it only validates the *fallback* path: START
must fail loudly per recognizer with a clear status, never hang. Dual
success requires hardware.

# Easy2Say for Android

On-device bilingual captions for Android 14+ (minSdk 34), reusing the same
engine architecture as iOS: recognizer events → `CaptionCore` reducer →
`CaptionDocument` → halves + transcript. No `INTERNET` permission.

## Modules

- `:core` — pure-JVM Kotlin port of the Swift caption engine
  (`Sources/V2SApp/Captions` plus the engine-used subset of
  `CaptionLanguagePolicy`/`SentenceBoundaryHeuristics`). Zero Android
  dependencies; unit-tested on the JVM. Line breaking is injected via
  `CaptionFontMetrics` (CoreText on Apple, `Paint` in the app, fixed-width
  in tests). When the Swift engine changes, port the change here with test
  coverage.
- `:app` — the Android app:
  - `spike/` — the original on-device probe (`SpeechRecognizer` +
    `TranslationManager`, capability receipts). Still exported for `adb`;
    no longer the launcher.
  - `app/` — the product: `Easy2SayActivity` (halves, transcript, mode /
    language config), `EngineSessionDriver` (recognizer callbacks →
    engine inputs), `PaintFontMetrics`.

## Session mapping

- Caption mode: one session (primary → target). Traditional Chinese → English
  tries two recognizers and reports dual only after both become ready.
  On fallback the primary keeps listening; the next START tries both again.
- Unlike the Apple analyzer, the Android driver gives each final a range on
  a shared cursor. The composer sees only the current turn. A primary Latin
  span can use secondary English from that turn; a secondary-only final can
  stand alone. Committed rows retain their IDs for late translations and
  leave the document at the 400-row cap. START resets the transcript and
  cancels outstanding translations; internal retries do not.
- Conversation mode: one caption session per side (Android *has* spoken
  language detection, so no dual transcribers are needed). Session A hears
  the primary language and targets the secondary; session B is the reverse.
  Panes then resolve so each half reads one language.
- Android reports no word timing, so audio ranges are synthesized from a
  monotonic session clock (see `EngineSessionDriver`); recognizer speech
  bounds drive system-caption VAD. Silero ONNX runs inline on Taigi capture
  buffers; no parallel microphone tap competes with `SpeechRecognizer`.

## Verify

```bash
cd android
./gradlew :core:test
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

## On-device ML status

- Silero VAD: shipped for Taigi. `scripts/export_silero_vad_onnx.py` converts
  the pinned JIT (same provenance as the Core ML build, parity-checked) to
  `app/src/main/assets/silero_vad.onnx`; `SileroVadEngine` runs inline in
  `TaigiCaptureSession`. System recognizers use their own speech bounds because
  a second `AudioRecord` can silence the recognizer on Android.
- Taigi Breeze-ASR-26: engine shipped, int8 weights exported on the DGX
  (`~/v2s-work/breeze-onnx/`, not in git). Mel frontend, BPE tokenizer,
  greedy loop, Taiwan normalizer, ORT backend, provisioning, and
  VAD-gated capture are implemented and tested. Copy `encoder.onnx`,
  `decoder.onnx`, and `weights_manifest.json` onto the device per
  `docs/android-taigi-weights.md`.
- Sortformer diarization: seam shipped, ONNX export blocked. Attribution
  core, driver hook (finals carry `speakerIndex` into rows and badges),
  and provisioning status are wired and tested. The NVIDIA checkpoint is
  pinned, but `concat_and_pad`'s data-dependent slice does not export;
  see `docs/android-diarization.md`. Captions stay unlabeled without it.
- Dual-lane zh→en caption: shipped with supervised fallback
  (`DualSpeechSession` + `DualLaneSupervisor`). Pixel results and remaining
  hardware cases are recorded in `docs/android-dual-lane-validation.md`.
- OEM coverage: the app exports capability receipts (button below the
  transcript); the Pixel receipt and expectations matrix live in
  `docs/oem-coverage.md`; other OEMs remain unverified.

Release note: the debug APK is ~80 MB (full ORT native libs × 2 ABIs +
  models). Ship releases as an App Bundle (per-ABI native delivery) and
  consider an ORT custom build if size matters.

# Android OEM on-device coverage

Unlike iOS — where Apple guarantees the speech, translation, and ML
stacks — Android's on-device models vary by OEM, Play Services presence,
and whether the user ever downloaded the language packs. The app degrades
per capability (never silently): every screen that depends on a model
shows a receipt-style status, and the speech/translation/VAD paths each
have a fallback or a loud failure.

## How to file a result

On the device: run a caption session, a conversation session, and (if
applicable) dual-lane zh→en; tap **Export capability receipt**; attach
the receipt plus the observed outcome to the row below.

## Matrix (expectations from platform knowledge — verify on hardware)

| Device class | On-device speech | Translation | VAD | Taigi/Diarizer | Status |
|---|---|---|---|---|---|
| Pixel 11 Pro Fold (Android 17, GMS) | ✅ `cmn-Hant-TW` + `en-US` | ✅ `zh-Hant→en` after system pack install | Recognizer bounds; inline Silero for Taigi | weights-gated | Partial hardware coverage (2026-12-09); later fixes tested on JVM |
| Pixel 6+ (GMS, Play Services current) | ✅ downloadable packs | ✅ GMS backend | ✅ bundled | weights-gated | Reference: validate first |
| Samsung Galaxy S (One UI 6+, GMS) | ✅ expected (Google packs) | ✅ expected | ✅ bundled | weights-gated | Unverified |
| Xiaomi/OPPO/vivo global (GMS) | ✅ expected | ✅ expected | ✅ bundled | weights-gated | Unverified |
| China-market builds (no GMS) | ❌ expected missing | ❌ expected missing | ✅ bundled (no GMS needed) | weights-gated | Unverified — app must show clear missing-model status, captions unavailable |
| AOSP emulator images | ❌ no packs | ❌ no backend | ✅ loads (x86_64 slice) | weights-gated | Validates fallback paths only |

Notes:

- "Expected" means the platform provides the API surface plus a model
  distribution channel — it is not a claim until a receipt says so.
- `TranslationManager` (API 31+) and `createOnDeviceSpeechRecognizer`
  (API 34+) are framework APIs, but their *models* come from GMS or the
  OEM. Without a backend, both report empty capability lists, which the
  app surfaces as missing-model status.
- Silero VAD and ORT native libs ship in the APK (arm64-v8a/x86_64) and never
  depend on GMS. System recognition uses recognizer bounds rather than a
  parallel recorder; Taigi weights and the Sortformer export remain external or
  blocked as documented.
- Pixel evidence: `docs/android-pixel-11-pro-fold-receipt.json` and the recorded
  result in `docs/android-dual-lane-validation.md`. That run covers caption and
  dual-lane paths; automatic conversation mode was not exercised.
- Dual-lane additionally requires two concurrent recognizers; see
  `docs/android-dual-lane-validation.md`.

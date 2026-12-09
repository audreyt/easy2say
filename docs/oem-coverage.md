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

| Device class | On-device speech | Translation | VAD (ORT+Silero) | Taigi/Diarizer | Status |
|---|---|---|---|---|---|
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
- Silero VAD and the Whisper/Sortformer backends ship in the APK (model +
  ORT native libs for arm64-v8a/x86_64) and never depend on GMS.
- Dual-lane additionally requires two concurrent recognizers; see
  `docs/android-dual-lane-validation.md`.

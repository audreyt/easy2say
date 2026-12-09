# Taigi weights for Android (Breeze-ASR-26 ONNX)

The Android Taigi path runs the same model family as iOS (MediaTek
Research Breeze-ASR-26, a Whisper-large-v2 finetune for Taiwanese Hokkien)
through ONNX Runtime instead of WhisperKit. The app ships the tokenizer,
phrase table, mel frontend, greedy loop, and ORT backend; this document
covers the one missing piece: the weight files, which are too large to
convert or validate in CI (~6.1 GB fp32 source).

Nothing here changes the product contract: Breeze-ASR-26 maps Taigi
speech to **Mandarin Chinese characters**, not native Taibun. The UI must
keep labeling it 台語（華文轉寫）.

## Provenance (pin before export)

- Base weights: `MediaTek-Research/Breeze-ASR-26`, revision
  `7b992682e7f5ceedd0a41ebec240f01ba469d19e` (2026-04-21, Apache-2.0 —
  see `LICENSES/Breeze-ASR-26.txt`). Re-pin deliberately; never float.
- Architecture: `WhisperForConditionalGeneration`, d_model 1280, 32+32
  layers, 20 heads, vocab 51865. The Android backend asserts all of these.

## Export (GPU workstation)

`scripts/export_breeze_asr_26_onnx.py` is the recipe. It forces eager
attention (SDPA vs the exported graph differed by 1.5e-2), saves weights
as an external-data sidecar when the protobuf would exceed 2 GiB, checks
the model by path, and inlines the int8 graphs when they fit under 2 GiB
so `OrtWhisperBackend.create` can load them from byte arrays.

```bash
python scripts/export_breeze_asr_26_onnx.py \
  --source breeze-src \
  --output-dir breeze-onnx \
  --overwrite
```

## Exported on DGX (2026-10-13)

Workstation `192.168.1.114` (`aitopatom-da32`), torch 2.10.0+cu128, ORT
1.31.0, opset 18. Artifacts are not in git (about 1.5 GB). They live at
`~/v2s-work/breeze-onnx/` on that machine.

| file | bytes | sha256 |
| --- | --- | --- |
| encoder.onnx | 639917978 | `425c3737b3e14ae09e924e30b82d759c188c986a4191acd03d9535d0d43ccb4e` |
| decoder.onnx | 913135599 | `f480fced3fe5c2e96b7c6c042e243b2098f6484a6d1ceb1bff6c2960d080e43f` |

Dynamic int8, single-file (no sidecar). Parity vs eager fp32 torch, seed
26: encoder max abs 0.00230 (tolerance 5e-3; cosine 1.0, four greedy
tokens agreed on the diagnosis mel), decoder logits max abs 2.14e-4,
decoder state max abs 2.67e-5, next-token ids matched for P=4 and P=0.
Published int8 smoke: finite logits, `next_token=7`, encoder shape
`[1, 1500, 1280]`. Common Voice 17 nan-TW/zh-TW had no data files at the
pinned revision, so there is no held-out clip CER yet.

```bash
scp 192.168.1.114:~/v2s-work/breeze-onnx/{encoder.onnx,decoder.onnx,weights_manifest.json} .
# then adb push into the debuggable app's files/taigi/ (run-as)
```

Required I/O contract (`OrtWhisperBackend` asserts the names/shapes):

| graph   | input         | shape               | output        | shape                |
| ------- | ------------- | ------------------- | ------------- | -------------------- |
| encoder | `mel` f32     | [1, 80, 3000]       | `encoder_out` | [1, 1500, 1280]      |
| decoder | `tokens` i64  | [1, T]              | `logits`      | [1, T, 51865]        |
| decoder | `encoder_out` | [1, 1500, 1280]     | 32× present   | [1, 20, P+T, 64]     |
| decoder | 32× past k/v  | [1, 20, P, 64]      |               |                      |

Past/present names are matched tolerantly (family + role + layer index
as tokens), so both `past_key_values.0.key` and `past_key_0` styles work.
The first step feeds an empty (P=0) past — confirm the export runs with
zero-length past tensors (the smoke check below covers this).

## Quantization (measure before shipping)

Suggested starting point, then measure CER + latency on a flagship:

- The DGX export already applied dynamic int8 (`QuantType.QInt8`) and
  inlined both graphs under 2 GiB (encoder 610 MiB, decoder 871 MiB).
- Encoder fp16 remains an option if int8 CER regresses on device.

If CER regresses vs the iOS 4-bit build beyond the published band
(14.49–52.78% per clip, 30.13% mean), keep the decoder fp32 and quantize
the encoder only.

## Validation (required before release)

1. Smoke: load both graphs in `onnxruntime`, run the mel golden
   (`android/core/src/test/resources/whisper_mel_golden.json`, first 120
   frames zero-padded to 3000) through encoder + 4-token SOT decoder step;
   assert finite logits and present-cache growth.
2. Quality: transcribe held-out Taigi clips with transformers (fp32
   reference) and the ONNX pair; CER must stay inside the published band.
3. Device: install on a Pixel, provision per below, transcribe the same
   clips in-app; compare against the iOS build's transcripts.

## Provisioning on device

Weights never ship in the APK. Place them in the app's files directory:

```
<files>/taigi/encoder.onnx
<files>/taigi/decoder.onnx
<files>/taigi/weights_manifest.json   # {"files": {"encoder.onnx": sha256, "decoder.onnx": sha256}}
```

`TaigiProvisioning` verifies the manifest shas before loading and reports
Missing/Corrupt otherwise. Debug installs can push via
`adb push … /data/local/tmp` + in-app import (a file picker is future
work; `run-as` works on debuggable builds).

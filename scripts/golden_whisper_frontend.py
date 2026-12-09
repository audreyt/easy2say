#!/usr/bin/env -S uv run
# /// script
# requires-python = ">=3.11"
# dependencies = [
#   "numpy==1.26.4",
#   "transformers>=4.45,<5",
# ]
# ///
"""Generate golden fixtures for the Kotlin Whisper frontend (tokenizer + mel).

Uses HuggingFace transformers (the reference Whisper implementation) on the
pinned Breeze tokenizer directory, so the Kotlin port is validated against
authoritative numbers rather than the author's memory of the spec.

Outputs (committed test fixtures):
  android/core/src/test/resources/whisper_tokenizer_golden.json
  android/core/src/test/resources/whisper_mel_golden.json
"""

from __future__ import annotations

import inspect
import json
from pathlib import Path

import numpy as np
from transformers import WhisperFeatureExtractor, WhisperTokenizer

REPOSITORY_ROOT = Path(__file__).resolve().parents[1]
TOKENIZER_DIR = REPOSITORY_ROOT / "ios/Resources/BreezeASR26"
FIXTURE_DIR = REPOSITORY_ROOT / "android/core/src/test/resources"


def main() -> int:
    if not (TOKENIZER_DIR / "vocab.json").is_file():
        print(f"Missing tokenizer dir {TOKENIZER_DIR}; run scripts/fetch_breeze_asr_26.sh first.")
        return 1

    # Show exactly what the reference implementation does (for the record).
    source_file = inspect.getsourcefile(WhisperFeatureExtractor)
    print(f"Reference: {source_file}")
    extractor = WhisperFeatureExtractor()
    print(f"n_fft={extractor.n_fft} hop={extractor.hop_length} mels={extractor.feature_size} "
          f"sr={extractor.sampling_rate} n_samples={extractor.n_samples} nb_max_frames={extractor.nb_max_frames}")

    tokenizer = WhisperTokenizer.from_pretrained(str(TOKENIZER_DIR), language="zh", task="transcribe")
    print(f"Tokenizer vocab={tokenizer.vocab_size} eot={tokenizer.eos_token_id} "
          f"zh={tokenizer.convert_tokens_to_ids('<|zh|>')} "
          f"transcribe={tokenizer.convert_tokens_to_ids('<|transcribe|>')} "
          f"notimestamps={tokenizer.convert_tokens_to_ids('<|notimestamps|>')}")

    texts = [
        "你好世界",
        "Hello world",
        "今天我們來開會討論budget的問題",
        "Mr. Smith went to Washington, D.C. in 2026!",
        "台語（華文轉寫）",
        "123 4567 89",
        "喵~Lecture 101: 臺北101。",
    ]
    tokenizer_golden = {
        "eot": tokenizer.eos_token_id,
        "sot_sequence_zh_transcribe": tokenizer.prefix_tokens[:4],
        "cases": [
            {"text": text, "ids": tokenizer.encode(text, add_special_tokens=False)}
            for text in texts
        ],
    }
    # Round-trip through decode must reproduce the text exactly.
    for case in tokenizer_golden["cases"]:
        decoded = tokenizer.decode(case["ids"], skip_special_tokens=True)
        if decoded != case["text"]:
            raise SystemExit(f"reference round-trip failed for {case['text']!r}: {decoded!r}")

    FIXTURE_DIR.mkdir(parents=True, exist_ok=True)
    (FIXTURE_DIR / "whisper_tokenizer_golden.json").write_text(
        json.dumps(tokenizer_golden, ensure_ascii=False, indent=1) + "\n"
    )
    print(f"Wrote whisper_tokenizer_golden.json ({len(texts)} cases)")

    # Deterministic 1 s signal: voiced stack + noise. The extractor pads to
    # 30 s (3000 frames); the golden keeps the first 120 frames (1 s of
    # content plus the content-to-padding transition).
    rng = np.random.RandomState(7)
    t = np.arange(16_000, dtype=np.float64) / 16_000.0
    signal = (
        0.30 * np.sin(2 * np.pi * 140.0 * t)
        + 0.15 * np.sin(2 * np.pi * 280.0 * t)
        + 0.05 * rng.standard_normal(t.shape)
    ).astype(np.float32)
    features = extractor(signal, sampling_rate=16_000, return_tensors="np")["input_features"]
    assert features.shape == (1, 80, 3000), features.shape
    mel_golden = {
        "sample_rate": 16_000,
        "signal_seconds": 1.0,
        "signal": signal.astype(float).tolist(),
        "frames_total": 3000,
        "frames_kept": 120,
        "frames": features[0, :, :120].astype(float).tolist(),
    }
    (FIXTURE_DIR / "whisper_mel_golden.json").write_text(json.dumps(mel_golden) + "\n")
    print("Wrote whisper_mel_golden.json (80x120 frames)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

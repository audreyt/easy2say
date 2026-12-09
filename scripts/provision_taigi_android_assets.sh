#!/usr/bin/env bash
# Provisions the small Taigi text assets (tokenizer + Taiwan phrase table)
# into android/app/src/main/assets/taigi/ with SHA-256 verification.
#
# The tokenizer files come from the same pinned revision as iOS
# (weiren119/Breeze-ASR-26-coreml-4bit-palette@ccce05d8, fetched by
# scripts/fetch_breeze_asr_26.sh); the pins below mirror that script, so any
# upstream change fails loudly here too. TWPhrases.txt is the tracked source
# file shared with the Swift normalizer.
#
# Model *weights* are NOT provisioned here: see
# docs/android-taigi-weights.md for the ONNX conversion recipe.
set -euo pipefail

repo_root="$(cd "$(dirname "$0")/.." && pwd)"
src="$repo_root/ios/Resources/BreezeASR26"
phrases="$repo_root/Sources/V2SApp/Resources/TWPhrases.txt"
dest="$repo_root/android/app/src/main/assets/taigi"

verify() {
  local expected="$1"
  local file="$2"
  if [[ ! -f "$file" ]]; then
    echo "Missing Taigi asset source: $file" >&2
    echo "Run scripts/fetch_breeze_asr_26.sh first." >&2
    exit 1
  fi
  local actual
  actual="$(shasum -a 256 "$file" | cut -d ' ' -f 1)"
  if [[ "$actual" != "$expected" ]]; then
    echo "Checksum mismatch for $file" >&2
    echo "expected: $expected" >&2
    echo "actual:   $actual" >&2
    exit 1
  fi
}

# Pins mirror scripts/fetch_breeze_asr_26.sh (revision ccce05d8).
verify "50d6a919f0a0601d56a04eb583c780d18553aa388254ba3158eb6a00f13e2c1a" "$src/vocab.json"
verify "2df2990a395e35e8dfbc7511e08c12d56018d8d04691e0133e5d63b21e154dc6" "$src/merges.txt"
verify "9715fd2243b6f06a5858b5e32950d2853f73dd5bc201aafcf76f5082a2d8acd1" "$src/added_tokens.json"
verify "bcb435b744ee3e522beb9b18fcc5486a36ed4763c6aa642ce18112fb5d604e31" "$phrases"

mkdir -p "$dest"
cp "$src/vocab.json" "$src/merges.txt" "$src/added_tokens.json" "$dest/"
cp "$phrases" "$dest/TWPhrases.txt"

{
  echo "{"
  echo '  "tokenizer_revision": "ccce05d878df112eece85c13827a8fb16c790843",'
  echo '  "files": {'
  for f in vocab.json merges.txt added_tokens.json TWPhrases.txt; do
    sha="$(shasum -a 256 "$dest/$f" | cut -d ' ' -f 1)"
    echo "    \"$f\": \"$sha\","
  done | sed '$ s/,$//'
  echo '  }'
  echo "}"
} > "$dest/manifest.json"

echo "Provisioned Taigi text assets to $dest ($(du -sh "$dest" | cut -f1))"

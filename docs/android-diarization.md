# Speaker diarization for Android (Sortformer ONNX)

iOS diarizes with FluidAudio's Sortformer v2.1 Core ML build
(`FluidInference/diarization-coreml`, NeMo `diar_streaming_sortformer_4spk`
lineage). Android needs the same model family as ONNX; this document is the
export contract. Shipped today: the attribution core (`SpeakerAttribution`
in `:core`, ported from `LiveDiarizationEngine` and unit-tested), the
`StreamingDiarizer` interface, the driver attribution hook (finals carry
`speakerIndex` end to end into rows and viewport badges), and provisioning
status. Missing: the weight files and the ORT backend behind the interface.

## License check (do this first)

The Core ML build the iOS app uses is CC-BY-4.0 (see
`THIRD_PARTY_NOTICES.md`). A fresh export from NVIDIA's NeMo checkpoint
is **not** that license. The Hugging Face card for
`nvidia/diar_streaming_sortformer_4spk-v2.1` declares
`license_name: nvidia-open-model-license`
(<https://www.nvidia.com/en-us/agreements/enterprise-software/nvidia-open-model-license/>).
Do not ship those weights under the FluidAudio CC-BY notice. Recorded in
`THIRD_PARTY_NOTICES.md`. Weights are not in this repo.

## Provenance (pinned 2026-10-13)

- Checkpoint: `nvidia/diar_streaming_sortformer_4spk-v2.1`, revision
  `cd03eee90fbec18297ac31b8c21546e596b7f71c`. Local file on the DGX:
  `~/v2s-work/sortformer-src/diar_streaming_sortformer_4spk-v2.1.nemo`
  (471367680 bytes).
- Config from `model_config.yaml`: 16 kHz, 128 mel features (the stock
  `streaming_input_examples()` hardcodes 80 and must be rewritten),
  subsampling factor 8, cache length 188, hidden 512, 4 speakers.

## Export blocker (2026-10-13, DGX)

NeMo 3.0.0 is installed. `scripts/export_sortformer_onnx.py` loads the
pinned `.nemo` and calls `model.export(..., check_trace=True)` after
rewriting the example to 128 features. Both the TorchScript exporter and
a dynamo `torch.onnx.export` of `forward_for_export` fail in
`concat_and_pad` (`nemo/collections/asr/modules/sortformer_modules.py:341`),
which slices each batch row by a data-dependent length:

- TorchScript: `SymbolicValueError: Rank must be 0 or 1, not None` on
  `emb[batch_idx, : length[batch_idx]]`.
- Dynamo: `GuardOnDataDependentSymNode` on the same slice.

No ONNX file was written. A vectorized rewrite of `concat_and_pad` would
be a NeMo patch, not a flag on the current export API. Captions stay
unlabeled until that patch exists. The attempt is logged on the DGX at
`~/v2s-work/logs/export-sortformer.log` and
`~/v2s-work/logs/export-sortformer-dynamo.log`.

## Export (GPU workstation with NeMo)

NeMo must export the streaming Sortformer encoder with explicit cache
I/O (the stock `.nemo` is a training artifact, not an inference graph):

1. Install a NeMo version that supports ONNX export of the streaming
   Sortformer (`nemo_toolkit[asr]`, torch, onnx).
2. Trace/export the encoder in eval mode with cache in/out and fixed
   chunk input (match the checkpoint's streaming chunk: typically 96
   frames / 0.96 s at 10 ms hop — confirm from the checkpoint config).
3. Verify outputs: per-chunk slot posteriors [1, chunks, 4] plus updated
   cache tensors, parity-checked against NeMo inference on the same audio
   (tolerance 1e-4).

`scripts/export_sortformer_onnx.py` is that script. It pins the revision
above and stops where the exporter stops (see the blocker). Do not treat
a successful `model.export` as available until `concat_and_pad` is
rewritten to be traceable.

## Required backend contract

The future `SortformerOnnxDiarizer : StreamingDiarizer` must:

- consume 16 kHz mono in chunk multiples, carrying cache across chunks;
- threshold slot posteriors into speech intervals per slot (tune the
  threshold against the iOS build's behavior on shared clips);
- keep tentative (uncommitted) vs finalized intervals, since
  `SpeakerAttribution` prefers finalized and falls back to tentative;
- attribute in display-index space (0 = first speaker heard), stable for
  the session.

## Validation (required before release)

1. Parity: same clips through NeMo (reference) and the ONNX backend —
   identical display indices and DER within 1 point.
2. Product: shared two-speaker clips through the iOS and Android builds —
   same speaker turns on the same rows.
3. Provisioning: weights + `diarization_manifest.json`
   (`{"files": {name: sha256}}`) in the app's `diarization/` files
   directory; `SortformerProvisioning.status` gates loading, and captions
   continue unlabeled when missing.

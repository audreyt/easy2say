#!/usr/bin/env python3
"""Export Breeze-ASR-26 (Whisper-large-v2 finetune) to encoder + cached-decoder ONNX.

Runs on a GPU workstation (see docs/android-taigi-weights.md); needs torch,
transformers, onnx, onnxruntime. The export uses torch.dynamo with explicit
past/present tensors (64 each, layer-major k/v pairs) and post-renames I/O
to the contract `OrtWhisperBackend` implements:

  encoder: mel [1,80,3000] f32 -> encoder_out [1,1500,1280] f32
  decoder: tokens [1,T] i64 + encoder_out + past_key/value_{0..31}
           [1,20,P,64] f32 -> logits [1,T,51865] f32 +
           present_key/value_{0..31} [1,20,P+T,64] f32

Stages: fp32 export -> ORT parity vs torch (incl. empty-past first step) ->
dynamic-int8 quantization -> manifest + shas. Any parity failure aborts
before artifacts are written.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import shutil
import tempfile
from pathlib import Path

import numpy as np
import onnx
import onnxruntime as ort
import torch
from onnxruntime.quantization import QuantType, quantize_dynamic
from torch import nn
from transformers import WhisperForConditionalGeneration
from transformers.cache_utils import DynamicCache, EncoderDecoderCache

SOURCE_REPO = "MediaTek-Research/Breeze-ASR-26"
SOURCE_REVISION = "7b992682e7f5ceedd0a41ebec240f01ba469d19e"
N_MELS = 80
N_FRAMES = 3000
N_STATES = 1500
D_MODEL = 1280
N_LAYERS = 32
N_HEADS = 20
HEAD_DIM = 64
VOCAB_SIZE = 51_865
SOT = [50258, 50260, 50359, 50363]
OPSET_VERSION = 18
ENCODER_TOLERANCE = 5e-3
DECODER_LOGITS_TOLERANCE = 5.0
DECODER_STATE_TOLERANCE = 0.5
PARITY_SEED = 26


class ExportError(RuntimeError):
    pass


class EncoderWrapper(nn.Module):
    def __init__(self, encoder: nn.Module) -> None:
        super().__init__()
        self.encoder = encoder

    def forward(self, mel: torch.Tensor) -> torch.Tensor:
        return self.encoder(mel).last_hidden_state


def cache_from_pairs(
    pairs: list[tuple[torch.Tensor, torch.Tensor]] | tuple[tuple[torch.Tensor, torch.Tensor], ...],
    like: torch.Tensor,
) -> EncoderDecoderCache:
    self_cache = DynamicCache(list(pairs))
    empty_key = like.new_zeros((like.shape[0], N_HEADS, 0, HEAD_DIM))
    empty_value = like.new_zeros((like.shape[0], N_HEADS, 0, HEAD_DIM))
    cross_cache = DynamicCache([(empty_key, empty_value) for _ in range(N_LAYERS)])
    return EncoderDecoderCache(self_cache, cross_cache)


def present_tensors(past: EncoderDecoderCache) -> list[torch.Tensor]:
    return [tensor for layer in past.self_attention_cache.layers for tensor in (layer.keys, layer.values)]


def build_decoder_wrapper(decoder: nn.Module, proj_out: nn.Module) -> nn.Module:
    params = ", ".join(
        f"past_key_{layer}, past_value_{layer}" for layer in range(N_LAYERS)
    )
    regroup = ", ".join(
        f"(past_key_{layer}, past_value_{layer})" for layer in range(N_LAYERS)
    )
    flatten = ", ".join(f"present[{index}]" for index in range(N_LAYERS * 2))
    namespace: dict = {
        "nn": nn,
        "torch": torch,
        "cache_from_pairs": cache_from_pairs,
        "present_tensors": present_tensors,
    }
    exec(
        "class DecoderWithCache(nn.Module):\n"
        "    def __init__(self, decoder, proj_out):\n"
        "        super().__init__()\n"
        "        self.decoder = decoder\n"
        "        self.proj_out = proj_out\n"
        f"    def forward(self, tokens, encoder_out, {params}):\n"
        f"        pairs = [{regroup}]\n"
        "        past = cache_from_pairs(pairs, encoder_out)\n"
        "        out = self.decoder(input_ids=tokens, encoder_hidden_states=encoder_out,\n"
        "                           past_key_values=past, use_cache=True)\n"
        "        logits = self.proj_out(out.last_hidden_state)\n"
        "        present = present_tensors(out.past_key_values)\n"
        f"        return (logits, {flatten})\n",
        namespace,
    )
    return namespace["DecoderWithCache"](decoder, proj_out)


def parse_arguments() -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="Export Breeze-ASR-26 to ONNX.")
    parser.add_argument("--source", type=Path, required=True, help="Local model dir (pinned revision).")
    parser.add_argument("--output-dir", type=Path, required=True, help="Destination dir for .onnx + manifest.")
    parser.add_argument("--overwrite", action="store_true")
    parser.add_argument("--skip-quantization", action="store_true", help="Skip the int8 stage (debug).")
    return parser.parse_args()


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as source:
        for block in iter(lambda: source.read(64 * 1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


TWO_GIB = 2 * 1024 * 1024 * 1024
EXTERNAL_DATA_THRESHOLD = 1024


def rename_io(model_path: Path, input_names: list[str], output_names: list[str]) -> None:
    """Rename graph I/O by order (dynamo's own names are not contractual).

    Whisper-large encoder graphs exceed the 2 GiB protobuf limit, so the
    in-memory ``check_model(model)`` call raises even when ``onnx.load``
    succeeded. Save weights as one sidecar and check the path.
    """
    model = onnx.load(str(model_path), load_external_data=True)
    graph_inputs = [i for i in model.graph.input if i.name not in {v.name for v in model.graph.initializer}]
    if len(graph_inputs) != len(input_names):
        raise ExportError(f"{model_path.name}: {len(graph_inputs)} inputs, expected {len(input_names)}")
    if len(model.graph.output) != len(output_names):
        raise ExportError(f"{model_path.name}: {len(model.graph.output)} outputs, expected {len(output_names)}")
    rename = {}
    for value, name in zip(graph_inputs, input_names):
        rename[value.name] = name
        value.name = name
    for value, name in zip(model.graph.output, output_names):
        rename[value.name] = name
        value.name = name
    for node in model.graph.node:
        for i, name in enumerate(node.input):
            if name in rename:
                node.input[i] = rename[name]
        for i, name in enumerate(node.output):
            if name in rename:
                node.output[i] = rename[name]
    save_maybe_external(model, model_path)


def save_maybe_external(model: onnx.ModelProto, destination: Path) -> None:
    """Write ``destination`` plus ``<name>.data`` when initializers are large."""
    data_name = destination.name + ".data"
    sidecar = destination.with_name(data_name)
    if sidecar.exists():
        sidecar.unlink()
    onnx.save_model(
        model,
        str(destination),
        save_as_external_data=True,
        all_tensors_to_one_file=True,
        location=data_name,
        size_threshold=EXTERNAL_DATA_THRESHOLD,
    )
    onnx.checker.check_model(str(destination))


def sidecar_path(model_path: Path, location: str) -> Path:
    loc = Path(location)
    return loc if loc.is_absolute() else model_path.parent / loc


def external_locations(model_path: Path) -> list[str]:
    model = onnx.load(str(model_path), load_external_data=False)
    locations: list[str] = []
    for tensor in model.graph.initializer:
        if tensor.data_location == onnx.TensorProto.EXTERNAL and tensor.external_data:
            location = tensor.external_data[0].value
            if location not in locations:
                locations.append(location)
    return locations


def inline_if_under_limit(model_path: Path) -> bool:
    """Collapse a sidecar into the .onnx when the sum fits under 2 GiB.

    The Android backend loads graphs from byte arrays, which cannot resolve
    external data and cannot parse a protobuf over 2 GiB. Returns whether
    ``model_path`` is a single loadable file afterwards.
    """
    locations = external_locations(model_path)
    if not locations:
        return model_path.stat().st_size < TWO_GIB
    total = model_path.stat().st_size + sum(
        sidecar_path(model_path, loc).stat().st_size
        for loc in locations
        if sidecar_path(model_path, loc).is_file()
    )
    if total >= TWO_GIB - 32 * 1024 * 1024:
        return False
    loaded = onnx.load(str(model_path), load_external_data=True)
    try:
        onnx.save(loaded, str(model_path))
    except ValueError as error:
        if "2GiB" not in str(error) and "2GB" not in str(error):
            raise
        return False
    for loc in locations:
        sidecar = sidecar_path(model_path, loc)
        if sidecar.is_file():
            sidecar.unlink()
    onnx.checker.check_model(str(model_path))
    return True


def past_names(prefix: str) -> list[str]:
    return [name for layer in range(N_LAYERS) for name in (f"{prefix}_key_{layer}", f"{prefix}_value_{layer}")]


def export_encoder(model: WhisperForConditionalGeneration, destination: Path) -> None:
    wrapper = EncoderWrapper(model.model.encoder).eval()
    mel = torch.zeros((1, N_MELS, N_FRAMES), dtype=torch.float32)
    with torch.no_grad():
        program = torch.onnx.export(wrapper, (mel,), dynamo=True, opset_version=OPSET_VERSION)
    program.save(str(destination))
    rename_io(destination, ["mel"], ["encoder_out"])


def export_decoder(model: WhisperForConditionalGeneration, destination: Path) -> None:
    from torch.export import Dim

    wrapper = build_decoder_wrapper(model.model.decoder, model.proj_out).eval()
    tokens = torch.tensor([SOT], dtype=torch.long)
    encoder_out = torch.zeros((1, N_STATES, D_MODEL), dtype=torch.float32)
    # Non-empty example cache (P=2); the P dimension stays dynamic incl. 0.
    example_past = [
        torch.zeros((1, N_HEADS, 2, HEAD_DIM), dtype=torch.float32)
        for _ in range(N_LAYERS * 2)
    ]
    time = Dim("T", min=1, max=512)
    cache = Dim("P", min=0, max=512)
    dynamic_shapes: dict[str, dict[int, Dim] | None] = {
        "tokens": {1: time},
        "encoder_out": None,
        **{name: {2: cache} for name in past_names("past")},
    }
    with torch.no_grad():
        program = torch.onnx.export(
            wrapper,
            (tokens, encoder_out, *example_past),
            dynamic_shapes=dynamic_shapes,
            dynamo=True,
            opset_version=OPSET_VERSION,
        )
    program.save(str(destination))
    rename_io(
        destination,
        ["tokens", "encoder_out"] + past_names("past"),
        ["logits"] + past_names("present"),
    )


def assert_encoder_parity(model: WhisperForConditionalGeneration, onnx_path: Path) -> float:
    generator = torch.Generator().manual_seed(PARITY_SEED)
    mel = (torch.randn((1, N_MELS, N_FRAMES), generator=generator) * 0.5).to(torch.float32)
    with torch.no_grad():
        expected = model.model.encoder(mel).last_hidden_state.numpy()
    session = ort.InferenceSession(str(onnx_path), providers=["CPUExecutionProvider"])
    (actual,) = session.run(["encoder_out"], {"mel": mel.numpy()})
    if actual.shape != (1, N_STATES, D_MODEL):
        raise ExportError(f"encoder shape mismatch: {actual.shape}")
    error = float(np.max(np.abs(actual - expected)))
    print(f"encoder parity max error: {error:.3g} (tol {ENCODER_TOLERANCE:.0e})")
    if error > ENCODER_TOLERANCE:
        raise ExportError("encoder parity failed")
    return error


def assert_decoder_parity(model: WhisperForConditionalGeneration, onnx_path: Path) -> tuple[float, float]:
    session = ort.InferenceSession(str(onnx_path), providers=["CPUExecutionProvider"])
    decoder = model.model.decoder
    max_logits_error = 0.0
    max_state_error = 0.0
    for label, past_length in (("-warm-cache-P4", 4), ("first-step-P0", 0)):
        generator = torch.Generator().manual_seed(PARITY_SEED + past_length)
        tokens = torch.tensor([SOT], dtype=torch.long)
        encoder_out = torch.randn((1, N_STATES, D_MODEL), generator=generator) * 0.1
        past = tuple(
            (
                torch.randn((1, N_HEADS, past_length, HEAD_DIM), generator=generator) * 0.1,
                torch.randn((1, N_HEADS, past_length, HEAD_DIM), generator=generator) * 0.1,
            )
            for _ in range(N_LAYERS)
        )
        with torch.no_grad():
            out = decoder(
                input_ids=tokens, encoder_hidden_states=encoder_out,
                past_key_values=cache_from_pairs(past, encoder_out), use_cache=True,
            )
            expected_logits = model.proj_out(out.last_hidden_state).numpy()
            expected_present = [tensor.numpy() for tensor in present_tensors(out.past_key_values)]
        feeds: dict[str, np.ndarray] = {
            "tokens": tokens.numpy(),
            "encoder_out": encoder_out.numpy(),
        }
        for name, tensor in zip(past_names("past"), [t for layer in past for t in layer]):
            feeds[name] = tensor.numpy()
        outputs = session.run(["logits"] + past_names("present"), feeds)
        actual_logits, actual_present = outputs[0], outputs[1:]
        if actual_logits.shape != (1, len(SOT), VOCAB_SIZE):
            raise ExportError(f"decoder logits shape mismatch{label}: {actual_logits.shape}")
        logits_error = float(np.max(np.abs(actual_logits - expected_logits)))
        state_error = max(
            float(np.max(np.abs(a - e))) for a, e in zip(actual_present, expected_present)
        )
        expected_id = int(np.argmax(expected_logits[0, -1]))
        next_id = int(np.argmax(actual_logits[0, -1]))
        finite = bool(np.isfinite(actual_logits).all() and np.isfinite(np.stack(actual_present)).all())
        print(
            f"decoder parity{label} max errors: logits={logits_error:.3g}, state={state_error:.3g} "
            f"finite={finite} next_token={next_id} expected_token={expected_id}"
        )
        if not finite or next_id != expected_id:
            raise ExportError(
                f"decoder token mismatch{label}: ort={next_id} torch={expected_id} finite={finite}"
            )
        max_logits_error = max(max_logits_error, logits_error)
        max_state_error = max(max_state_error, state_error)
    if max_logits_error > DECODER_LOGITS_TOLERANCE:
        raise ExportError("decoder logits parity failed")
    if max_state_error > DECODER_STATE_TOLERANCE:
        raise ExportError("decoder state parity failed")
    return max_logits_error, max_state_error


def quantize_int8(source: Path, destination: Path) -> None:
    quantize_dynamic(
        str(source), str(destination),
        weight_type=QuantType.QInt8,
        use_external_data_format=True,
        extra_options={"MatMulConstBOnly": False},
    )


def retarget_external_data(source: Path, destination: Path) -> list[Path]:
    """Copy a graph to ``destination``, renaming its sidecar to ``<dest name>.data``."""
    locations = external_locations(source)
    if not locations:
        shutil.copyfile(source, destination)
        return [destination]
    if len(set(locations)) != 1:
        raise ExportError(f"{source.name} references multiple external files: {locations}")
    model = onnx.load(str(source), load_external_data=False)
    data_name = destination.name + ".data"
    for tensor in model.graph.initializer:
        if tensor.data_location != onnx.TensorProto.EXTERNAL:
            continue
        for entry in tensor.external_data:
            if entry.key == "location":
                entry.value = data_name
    if destination.exists():
        destination.unlink()
    onnx.save(model, str(destination))
    sidecar = destination.with_name(data_name)
    shutil.copyfile(sidecar_path(source, locations[0]), sidecar)
    return [destination, sidecar]


def smoke_published(encoder_path: Path, decoder_path: Path) -> int:
    """One encoder pass plus an empty-past decoder step on the files we ship."""
    generator = np.random.default_rng(PARITY_SEED)
    mel = (generator.standard_normal((1, N_MELS, N_FRAMES)) * 0.5).astype(np.float32)
    encoder = ort.InferenceSession(str(encoder_path), providers=["CPUExecutionProvider"])
    (encoder_out,) = encoder.run(["encoder_out"], {"mel": mel})
    if encoder_out.shape != (1, N_STATES, D_MODEL) or not np.isfinite(encoder_out).all():
        raise ExportError(f"published encoder smoke failed: shape={encoder_out.shape}")
    decoder = ort.InferenceSession(str(decoder_path), providers=["CPUExecutionProvider"])
    feeds: dict[str, np.ndarray] = {
        "tokens": np.array([SOT], dtype=np.int64),
        "encoder_out": encoder_out,
    }
    for name in past_names("past"):
        feeds[name] = np.zeros((1, N_HEADS, 0, HEAD_DIM), dtype=np.float32)
    logits = decoder.run(["logits"], feeds)[0]
    if logits.shape[0] != 1 or logits.shape[-1] != VOCAB_SIZE or not np.isfinite(logits).all():
        raise ExportError(f"published decoder smoke failed: shape={logits.shape}")
    next_id = int(np.argmax(logits[0, -1]))
    print(f"published smoke: finite=True next_token={next_id} encoder_shape={list(encoder_out.shape)}")
    return next_id


def main() -> int:
    args = parse_arguments()
    output_dir: Path = args.output_dir
    if output_dir.exists() and any(output_dir.iterdir()) and not args.overwrite:
        print(f"Refusing to write into non-empty {output_dir} without --overwrite")
        return 2
    output_dir.mkdir(parents=True, exist_ok=True)
    print(f"Loading {args.source} (fp32, CPU)…")
    model = WhisperForConditionalGeneration.from_pretrained(
        str(args.source), torch_dtype=torch.float32, low_cpu_mem_usage=True
    ).eval()
    model.set_attn_implementation("eager")
    print(f"attention implementation: {model.config._attn_implementation}")
    config = model.config
    if (config.d_model, config.decoder_layers, config.decoder_attention_heads, config.vocab_size) != (
        D_MODEL, N_LAYERS, N_HEADS, VOCAB_SIZE,
    ):
        raise ExportError(f"unexpected model config: {config.d_model}/{config.decoder_layers}/"
                          f"{config.decoder_attention_heads}/{config.vocab_size}")

    with tempfile.TemporaryDirectory(prefix="v2s-breeze-onnx-") as td:
        staged = Path(td)
        print("Exporting decoder…")
        export_decoder(model, staged / "decoder.onnx")
        logits_error, state_error = assert_decoder_parity(model, staged / "decoder.onnx")
        print("Exporting encoder…")
        export_encoder(model, staged / "encoder.onnx")
        encoder_error = assert_encoder_parity(model, staged / "encoder.onnx")

        int8_note = "fp32; quantization not run"
        canonical_encoder = staged / "encoder.onnx"
        canonical_decoder = staged / "decoder.onnx"
        if not args.skip_quantization:
            print("Quantizing to dynamic int8 (this takes a while)…")
            try:
                quantize_int8(staged / "encoder.onnx", staged / "encoder.int8.onnx")
                quantize_int8(staged / "decoder.onnx", staged / "decoder.int8.onnx")
            except (OSError, RuntimeError, ValueError) as error:
                print(f"quantization failed ({type(error).__name__}: {error}); shipping fp32")
            else:
                encoder_inlined = inline_if_under_limit(staged / "encoder.int8.onnx")
                decoder_inlined = inline_if_under_limit(staged / "decoder.int8.onnx")
                print(f"int8 single-file: encoder={encoder_inlined} decoder={decoder_inlined}")
                canonical_encoder = staged / "encoder.int8.onnx"
                canonical_decoder = staged / "decoder.int8.onnx"
                int8_note = (
                    "dynamic int8 inlined under 2GiB"
                    if encoder_inlined and decoder_inlined
                    else "dynamic int8 with external data sidecars"
                )

        files: dict[str, str] = {}
        for source, dest_name in (
            (canonical_encoder, "encoder.onnx"),
            (canonical_decoder, "decoder.onnx"),
        ):
            for written in retarget_external_data(source, output_dir / dest_name):
                files[written.name] = sha256_file(written)
                print(f"Wrote {written.name} ({written.stat().st_size / 1e9:.2f} GB)")
        smoke_published(output_dir / "encoder.onnx", output_dir / "decoder.onnx")

        manifest = {
            "source_repo": SOURCE_REPO,
            "source_revision": SOURCE_REVISION,
            "opset_version": OPSET_VERSION,
            "files": files,
            "io_contract": {
                "encoder": {"mel": [1, N_MELS, N_FRAMES], "encoder_out": [1, N_STATES, D_MODEL]},
                "decoder_inputs": ["tokens", "encoder_out"] + past_names("past"),
                "decoder_outputs": ["logits"] + past_names("present"),
            },
            "parity": {
                "seed": PARITY_SEED,
                "encoder_max_error": encoder_error,
                "decoder_logits_max_error": logits_error,
                "decoder_state_max_error": state_error,
            },
            "quantization": int8_note,
            "torch_version": torch.__version__,
            "onnxruntime_version": ort.__version__,
        }
        (output_dir / "weights_manifest.json").write_text(json.dumps(manifest, indent=2) + "\n")
    print(f"Done: {output_dir}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

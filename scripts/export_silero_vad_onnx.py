#!/usr/bin/env -S uv run
# /// script
# requires-python = ">=3.11,<3.13"
# dependencies = [
#   "numpy==1.26.4",
#   "onnx>=1.17,<1.20",
#   "onnxruntime>=1.20,<1.24",
#   "torch==2.7.0",
# ]
# ///
"""Export the pinned Silero VAD weights to ONNX for Android (ONNX Runtime).

Same provenance as scripts/convert_silero_vad_coreml.py: the pinned upstream
JIT artifact is downloaded, SHA-256 verified, re-expressed as primitive tensor
math, and parity-checked against the JIT on deterministic stateful frames
before export. The exported graph is then verified with ONNX Runtime itself,
so a broken conversion fails here instead of on device.

I/O contract (identical shapes to the Core ML build):
  inputs:  audio [1, 576] float32 (64 context + 512 chunk @16kHz),
           recurrent_state [2, 1, 128] float32
  outputs: probability [1, 1] float32, state_out [2, 1, 128] float32

Outputs (all written atomically):
  android/app/src/main/assets/silero_vad.onnx         the model (~2 MB)
  android/app/src/main/assets/silero_vad.onnx.sha256  its SHA-256
  android/app/src/main/assets/silero_vad_manifest.json provenance + parity errors
"""

from __future__ import annotations

import argparse
import hashlib
import http.client
import json
import shutil
import tempfile
import urllib.parse
from pathlib import Path
from typing import Mapping

import numpy as np
import onnx
import onnxruntime as ort
import torch
import torch.nn.functional as F
from torch import Tensor, nn

# Pin authority: scripts/convert_silero_vad_coreml.py pins this same artifact.
# Keep these two pins identical; both scripts verify the same SHA-256.
UPSTREAM_COMMIT = "806dcba3f0b5d95282d0889a074954a2f8c6397b"
UPSTREAM_RAW_PATH = "src/silero_vad/data/silero_vad.jit"
UPSTREAM_SOURCE_URL = (
    "https://raw.githubusercontent.com/snakers4/silero-vad/"
    f"{UPSTREAM_COMMIT}/{UPSTREAM_RAW_PATH}"
)
EXPECTED_SOURCE_SHA256 = (
    "e1122837f4154c511485fe0b9c64455f7b929c96fbb8d79fbdb336383ebd3720"
)

SAMPLE_RATE_HZ = 16_000
CHUNK_SAMPLES = 512
CONTEXT_SAMPLES = 64
AUDIO_SAMPLES = CONTEXT_SAMPLES + CHUNK_SAMPLES
STATE_SHAPE = (2, 1, 128)
PARITY_FRAMES = 16
PARITY_SEED = 806
PARITY_TOLERANCE = 1e-6
ONNX_PROBABILITY_TOLERANCE = 1e-5
ONNX_STATE_TOLERANCE = 1e-4
OPSET_VERSION = 18

REPOSITORY_ROOT = Path(__file__).resolve().parents[1]
DEFAULT_OUTPUT = (
    REPOSITORY_ROOT / "android/app/src/main/assets/silero_vad.onnx"
)

WEIGHT_SHAPES: Mapping[str, tuple[int, ...]] = {
    "_model.stft.forward_basis_buffer": (258, 1, 256),
    "_model.encoder.0.reparam_conv.weight": (128, 129, 3),
    "_model.encoder.0.reparam_conv.bias": (128,),
    "_model.encoder.1.reparam_conv.weight": (64, 128, 3),
    "_model.encoder.1.reparam_conv.bias": (64,),
    "_model.encoder.2.reparam_conv.weight": (64, 64, 3),
    "_model.encoder.2.reparam_conv.bias": (64,),
    "_model.encoder.3.reparam_conv.weight": (128, 64, 3),
    "_model.encoder.3.reparam_conv.bias": (128,),
    "_model.decoder.rnn.weight_ih": (512, 128),
    "_model.decoder.rnn.weight_hh": (512, 128),
    "_model.decoder.rnn.bias_ih": (512,),
    "_model.decoder.rnn.bias_hh": (512,),
    "_model.decoder.decoder.2.weight": (1, 128, 1),
    "_model.decoder.decoder.2.bias": (1,),
}


class ConversionError(RuntimeError):
    """An integrity, parity, or output-contract failure."""


class ExplicitSileroVAD(nn.Module):
    """The pinned 16 kHz Silero VAD expressed only as primitive tensor math."""

    def __init__(self, weights: Mapping[str, Tensor]) -> None:
        super().__init__()

        def keep(name: str) -> Tensor:
            return weights[name].detach().to(dtype=torch.float32, device="cpu").clone()

        self.register_buffer("stft_basis", keep("_model.stft.forward_basis_buffer"))
        self.register_buffer("encoder0_weight", keep("_model.encoder.0.reparam_conv.weight"))
        self.register_buffer("encoder0_bias", keep("_model.encoder.0.reparam_conv.bias"))
        self.register_buffer("encoder1_weight", keep("_model.encoder.1.reparam_conv.weight"))
        self.register_buffer("encoder1_bias", keep("_model.encoder.1.reparam_conv.bias"))
        self.register_buffer("encoder2_weight", keep("_model.encoder.2.reparam_conv.weight"))
        self.register_buffer("encoder2_bias", keep("_model.encoder.2.reparam_conv.bias"))
        self.register_buffer("encoder3_weight", keep("_model.encoder.3.reparam_conv.weight"))
        self.register_buffer("encoder3_bias", keep("_model.encoder.3.reparam_conv.bias"))
        self.register_buffer("lstm_weight_ih", keep("_model.decoder.rnn.weight_ih"))
        self.register_buffer("lstm_weight_hh", keep("_model.decoder.rnn.weight_hh"))
        self.register_buffer("lstm_bias_ih", keep("_model.decoder.rnn.bias_ih"))
        self.register_buffer("lstm_bias_hh", keep("_model.decoder.rnn.bias_hh"))
        self.register_buffer("decoder_weight", keep("_model.decoder.decoder.2.weight"))
        self.register_buffer("decoder_bias", keep("_model.decoder.decoder.2.bias"))

    def forward(self, audio: Tensor, recurrent_state: Tensor) -> tuple[Tensor, Tensor]:
        padded = F.pad(audio, (0, CONTEXT_SAMPLES), mode="reflect")
        spectrum = F.conv1d(padded.unsqueeze(1), self.stft_basis, stride=128, padding=0)
        real = spectrum[:, :129, :]
        imaginary = spectrum[:, 129:, :]
        encoded = torch.sqrt(real * real + imaginary * imaginary)

        encoded = F.relu(F.conv1d(encoded, self.encoder0_weight, self.encoder0_bias, stride=1, padding=1))
        encoded = F.relu(F.conv1d(encoded, self.encoder1_weight, self.encoder1_bias, stride=2, padding=1))
        encoded = F.relu(F.conv1d(encoded, self.encoder2_weight, self.encoder2_bias, stride=2, padding=1))
        encoded = F.relu(F.conv1d(encoded, self.encoder3_weight, self.encoder3_bias, stride=1, padding=1)).squeeze(-1)

        previous_hidden = recurrent_state[0]
        previous_cell = recurrent_state[1]
        gates = F.linear(encoded, self.lstm_weight_ih, self.lstm_bias_ih)
        gates = gates + F.linear(previous_hidden, self.lstm_weight_hh, self.lstm_bias_hh)
        input_gate = torch.sigmoid(gates[:, 0:128])
        forget_gate = torch.sigmoid(gates[:, 128:256])
        cell_gate = torch.tanh(gates[:, 256:384])
        output_gate = torch.sigmoid(gates[:, 384:512])
        cell = forget_gate * previous_cell + input_gate * cell_gate
        hidden = output_gate * torch.tanh(cell)

        logits = F.conv1d(F.relu(hidden).unsqueeze(-1), self.decoder_weight, self.decoder_bias)
        probability = torch.sigmoid(logits).squeeze(-1)
        state_out = torch.stack((hidden, cell), dim=0)
        return probability, state_out


def parse_arguments() -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description="Export the pinned 16 kHz Silero VAD JIT weights to float32 ONNX."
    )
    parser.add_argument("--source", help="Local path or HTTPS URL for the pinned JIT artifact.")
    parser.add_argument("--output", type=Path, default=DEFAULT_OUTPUT,
                        help=f"Destination .onnx (default: {DEFAULT_OUTPUT})")
    parser.add_argument("--overwrite", action="store_true",
                        help="Replace existing outputs after conversion succeeds.")
    return parser.parse_args()


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as source:
        for block in iter(lambda: source.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def download_https(location: str, destination: Path) -> None:
    parsed = urllib.parse.urlsplit(location)
    if (parsed.scheme != "https" or not parsed.hostname
            or parsed.username is not None or parsed.password is not None):
        raise ConversionError("source URL must be HTTPS without embedded credentials")
    try:
        port = parsed.port
    except ValueError as error:
        raise ConversionError(f"invalid HTTPS source port: {error}") from error
    request_target = urllib.parse.urlunsplit(("", "", parsed.path or "/", parsed.query, ""))
    connection = http.client.HTTPSConnection(parsed.hostname, port=port, timeout=60)
    maximum_bytes = 16 * 1024 * 1024
    try:
        connection.request("GET", request_target, headers={"User-Agent": "v2s-onnx-converter/1"})
        response = connection.getresponse()
        if response.status < 200 or response.status >= 300:
            raise ConversionError(f"HTTPS source returned {response.status} {response.reason}")
        total = 0
        with destination.open("wb") as output:
            while block := response.read(1024 * 1024):
                total += len(block)
                if total > maximum_bytes:
                    raise ConversionError(f"HTTPS source exceeds {maximum_bytes} bytes")
                output.write(block)
    except ConversionError:
        raise
    except (OSError, http.client.HTTPException) as error:
        raise ConversionError(f"failed to download {location}: {error}") from error
    finally:
        connection.close()


def materialize_source(source: str | None, temporary_directory: Path) -> tuple[Path, str]:
    location = source or UPSTREAM_SOURCE_URL
    if location.startswith("https://"):
        destination = temporary_directory / "silero_vad.jit"
        download_https(location, destination)
        return destination, location
    if "://" in location:
        raise ConversionError("--source must be a local path or an HTTPS URL")
    original_path = Path(location).expanduser().resolve()
    if not original_path.is_file():
        raise ConversionError(f"source does not exist or is not a file: {original_path}")
    snapshot = temporary_directory / "silero_vad-local.jit"
    try:
        shutil.copyfile(original_path, snapshot)
    except OSError as error:
        raise ConversionError(f"failed to snapshot local source {original_path}: {error}") from error
    return snapshot, str(original_path)


def load_weights(source_path: Path) -> tuple[torch.jit.ScriptModule, dict[str, Tensor]]:
    try:
        upstream = torch.jit.load(str(source_path), map_location="cpu").eval()
    except Exception as error:
        raise ConversionError(f"failed to load the verified JIT source: {error}") from error
    state_dict = upstream.state_dict()
    weights: dict[str, Tensor] = {}
    for name, expected_shape in WEIGHT_SHAPES.items():
        if name not in state_dict:
            raise ConversionError(f"verified source is missing weight {name}")
        tensor = state_dict[name]
        if tuple(tensor.shape) != expected_shape:
            raise ConversionError(f"weight {name} has shape {tuple(tensor.shape)}; expected {expected_shape}")
        if tensor.dtype != torch.float32:
            raise ConversionError(f"weight {name} has dtype {tensor.dtype}; expected torch.float32")
        weights[name] = tensor
    return upstream, weights


def deterministic_parity_frames() -> Tensor:
    generator = torch.Generator(device="cpu").manual_seed(PARITY_SEED)
    frames = torch.randn((PARITY_FRAMES, 1, CHUNK_SAMPLES), generator=generator, dtype=torch.float32) * 0.1
    frames[0].zero_()
    return frames


def assert_parity(upstream: torch.jit.ScriptModule, manual: ExplicitSileroVAD) -> None:
    frames = deterministic_parity_frames()
    upstream.reset_states()
    recurrent_state = torch.zeros(STATE_SHAPE, dtype=torch.float32)
    context = torch.zeros((1, CONTEXT_SAMPLES), dtype=torch.float32)
    max_probability_error = 0.0
    max_state_error = 0.0
    with torch.inference_mode():
        for frame_index, frame in enumerate(frames):
            expected_probability = upstream(frame, SAMPLE_RATE_HZ)
            actual_probability, recurrent_state = manual(torch.cat((context, frame), dim=1), recurrent_state)
            expected_state = upstream._state
            probability_error = float(torch.max(torch.abs(actual_probability - expected_probability)).item())
            state_error = float(torch.max(torch.abs(recurrent_state - expected_state)).item())
            if not np.isfinite(probability_error) or not np.isfinite(state_error):
                raise ConversionError(f"manual parity produced a non-finite result at frame {frame_index}")
            max_probability_error = max(max_probability_error, probability_error)
            max_state_error = max(max_state_error, state_error)
            context = frame[:, -CONTEXT_SAMPLES:]
    print(f"Torch parity max errors: probability={max_probability_error:.3g}, state={max_state_error:.3g} "
          f"({PARITY_FRAMES} deterministic stateful frames)")
    if max(max_probability_error, max_state_error) > PARITY_TOLERANCE:
        raise ConversionError("manual implementation parity failed")


def export_onnx(manual: ExplicitSileroVAD, destination: Path) -> None:
    manual.eval()
    example_audio = torch.zeros((1, AUDIO_SAMPLES), dtype=torch.float32)
    example_state = torch.zeros(STATE_SHAPE, dtype=torch.float32)
    torch.onnx.export(
        manual,
        (example_audio, example_state),
        str(destination),
        input_names=["audio", "recurrent_state"],
        output_names=["probability", "state_out"],
        dynamic_axes=None,
        opset_version=OPSET_VERSION,
        dynamo=False,
    )


def assert_onnx_parity(upstream: torch.jit.ScriptModule, model_path: Path) -> tuple[float, float]:
    model = onnx.load(str(model_path))
    onnx.checker.check_model(model)
    input_names = [i.name for i in model.graph.input]
    output_names = [o.name for o in model.graph.output]
    if input_names != ["audio", "recurrent_state"] or output_names != ["probability", "state_out"]:
        raise ConversionError(f"ONNX I/O contract mismatch: inputs={input_names} outputs={output_names}")

    session = ort.InferenceSession(str(model_path), providers=["CPUExecutionProvider"])
    frames = deterministic_parity_frames()
    upstream.reset_states()
    recurrent_state = np.zeros(STATE_SHAPE, dtype=np.float32)
    context = np.zeros((1, CONTEXT_SAMPLES), dtype=np.float32)
    max_probability_error = 0.0
    max_state_error = 0.0
    for frame_index, frame in enumerate(frames):
        with torch.inference_mode():
            expected_probability = upstream(frame, SAMPLE_RATE_HZ).detach().cpu().numpy()
            expected_state = upstream._state.detach().cpu().numpy()
        frame_array = frame.detach().cpu().numpy()
        audio = np.concatenate((context, frame_array), axis=1).astype(np.float32)
        try:
            actual_probability, actual_state = session.run(
                ["probability", "state_out"],
                {"audio": audio, "recurrent_state": recurrent_state.astype(np.float32)},
            )
        except Exception as error:
            raise ConversionError(f"ONNX parity inference failed at frame {frame_index}: {error}") from error
        if actual_probability.shape != (1, 1) or actual_state.shape != STATE_SHAPE:
            raise ConversionError(f"ONNX parity shape mismatch at frame {frame_index}: "
                                  f"probability={actual_probability.shape}, state={actual_state.shape}")
        if not np.all(np.isfinite(actual_probability)) or not np.all(np.isfinite(actual_state)):
            raise ConversionError(f"ONNX parity produced a non-finite result at frame {frame_index}")
        probability_error = float(np.max(np.abs(actual_probability - expected_probability)))
        state_error = float(np.max(np.abs(actual_state - expected_state)))
        max_probability_error = max(max_probability_error, probability_error)
        max_state_error = max(max_state_error, state_error)
        recurrent_state = np.asarray(actual_state, dtype=np.float32)
        context = frame_array[:, -CONTEXT_SAMPLES:]
    print(f"ONNX parity max errors: probability={max_probability_error:.3g}, state={max_state_error:.3g} "
          f"({PARITY_FRAMES} deterministic stateful frames)")
    if max_probability_error > ONNX_PROBABILITY_TOLERANCE:
        raise ConversionError("ONNX probability parity failed")
    if max_state_error > ONNX_STATE_TOLERANCE:
        raise ConversionError("ONNX state parity failed")
    return max_probability_error, max_state_error


def write_text_atomically(destination: Path, content: str) -> None:
    destination.parent.mkdir(parents=True, exist_ok=True)
    tmp = destination.with_name(destination.name + f".tmp-{hashlib.sha256(content.encode()).hexdigest()[:8]}")
    tmp.write_text(content)
    tmp.replace(destination)


def main() -> int:
    args = parse_arguments()
    output: Path = args.output
    if output.exists() and not args.overwrite:
        print(f"Refusing to overwrite existing {output} without --overwrite")
        return 2
    with tempfile.TemporaryDirectory(prefix="v2s-silero-onnx-") as td:
        temporary_directory = Path(td)
        source_path, location = materialize_source(args.source, temporary_directory)
        actual_sha256 = sha256_file(source_path)
        if actual_sha256 != EXPECTED_SOURCE_SHA256:
            raise ConversionError(f"source SHA-256 mismatch for {location}:\n"
                                  f"  expected: {EXPECTED_SOURCE_SHA256}\n  actual:   {actual_sha256}")
        print(f"Verified JIT source ({actual_sha256[:12]}…) from {location}")
        upstream, weights = load_weights(source_path)
        manual = ExplicitSileroVAD(weights)
        assert_parity(upstream, manual)
        staged = temporary_directory / "silero_vad.onnx"
        export_onnx(manual, staged)
        max_probability_error, max_state_error = assert_onnx_parity(upstream, staged)
        model_sha256 = sha256_file(staged)
        output.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(staged, output)
        write_text_atomically(output.with_name(output.name + ".sha256"), model_sha256 + "\n")
        manifest = {
            "source_url": UPSTREAM_SOURCE_URL,
            "source_commit": UPSTREAM_COMMIT,
            "source_sha256": actual_sha256,
            "model_sha256": model_sha256,
            "opset_version": OPSET_VERSION,
            "inputs": {"audio": [1, AUDIO_SAMPLES], "recurrent_state": list(STATE_SHAPE)},
            "outputs": {"probability": [1, 1], "state_out": list(STATE_SHAPE)},
            "parity": {
                "frames": PARITY_FRAMES,
                "seed": PARITY_SEED,
                "max_probability_error": max_probability_error,
                "max_state_error": max_state_error,
            },
        }
        write_text_atomically(output.with_name("silero_vad_manifest.json"), json.dumps(manifest, indent=2) + "\n")
    print(f"Wrote {output} (+ .sha256, _manifest.json)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

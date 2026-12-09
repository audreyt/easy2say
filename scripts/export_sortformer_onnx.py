#!/usr/bin/env python3

from __future__ import annotations

import argparse
import hashlib
import json
from pathlib import Path

import onnx
import torch
from nemo.collections.asr.models import SortformerEncLabelModel

SOURCE_REPO = "nvidia/diar_streaming_sortformer_4spk-v2.1"
SOURCE_REVISION = "cd03eee90fbec18297ac31b8c21546e596b7f71c"
CHECK_TOLERANCE = 1e-2
OPSET_VERSION = 18


class ExportError(RuntimeError):
    pass


def parse_arguments() -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="Export streaming Sortformer v2.1 to ONNX.")
    parser.add_argument("--source", type=Path, required=True, help="Local .nemo checkpoint.")
    parser.add_argument("--output-dir", type=Path, required=True)
    parser.add_argument("--overwrite", action="store_true")
    return parser.parse_args()


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as source:
        for block in iter(lambda: source.read(64 * 1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def tensor_shape(value: onnx.ValueInfoProto) -> list[int | str]:
    dims: list[int | str] = []
    for dim in value.type.tensor_type.shape.dim:
        if dim.HasField("dim_value"):
            dims.append(dim.dim_value)
        else:
            dims.append(dim.dim_param)
    return dims


def main() -> int:
    args = parse_arguments()
    output_dir: Path = args.output_dir
    if output_dir.exists() and any(output_dir.iterdir()) and not args.overwrite:
        print(f"Refusing to write into non-empty {output_dir} without --overwrite")
        return 2
    output_dir.mkdir(parents=True, exist_ok=True)
    destination = output_dir / "sortformer.onnx"
    print(f"Loading {args.source}…")
    model = SortformerEncLabelModel.restore_from(str(args.source), map_location="cpu")
    model.eval()
    features = int(model.cfg.preprocessor.features)
    chunk, chunk_lengths, spkcache, spkcache_lengths, fifo, fifo_lengths = model.streaming_input_examples()
    if chunk.shape[-1] != features:
        print(f"streaming example features {chunk.shape[-1]} -> {features}")
        chunk = torch.randn(
            chunk.shape[0], chunk.shape[1], features, device=chunk.device, dtype=chunk.dtype,
        )
    example = (chunk, chunk_lengths, spkcache, spkcache_lengths, fifo, fifo_lengths)
    print(f"example chunk={tuple(chunk.shape)} cache={tuple(spkcache.shape)}")
    print(f"Exporting streaming graph to {destination} (check_trace tol {CHECK_TOLERANCE})…")
    model.export(
        str(destination),
        input_example=example,
        check_trace=True,
        check_tolerance=CHECK_TOLERANCE,
        onnx_opset_version=OPSET_VERSION,
        verbose=False,
    )
    if not destination.is_file() or destination.stat().st_size == 0:
        raise ExportError(f"export did not write {destination}")
    graph = onnx.load(str(destination), load_external_data=False)
    io_contract = {
        "inputs": [{"name": item.name, "shape": tensor_shape(item)} for item in graph.graph.input],
        "outputs": [{"name": item.name, "shape": tensor_shape(item)} for item in graph.graph.output],
    }
    print("inputs", json.dumps(io_contract["inputs"]))
    print("outputs", json.dumps(io_contract["outputs"]))
    files = {destination.name: sha256_file(destination)}
    for sidecar in output_dir.glob("sortformer.onnx*"):
        if sidecar.name not in files and sidecar.is_file():
            files[sidecar.name] = sha256_file(sidecar)
    manifest = {
        "source_repo": SOURCE_REPO,
        "source_revision": SOURCE_REVISION,
        "source_file": args.source.name,
        "opset_version": OPSET_VERSION,
        "check_trace_tolerance": CHECK_TOLERANCE,
        "files": files,
        "io_contract": io_contract,
    }
    (output_dir / "diarization_manifest.json").write_text(json.dumps(manifest, indent=2) + "\n")
    print(f"Done: {output_dir}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

"""Convert only Idiap's EdgeFace-XS-GAMMA-06 checkpoint. No network or images."""

import argparse
import hashlib
import io
from pathlib import Path

import cv2
import numpy as np
import onnx
import timm
import torch
from torch import nn

SOURCE_SHA256 = "5ae7504cd9aee0a5d52c2115fd2eb66b0985dd1730f40134b5854e0cb658ce16"
INPUT = (1, 3, 112, 112)


def load(checkpoint):
    if hashlib.sha256(checkpoint).hexdigest() != SOURCE_SHA256:
        raise ValueError("Expected Idiap EdgeFace-XS-GAMMA-06. SHA-256 mismatch.")
    weights = torch.load(io.BytesIO(checkpoint), map_location="cpu", weights_only=True)
    model = timm.create_model("edgenext_x_small", pretrained=False, num_classes=512)
    # The checkpoint names both factors of each projection. Retain those layers
    # instead of multiplying their weights and introducing extra rounding.
    state = {k.removeprefix("model."): v for k, v in weights.items()}
    for name, layer in list(model.named_modules()):
        key = f"{name}.linear1.weight"
        if key not in state:
            continue
        rank = state[key].shape[0]
        layers = nn.Sequential()
        layers.add_module("linear1", nn.Linear(layer.in_features, rank, bias=False))
        layers.add_module(
            "linear2", nn.Linear(rank, layer.out_features, bias=layer.bias is not None)
        )
        parent, attr = name.rsplit(".", 1)
        setattr(model.get_submodule(parent), attr, layers)
    model.load_state_dict(state, strict=True)
    return model.eval()


def export(model, example):
    # This positional encoding depends solely on the fixed spatial grid.
    # OpenCV 4.12 cannot evaluate its constant-input CumSum during import.
    pos = model.stages[1].blocks[-1].pos_embd
    fixed = pos((1, 14, 14))
    pos.forward = lambda shape: fixed
    buffer = io.BytesIO()
    torch.onnx.export(
        model,
        example,
        buffer,
        opset_version=17,
        dynamo=False,
        input_names=["rgb"],
        output_names=["embedding"],
    )
    graph = onnx.load_model_from_string(buffer.getvalue())
    # Div already broadcasts the trailing size-1 dimension. Explicit Expand
    # makes OpenCV fuse the XCA vector norms as one norm over the entire tensor.
    nodes = graph.graph.node
    expands = {
        n.output[0]: n.input[0]
        for n in nodes
        if n.op_type == "Expand" and "/xca/" in n.name
    }
    if len(expands) != 6:
        raise ValueError("Unexpected XCA graph. Check pinned package versions.")
    for n in list(nodes):
        if n.op_type in ("Shape", "Expand") and "/xca/" in n.name:
            nodes.remove(n)
        elif n.op_type == "Div" and n.input[1] in expands:
            n.input[1] = expands[n.input[1]]
    onnx.checker.check_model(graph, full_check=True)
    return graph.SerializeToString(deterministic=True)


def verify(payload, examples, references):
    net = cv2.dnn.readNetFromONNX(np.frombuffer(payload, dtype=np.uint8))
    net.setPreferableBackend(cv2.dnn.DNN_BACKEND_OPENCV)
    net.setPreferableTarget(cv2.dnn.DNN_TARGET_CPU)
    for name, sample in examples.items():
        net.setInput(sample.numpy())
        actual = net.forward()
        expected = references[name]
        if actual.shape != (1, 512) or not np.isfinite(actual).all():
            raise ValueError("Invalid embedding.")
        cosine = np.sum(actual * expected) / (
            np.linalg.norm(actual) * np.linalg.norm(expected)
        )
        error = np.max(np.abs(actual - expected))
        print(f"{name}  max_abs={error:.8g}  cosine={cosine:.8f}")
        if not (error < 1e-4 and cosine > 0.99999):
            raise ValueError("OpenCV output diverges from the original PyTorch model.")


@torch.no_grad()
def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("checkpoint", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    if args.output.suffix != ".onnx":
        parser.error("Specify a new .onnx file.")
    torch.set_num_threads(1)
    cv2.setNumThreads(1)
    torch.manual_seed(11)
    model = load(args.checkpoint.read_bytes())
    examples = {
        "black": torch.full(INPUT, -1.0),
        "gradient": torch.linspace(-1, 1, np.prod(INPUT).item()).reshape(INPUT),
        "dark": torch.rand(INPUT) * 0.25 - 1,
        "noise": torch.rand(INPUT) * 2 - 1,
    }
    references = {k: model(x).numpy() for k, x in examples.items()}
    payload = export(model, examples["noise"])
    verify(payload, examples, references)
    print("SHA-256", hashlib.sha256(payload).hexdigest())
    with args.output.open("xb") as out:
        out.write(payload)


if __name__ == "__main__":
    main()

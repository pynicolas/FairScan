
#!/usr/bin/env python3
"""Download FairScan segmentation model and export it to INT8-weight ONNX."""

from pathlib import Path
from urllib.request import urlretrieve

import numpy as np
import onnx
import segmentation_models_pytorch as smp
import torch
from onnx import helper, numpy_helper


MODEL_URL = (
    "https://github.com/pynicolas/fairscan-segmentation-model/releases/download/v1.2.0/fairscan-segmentation-model.pt"
)

SCRIPT_DIR = Path(__file__).resolve().parent
ONNX_DIR = SCRIPT_DIR / "onnx"
PT_PATH = ONNX_DIR / "fairscan-segmentation-model.pt"
ONNX_PATH = ONNX_DIR / "fairscan-segmentation-model.onnx"


def download_model():
    ONNX_DIR.mkdir(parents=True, exist_ok=True)

    if not PT_PATH.exists():
        print(f"Downloading model from {MODEL_URL}")
        urlretrieve(MODEL_URL, PT_PATH)
    else:
        print(f"Using existing model: {PT_PATH}")


def export_onnx():
    model = smp.DeepLabV3Plus(
        "mobilenet_v2",
        encoder_weights=None,
        in_channels=3,
        classes=1,
    )
    model.load_state_dict(torch.load(PT_PATH, map_location="cpu", weights_only=True))
    model.eval()

    print("Exporting ONNX model...")
    torch.onnx.export(
        model,
        torch.randn(1, 3, 256, 256),
        ONNX_PATH,
        opset_version=13,
        dynamo=False,
        input_names=["image"],
        output_names=["logits"],
    )


def quantize_weights():
    """Quantize convolution weights to INT8, keeping activations in float32."""

    model = onnx.load(ONNX_PATH)
    graph = model.graph

    weight_names = {
        node.input[1]
        for node in graph.node
        if node.op_type in ("Conv", "ConvTranspose")
    }

    dequantize_nodes = []

    for tensor in list(graph.initializer):
        if tensor.name not in weight_names:
            continue

        weights = numpy_helper.to_array(tensor)

        # One scale per output channel.
        scale = np.abs(weights).reshape(weights.shape[0], -1).max(axis=1) / 127
        scale[scale == 0] = 1

        quantized = np.round(
            weights / scale.reshape(-1, *([1] * (weights.ndim - 1)))
        ).astype(np.int8)

        names = [ tensor.name + suffix for suffix in ("_q", "_scale", "_zero") ]
        values = [
            quantized,
            scale.astype(np.float32),
            np.zeros(len(scale), dtype=np.int8),
        ]

        graph.initializer.remove(tensor)
        graph.initializer.extend(
            numpy_helper.from_array(value, name)
            for value, name in zip(values, names)
        )

        dequantize_nodes.append(
            helper.make_node(
                "DequantizeLinear",
                names,
                [tensor.name],
                axis=0,
            )
        )

    # Insert DequantizeLinear nodes before the original graph.
    nodes = list(graph.node)
    del graph.node[:]
    graph.node.extend(dequantize_nodes + nodes)

    onnx.checker.check_model(model)
    onnx.save(model, ONNX_PATH)

    print(f"ONNX model saved to {ONNX_PATH}")


def main():
    download_model()
    export_onnx()
    quantize_weights()


if __name__ == "__main__":
    main()

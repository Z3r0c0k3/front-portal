"""Prepare a local SCRFD KPS ONNX for DoorWatch's 640px OpenCV detector.

Run in this directory with an authorized, self-contained model:
uv run --no-project --python 3.12 --with "opencv-python-headless==4.12.0.88" --with "onnx==1.17.0" --with "onnxruntime==1.22.1" --with "numpy==2.2.6" python -X utf8 prepare_scrfd.py INPUT.onnx OUTPUT.onnx --confirm-rights

Output format reference: https://github.com/deepinsight/insightface/blob/master/python-package/insightface/model_zoo/scrfd.py
Review the specific weights' terms before use. The upstream project distinguishes
its code license from the terms for pretrained weights. No weights are downloaded.
"""

import argparse
import hashlib
import io
import os
from pathlib import Path

INPUT = (1, 3, 640, 640)
HEADS = {(rows, cols) for rows in (12800, 3200, 800) for cols in (1, 4, 10)}
RIGHTS = (
    "직접 확보한 모델의 출처와 사용·변환 권한을 먼저 확인하세요. "
    "InsightFace 제공 가중치는 비상업 연구 전용이며 코드와 적용 조건이 다릅니다. "
    "https://github.com/deepinsight/insightface#license"
)


def local_path(name):
    if name.replace("\\", "/").startswith("//") or "://" in name:
        raise ValueError("파일은 로컬 디스크에 있어야 합니다.")
    path = Path(name)
    if path.suffix.lower() != ".onnx":
        raise ValueError("입력과 출력에는 .onnx 파일을 지정하세요.")
    return path


def check_embedded(message, onnx):
    """Reject external tensor references, including those in nested subgraphs."""
    if isinstance(message, onnx.TensorProto):
        if message.external_data or message.data_location == onnx.TensorProto.EXTERNAL:
            raise ValueError("외부 가중치를 참조하는 모델은 지원하지 않습니다.")
        return
    for field, value in message.ListFields():
        if field.message_type is not None:
            if hasattr(value, "ListFields"):
                check_embedded(value, onnx)
            else:
                for child in value:
                    check_embedded(child, onnx)


def fix_input(model, onnx):
    graph = model.graph
    if len(graph.input) != 1 or len(graph.output) != len(HEADS):
        raise ValueError("입력 1개와 출력 9개가 있는 SCRFD KPS 모델을 지정하세요.")
    tensor = graph.input[0].type.tensor_type
    dims = tensor.shape.dim
    if tensor.elem_type != onnx.TensorProto.FLOAT or len(dims) != len(INPUT):
        raise ValueError("float32 NCHW 입력이 필요합니다.")
    for dim, size in zip(dims, INPUT):
        if dim.HasField("dim_value") and dim.dim_value != size:
            raise ValueError("기존 고정 입력 크기가 1×3×640×640과 호환되지 않습니다.")
    for dim, size in zip(dims, INPUT):
        dim.dim_value = size


def by_shape(outputs, np):
    result = {}
    for array in outputs:
        # A flat element count cannot distinguish 12800 scores from 3200 boxes.
        if not 2 <= array.ndim <= 4 or any(n != 1 for n in array.shape[:-2]):
            raise ValueError("출력 배치 또는 차원이 올바르지 않습니다.")
        rows, cols = array.shape[-2:]
        shape = (cols, 1) if rows == 1 else (rows, cols)
        if shape not in HEADS or shape in result:
            raise ValueError("SCRFD 출력 크기가 중복되거나 호환되지 않습니다.")
        if array.dtype != np.float32 or not np.isfinite(array).all():
            raise ValueError("모든 출력은 유한한 float32 값이어야 합니다.")
        if shape[1] == 1 and (array.min() < 0 or array.max() > 1):
            raise ValueError("검출 점수가 0~1 범위를 벗어났습니다.")
        result[shape] = array.reshape(shape)
    if result.keys() != HEADS:
        raise ValueError("점수, 얼굴 영역 또는 랜드마크 출력이 누락되었습니다.")
    return result


def compare(reference, candidate, np):
    expected = by_shape(reference, np)
    actual = by_shape(candidate, np)
    peak = 0.0
    for shape, values in expected.items():
        if not np.allclose(actual[shape], values, rtol=1e-4, atol=1e-4):
            raise ValueError(f"원본과 변환본의 {shape} 출력이 일치하지 않습니다.")
        peak = max(peak, float(np.abs(actual[shape] - values).max()))
    return peak


def convert(source):
    import cv2
    import numpy as np
    import onnx
    import onnxruntime as ort

    if cv2.__version__ != "4.12.0":
        raise ValueError("Android와 같은 OpenCV 4.12.0으로 검사하세요.")
    model = onnx.load(io.BytesIO(source), load_external_data=False)
    check_embedded(model, onnx)
    fix_input(model, onnx)
    onnx.checker.check_model(model)
    fixed = model.SerializeToString()

    # Exercise the original graph and the exact bytes to be written, using the
    # same deterministic, nonuniform RGB tensor and SCRFD normalization.
    tensor = np.random.default_rng(42).integers(0, 256, size=INPUT, dtype=np.uint8)
    tensor = (tensor.astype(np.float32) - 127.5) / 128.0
    original = ort.InferenceSession(source, providers=["CPUExecutionProvider"])
    reference = original.run(None, {model.graph.input[0].name: tensor})
    net = cv2.dnn.readNetFromONNX(np.frombuffer(fixed, dtype=np.uint8))
    net.setPreferableBackend(cv2.dnn.DNN_BACKEND_OPENCV)
    net.setPreferableTarget(cv2.dnn.DNN_TARGET_CPU)
    net.setInput(tensor)
    candidate = net.forward(net.getUnconnectedOutLayersNames())
    return fixed, compare(reference, candidate, np)


def main(argv=None):
    parser = argparse.ArgumentParser(
        description="로컬 SCRFD KPS 입력을 1×3×640×640으로 고정하고 원본과 비교합니다.",
        epilog=RIGHTS,
    )
    parser.add_argument("source", metavar="INPUT.onnx")
    parser.add_argument("target", metavar="OUTPUT.onnx")
    parser.add_argument(
        "--confirm-rights", action="store_true", required=True,
        help="이 모델의 출처와 사용·변환 권한을 확인했습니다.",
    )
    args = parser.parse_args(argv)
    print(RIGHTS)
    try:
        source, target = local_path(args.source), local_path(args.target)
        if not source.is_file():
            raise ValueError("원본 ONNX 파일을 확인하세요.")
        if os.path.lexists(target):
            raise ValueError("기존 파일을 덮어쓰지 않습니다. 새 출력 경로를 선택하세요.")
        data = source.read_bytes()
        fixed, peak = convert(data)
        # Exclusive creation also protects against a competing writer during inference.
        with target.open("xb") as stream:
            stream.write(fixed)
    except ImportError:
        parser.error("필수 패키지를 확인하세요. 파일 상단의 uv 명령으로 실행할 수 있습니다.")
    except ValueError as exc:
        parser.error(str(exc))
    except OSError:
        parser.error("입력 파일, 출력 폴더 권한과 기존 파일 유무를 확인하세요.")
    except Exception as exc:
        parser.error(f"모델 검사에 실패했습니다. 오류 유형 {type(exc).__name__}")
    print(f"합성 입력에서 출력 9개 일치 · 최대 절대 오차 {peak:.6g}")
    print("원본 SHA-256", hashlib.sha256(data).hexdigest())
    print("변환본 SHA-256", hashlib.sha256(fixed).hexdigest())


if __name__ == "__main__":
    main()

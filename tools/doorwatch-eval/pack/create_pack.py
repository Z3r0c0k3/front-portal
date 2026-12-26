"""Wrap supplied local ONNX weights in the DoorWatch v1 format without loading them."""

import argparse
import hashlib
import io
import json
import zipfile
from pathlib import Path

MODEL_LIMIT = 16 * 1024 * 1024
NOTICE_LIMIT = 16 * 1024
SCRFD = ("scrfd-500m-kps", "scrfd-2.5g-kps")
EDGE_NOTICE = """EdgeFace-XS-GAMMA 0.6
© 2024 Anjith George, Christophe Ecabert, Hatef Otroshi Shahreza,
Ketan Kotwal, Sébastien Marcel
Idiap Research Institute, Martigny, Switzerland
https://huggingface.co/Idiap/EdgeFace-XS-GAMMA
https://gitlab.idiap.ch/bob/bob.paper.tbiom2023_edgeface/-/blob/master/LICENSE

CC BY-NC-SA 4.0
https://creativecommons.org/licenses/by-nc-sa/4.0/
원본 가중치를 ONNX 형식으로 변환한 파일입니다. 저장소의 변환기는 112×112 입력의
위치 인코딩을 미리 계산하고 XCA 정규화에서 중복된 Expand를 제거합니다.
포장 과정에서는 모델을 수정하지 않았습니다.
비영리 목적으로만 사용하세요. 공유할 때는 저작자, 출처, 라이선스와 변경 사항을
표시하고, 변환본에도 같은 라이선스를 적용하세요.
"""
SCRFD_NOTICE = """
SCRFD · InsightFace
https://github.com/deepinsight/insightface#license
InsightFace의 공개 사전 학습 가중치는 비영리 연구용으로 제한됩니다.
코드의 MIT 라이선스가 가중치 사용 권한까지 부여하지는 않습니다.
아래 고지문에서 사용한 가중치의 출처와 별도 허가 조건을 확인하세요.
"""


def local_path(value):
    if "://" in value or value.startswith(("//", "\\\\")):
        raise argparse.ArgumentTypeError("로컬 파일 경로를 입력하세요.")
    return Path(value)


def threshold(value):
    number = float(value)
    if not 0.01 <= number <= 0.99:
        raise argparse.ArgumentTypeError("0.01 이상 0.99 이하의 값을 입력하세요.")
    return number


def read_file(path, limit):
    if not path.is_file():
        raise ValueError("입력 파일을 찾을 수 없습니다. 로컬 경로를 확인하세요.")
    with path.open("rb") as source:
        data = source.read(limit + 1)
    if not 0 < len(data) <= limit:
        raise ValueError(f"입력 파일은 1~{limit}바이트여야 합니다.")
    return data


def model(path):
    if path.suffix.lower() != ".onnx":
        raise ValueError("모델은 단일 .onnx 파일로 입력하세요.")
    data = read_file(path, MODEL_LIMIT)
    if data.startswith(b"version https://git-lfs.github.com/spec/"):
        raise ValueError("Git LFS 포인터에는 모델이 없습니다. 실제 ONNX 파일을 지정하세요.")
    return data


def notice(args):
    text = EDGE_NOTICE
    if args.detector in SCRFD:
        text += SCRFD_NOTICE
    if args.notice is not None:
        try:
            extra = read_file(args.notice, NOTICE_LIMIT).decode("utf-8-sig")
        except UnicodeDecodeError:
            raise ValueError("고지문은 UTF-8 텍스트여야 합니다.") from None
        if not extra.strip() or "\x00" in extra:
            raise ValueError("유효한 출처와 이용 조건이 담긴 고지문을 입력하세요.")
        text += "\n추가 고지문\n" + extra
    data = text.encode("utf-8")
    if len(data) > NOTICE_LIMIT:
        raise ValueError("기본 문구를 포함한 고지문 전체가 16 KiB를 초과합니다.")
    return data


def build(args):
    if not args.noncommercial:
        raise ValueError("비영리 이용 조건을 확인한 뒤 --noncommercial을 지정하세요.")
    if args.output.suffix.lower() != ".dwmodel":
        raise ValueError("출력 파일 이름은 .dwmodel로 끝나야 합니다.")
    if args.detector in SCRFD:
        if not (args.scrfd and args.notice and args.scrfd_rights and args.confidence is not None):
            raise ValueError("SCRFD에는 --scrfd, --confidence, --notice, --scrfd-rights가 모두 필요합니다.")
    elif args.scrfd or args.scrfd_rights or args.confidence is not None:
        raise ValueError("YuNet은 앱의 검출기와 고정 신뢰도 0.8을 사용합니다. SCRFD 옵션을 빼세요.")

    attribution = notice(args)
    weights = {"edgeface-xs.onnx": model(args.edgeface)}
    manifest = {
        "format": 1,
        "detector": args.detector,
        "recognizer": "edgeface-xs-0.6",
        "cosine": args.cosine,
        "confidence": 0.8 if args.detector == "yunet" else args.confidence,
        "edgeface_sha256": hashlib.sha256(weights["edgeface-xs.onnx"]).hexdigest(),
    }
    if args.scrfd:
        weights["scrfd.onnx"] = model(args.scrfd)
        manifest["scrfd_sha256"] = hashlib.sha256(weights["scrfd.onnx"]).hexdigest()

    # Fixed, flat names and timestamps keep the digest reproducible and omit PC metadata.
    files = {
        "manifest.json": json.dumps(manifest, allow_nan=False).encode("utf-8"),
        **weights,
        "NOTICE.txt": attribution,
    }
    output = io.BytesIO()
    with zipfile.ZipFile(output, "w", allowZip64=False) as archive:
        for name, data in files.items():
            entry = zipfile.ZipInfo(name)
            entry.create_system = 3
            archive.writestr(entry, data)
    return output.getvalue()


def main(argv=None):
    parser = argparse.ArgumentParser(
        description="로컬 ONNX 파일을 DoorWatch 모델 팩으로 만듭니다.", allow_abbrev=False
    )
    parser.add_argument("--edgeface", type=local_path, required=True, help="EdgeFace-XS 0.6 ONNX 파일")
    parser.add_argument("--cosine", type=threshold, required=True, help="본인 확인 코사인 임계값")
    parser.add_argument("--noncommercial", action="store_true", required=True,
                        help="CC BY-NC-SA 4.0 및 비영리 이용 확인")
    parser.add_argument("--detector", choices=("yunet", *SCRFD), default="yunet")
    parser.add_argument("--scrfd", type=local_path, help="SCRFD KPS ONNX 파일")
    parser.add_argument("--confidence", type=threshold, help="SCRFD 검출 신뢰도 임계값")
    parser.add_argument("--notice", type=local_path, help="추가 UTF-8 고지문 파일 (SCRFD 필수)")
    parser.add_argument("--scrfd-rights", action="store_true", help="실제 목적에 맞는 SCRFD 가중치 사용 권한 확인")
    parser.add_argument("--output", type=local_path, required=True, help="새 .dwmodel 파일 경로")
    args = parser.parse_args(argv)
    try:
        data = build(args)
        with args.output.open("xb") as output:
            output.write(data)
    except FileExistsError:
        parser.error("출력 경로가 이미 사용 중입니다. 새 파일 이름을 지정하세요.")
    except OSError:
        parser.error("로컬 파일을 읽거나 쓸 수 없습니다. 경로와 저장 공간을 확인하세요.")
    except ValueError as error:
        parser.error(str(error))
    print("SHA-256 ", hashlib.sha256(data).hexdigest())


if __name__ == "__main__":
    main()

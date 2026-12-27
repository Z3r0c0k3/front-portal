"""Calibrate thresholds and score independent sessions from local CSV data only."""

import argparse
import csv
import math
import re
from collections import defaultdict
from itertools import groupby

HEADER = ["task", "model", "split", "subject", "session", "trial", "label", "score"]
LABELS = {"verify": ("genuine", "impostor"), "detect": ("face", "background")}
ID = re.compile(r"[A-Za-z0-9][A-Za-z0-9_.-]{0,47}")


def load(stream):
    reader = csv.reader(stream, strict=True)
    if next(reader, None) != HEADER:
        raise ValueError("CSV 헤더를 확인하세요.")
    sessions, truth = {}, {}
    scores = defaultdict(dict)
    for row in reader:
        error = ValueError(f"CSV {reader.line_num}행의 형식이나 범위를 확인하세요.")
        if len(row) != len(HEADER):
            raise error
        task, model, split, subject, session, trial, label, raw = row
        if (
            task not in LABELS
            or label not in LABELS[task]
            or split not in ("cal", "test")
            or not all(ID.fullmatch(s) for s in (model, subject, session, trial))
        ):
            raise error
        if sessions.setdefault(session, split) != split:
            raise ValueError(
                f"CSV {reader.line_num}행에서 보정과 평가 세션이 겹칩니다."
            )
        if task == "detect" and raw == "none":
            score = -math.inf  # No box returned, even at threshold zero.
        else:
            try:
                score = float(raw)
            except ValueError:
                raise error from None
            if not (-1 if task == "verify" else 0) <= score <= 1:
                raise error
        key = (session, trial)
        group = scores[task, model]
        if key in group or truth.setdefault((task, key), (subject, label)) != (
            subject,
            label,
        ):
            raise ValueError(
                f"CSV {reader.line_num}행에서 시도가 중복되거나 정답이 다릅니다."
            )
        group[key] = (split, label == LABELS[task][0], score, subject, session)
    if not scores:
        raise ValueError("평가할 점수가 없습니다.")
    trials = {}
    for (task, _), group in scores.items():
        if trials.setdefault(task, group.keys()) != group.keys():
            raise ValueError("같은 작업의 모든 모델에서 동일한 시도를 평가하세요.")
        if len({(split, positive) for split, positive, *_ in group.values()}) != 4:
            raise ValueError(
                "모델별로 보정과 평가 양쪽에 양성 및 음성 시도가 필요합니다."
            )
    return scores


def calibrate(rows, target):
    """Maximize true accepts within the budget, keeping ties and preferring stricter cutoffs."""
    ranked = sorted(((s, p) for p, s, *_ in rows if math.isfinite(s)), reverse=True)
    negatives = sum(not p for p, *_ in rows)
    threshold = math.inf
    errors = 0
    for score, tied in groupby(ranked, key=lambda pair: pair[0]):
        labels = [p for _, p in tied]
        errors += labels.count(False)
        if errors / negatives > target:
            break
        if any(labels):
            threshold = score
    return threshold


def report(scores, verify_far, detect_fpr):
    for (task, model), group in sorted(scores.items()):
        target = verify_far if task == "verify" else detect_fpr
        miss, false = ("FRR", "FAR") if task == "verify" else ("미검출", "오검출")
        cal = [v[1:] for v in group.values() if v[0] == "cal"]
        test = [v[1:] for v in group.values() if v[0] == "test"]
        threshold = calibrate(cal, target)
        cutoff = repr(threshold) if math.isfinite(threshold) else "없음 (모두 거부)"
        yield f"{task}  {model}  보정 목표 {false} ≤ {target:.3%}  임계값 {cutoff}"
        for name, rows in (("보정", cal), ("독립 평가", test)):
            positives = sum(p for p, *_ in rows)
            negatives = len(rows) - positives
            misses = sum(s < threshold for p, s, *_ in rows if p)
            triggers = sum(s >= threshold for p, s, *_ in rows if not p)
            yield (
                f"  {name}  {miss} {misses}/{positives} ({misses / positives:.2%})"
                f"  {false} {triggers}/{negatives} ({triggers / negatives:.2%})"
                f"  세션 {len({r[3] for r in rows})}개"
            )
            if (
                positives < 30
                or 1 - 0.05 ** (1 / negatives) > target
                or any(
                    len({r[3] for r in rows if r[0] == p}) < 2 for p in (True, False)
                )
                or (task == "verify" and len({r[2] for r in rows if not r[0]}) < 2)
            ):
                yield f"  주의  {name} 표본 또는 다양성 부족"
            if triggers / negatives > target:
                yield f"  주의  {name} {false} 목표 초과"
            if misses == positives:
                yield f"  주의  {name} 양성 시도를 하나도 통과시키지 못했습니다."


def main():
    parser = argparse.ArgumentParser(
        description="로컬 점수 CSV로 모델별 임계값을 보정하고 독립 평가합니다."
    )
    parser.add_argument("csv", help="로컬 UTF-8 CSV 파일 경로")
    parser.add_argument(
        "--verify-far",
        type=float,
        default=0.01,
        help="본인 확인 오수락률 목표 (기본 0.01)",
    )
    parser.add_argument(
        "--detect-fpr", type=float, default=0.01, help="얼굴 오검출률 목표 (기본 0.01)"
    )
    args = parser.parse_args()
    if args.csv.replace("\\", "/").startswith("//") or "://" in args.csv:
        parser.error("로컬 CSV 파일을 지정하세요.")
    if not all(0 <= t < 1 for t in (args.verify_far, args.detect_fpr)):
        parser.error("목표 비율은 0 이상 1 미만이어야 합니다.")
    try:
        with open(args.csv, encoding="utf-8-sig", newline="") as stream:
            scores = load(stream)
    except (OSError, UnicodeError, csv.Error):
        parser.error("로컬 CSV 파일의 권한, UTF-8 인코딩과 형식을 확인하세요.")
    except ValueError as exc:
        parser.error(str(exc))
    for line in report(scores, args.verify_far, args.detect_fpr):
        print(line)


if __name__ == "__main__":
    main()

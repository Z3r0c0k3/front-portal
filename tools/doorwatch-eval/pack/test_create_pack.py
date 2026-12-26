"""Synthetic byte fixtures only. No model files, images or ONNX runtime required."""

import hashlib
import io
import json
import tempfile
import unittest
import zipfile
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path

if __package__:
    from . import create_pack
else:
    import create_pack


class PackTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        root = Path(temp.name)
        self.edge = root / "local-recognizer.onnx"
        self.detect = root / "local-detector.onnx"
        self.note = root / "local-attribution.txt"
        self.output = root / "test.dwmodel"
        self.edge.write_bytes(b"synthetic recognizer")
        self.detect.write_bytes(b"synthetic detector")
        self.note.write_text("합성 테스트용 고지문", encoding="utf-8")
        self.base = [
            "--edgeface", str(self.edge), "--cosine", "0.50", "--noncommercial",
            "--output", str(self.output),
        ]
        self.optional = [
            "--detector", "scrfd-500m-kps", "--scrfd", str(self.detect),
            "--confidence", "0.63", "--notice", str(self.note), "--scrfd-rights",
        ]

    def make(self, args):
        out = io.StringIO()
        with redirect_stdout(out):
            create_pack.main(args)
        digest = hashlib.sha256(self.output.read_bytes()).hexdigest()
        self.assertEqual(out.getvalue().split(), ["SHA-256", digest])
        with zipfile.ZipFile(self.output) as archive:
            self.assertIsNone(archive.testzip())
            self.assertEqual(len(set(archive.namelist())), len(archive.namelist()))
            return {name: archive.read(name) for name in archive.namelist()}

    def reject(self, args):
        with redirect_stderr(io.StringIO()), self.assertRaises(SystemExit) as error:
            create_pack.main(args)
        self.assertEqual(error.exception.code, 2)
        self.assertFalse(self.output.exists())

    def test_default_yunet_exact_manifest_notice_and_reproducible_digest(self):
        files = self.make(self.base)
        self.assertEqual(set(files), {"manifest.json", "edgeface-xs.onnx", "NOTICE.txt"})
        self.assertEqual(files["edgeface-xs.onnx"], self.edge.read_bytes())
        self.assertEqual(json.loads(files["manifest.json"]), {
            "format": 1,
            "detector": "yunet",
            "recognizer": "edgeface-xs-0.6",
            "cosine": 0.5,
            "confidence": 0.8,
            "edgeface_sha256": hashlib.sha256(self.edge.read_bytes()).hexdigest(),
        })
        notice = files["NOTICE.txt"].decode("utf-8")
        for required in ("CC BY-NC-SA 4.0", "Idiap", "Anjith George", "ONNX", "huggingface.co"):
            self.assertIn(required, notice)
        self.assertNotIn("SCRFD", notice)
        first = self.output.read_bytes()
        self.assertNotIn(self.edge.name.encode(), first)
        self.output.unlink()
        self.make(self.base + ["--detector", "yunet"])
        self.assertEqual(self.output.read_bytes(), first)

    def test_both_scrfd_variants_keep_local_notice_and_weights(self):
        for detector in ("scrfd-500m-kps", "scrfd-2.5g-kps"):
            with self.subTest(detector=detector):
                self.optional[1] = detector
                files = self.make(self.base + self.optional)
                self.assertEqual(set(files), {
                    "manifest.json", "edgeface-xs.onnx", "scrfd.onnx", "NOTICE.txt",
                })
                self.assertEqual(files["scrfd.onnx"], self.detect.read_bytes())
                manifest = json.loads(files["manifest.json"])
                self.assertEqual(manifest["detector"], detector)
                self.assertEqual(manifest["confidence"], 0.63)
                self.assertEqual(manifest["scrfd_sha256"], hashlib.sha256(self.detect.read_bytes()).hexdigest())
                notice = files["NOTICE.txt"].decode("utf-8")
                self.assertIn("비영리 연구", notice)
                self.assertIn(self.note.read_text("utf-8"), notice)
                self.output.unlink()

    def test_rights_flags_must_be_explicit_and_detector_arguments_complete(self):
        self.reject([x for x in self.base if x != "--noncommercial"])
        self.reject([x.replace("--noncommercial", "--non") for x in self.base])
        for index in (0, 2, 4, 6, 8):
            self.reject(self.base + self.optional[:index] + self.optional[index + 2:])
        self.reject(self.base + self.optional[:-1] + ["--scrfd-r"])
        self.reject(self.base + ["--confidence", "0.8"])
        self.reject(self.base + ["--scrfd-rights"])
        self.reject(self.base + ["--scrfd", str(self.detect)])

    def test_required_thresholds_finite_and_inclusive(self):
        self.reject(self.base[:2] + self.base[4:])
        for invalid in ("nan", "inf", "0", "-0.1", "1", "0.0099", "0.991"):
            self.reject(self.base[:3] + [invalid] + self.base[4:])
            self.reject(self.base + self.optional[:5] + [invalid] + self.optional[6:])
        self.base[3] = "0.01"
        self.optional[5] = "0.99"
        manifest = json.loads(self.make(self.base + self.optional)["manifest.json"])
        self.assertEqual((manifest["cosine"], manifest["confidence"]), (0.01, 0.99))

    def test_notice_must_be_nonempty_utf8_within_combined_byte_budget(self):
        for invalid in (b"", b"  \t\n", b"\xff", b"text\x00", "가".encode() * 5400):
            self.note.write_bytes(invalid)
            self.reject(self.base + self.optional)

    def test_each_model_size_and_lfs_pointer_checked_independently(self):
        for path in (self.detect, self.edge):
            original = path.read_bytes()
            path.write_bytes(b"")
            self.reject(self.base + self.optional)
            path.write_bytes(b"version https://git-lfs.github.com/spec/v1\n")
            self.reject(self.base + self.optional)
            with path.open("wb") as fixture:
                fixture.truncate(16 * 1024 * 1024 + 1)
            self.reject(self.base + self.optional)
            path.write_bytes(original)

    def test_local_inputs_only_and_no_output_overwrite(self):
        for invalid in ("https://example.invalid/fake.onnx", "//host/file.onnx", r"\\host\file.onnx"):
            self.reject(["--edgeface", invalid] + self.base[2:])
        self.reject(self.base[:-1] + [str(self.output.with_suffix(".zip"))])
        self.output.write_bytes(b"keep")
        with redirect_stderr(io.StringIO()), self.assertRaises(SystemExit):
            create_pack.main(self.base)
        self.assertEqual(self.output.read_bytes(), b"keep")


if __name__ == "__main__":
    unittest.main()

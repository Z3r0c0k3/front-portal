"""Local synthetic checks. Model files and inference packages are optional."""

import io
import tempfile
import unittest
from contextlib import redirect_stderr, redirect_stdout
from importlib.util import find_spec
from pathlib import Path
from unittest.mock import patch

import prepare_scrfd as tool


class CliTests(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.source = Path(folder.name, "original.onnx")
        self.source.write_bytes(b"original")
        self.target = Path(folder.name, "fixed.onnx")
        self.args = [str(self.source), str(self.target), "--confirm-rights"]

    def rejects(self, args):
        with redirect_stderr(io.StringIO()), redirect_stdout(io.StringIO()):
            with self.assertRaises(SystemExit) as stop:
                tool.main(args)
        self.assertEqual(stop.exception.code, 2)
        self.assertEqual(self.source.read_bytes(), b"original")

    def test_permissions_local_paths_and_overwrite_guards_before_conversion(self):
        with patch.object(tool, "convert") as convert:
            self.rejects(self.args[:-1])
            self.rejects(["https://example.invalid/model.onnx", *self.args[1:]])
            self.rejects([str(self.source), "//server/path.onnx", "--confirm-rights"])
            self.rejects([str(self.source), str(self.source), "--confirm-rights"])
            self.assertFalse(self.target.exists())
            self.target.write_bytes(b"keep")
            self.rejects(self.args)
            convert.assert_not_called()
        self.assertEqual(self.target.read_bytes(), b"keep")

    def test_mismatch_or_competing_writer_cannot_replace_a_file(self):
        with patch.object(tool, "convert", side_effect=ValueError("bad comparison")):
            self.rejects(self.args)
        self.assertFalse(self.target.exists())

        def competing_writer(_):
            self.target.write_bytes(b"keep")
            return b"new", 0.0

        with patch.object(tool, "convert", side_effect=competing_writer):
            self.rejects(self.args)
        self.assertEqual(self.target.read_bytes(), b"keep")

    def test_saves_only_the_checked_bytes(self):
        with (
            patch.object(tool, "convert", return_value=(b"checked", 0.0)) as convert,
            redirect_stdout(io.StringIO()) as output,
        ):
            tool.main(self.args)
        convert.assert_called_once_with(b"original")
        self.assertEqual(self.source.read_bytes(), b"original")
        self.assertEqual(self.target.read_bytes(), b"checked")
        self.assertIn("SHA-256", output.getvalue())


@unittest.skipUnless(find_spec("onnx"), "ONNX optional")
class ModelTests(unittest.TestCase):
    def setUp(self):
        import onnx

        self.onnx = onnx

    def model(self, dims):
        helper = self.onnx.helper
        tensor = self.onnx.TensorProto.FLOAT
        image = helper.make_tensor_value_info("image", tensor, dims)
        outputs = [
            helper.make_tensor_value_info(f"head{i}", tensor, shape)
            for i, shape in enumerate(sorted(tool.HEADS))
        ]
        return helper.make_model(helper.make_graph([], "synthetic", [image], outputs))

    def test_dynamic_or_already_matching_inputs_only(self):
        for shape in ((None, 3, "height", "width"), tool.INPUT):
            model = self.model(shape)
            tool.fix_input(model, self.onnx)
            dims = model.graph.input[0].type.tensor_type.shape.dim
            self.assertEqual(tuple(d.dim_value for d in dims), tool.INPUT)
            self.assertFalse(any(d.HasField("dim_param") for d in dims))
        for shape in ((2, 3, 640, 640), (1, 3, 320, 320), (1, 640, 640, 3), (1, 3)):
            with self.subTest(shape=shape), self.assertRaises(ValueError):
                tool.fix_input(self.model(shape), self.onnx)

    def test_rejects_external_storage_without_loading_a_file(self):
        model = self.model(tool.INPUT)
        tool.check_embedded(model, self.onnx)
        model.graph.initializer.add().data_location = self.onnx.TensorProto.EXTERNAL
        with self.assertRaises(ValueError):
            tool.check_embedded(model, self.onnx)


@unittest.skipUnless(find_spec("numpy"), "NumPy optional")
class HeadTests(unittest.TestCase):
    def test_order_independence_and_strict_comparison(self):
        import numpy as np

        expected = [
            np.full(shape, i / 10, dtype=np.float32)
            for i, shape in enumerate(sorted(tool.HEADS))
        ]
        actual = [head[None].copy() for head in reversed(expected)]
        self.assertEqual(tool.compare(expected, actual, np), 0.0)
        for malformed in (actual[:-1], actual[:-1] + [actual[0]]):
            with self.assertRaises(ValueError):
                tool.compare(expected, malformed, np)
        for value in (0.02, np.nan, np.inf):
            actual[0][0, 0, 0] = value
            with self.assertRaises(ValueError):
                tool.compare(expected, actual, np)


if __name__ == "__main__":
    unittest.main()

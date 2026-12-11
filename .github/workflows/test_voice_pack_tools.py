import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import voice_pack_tools as vpt  # noqa: E402


class VoicePackToolsTest(unittest.TestCase):
    def test_tokens_txt_conversion_from_phoneme_id_map(self) -> None:
        sample_map = {
            " ": [3],
            "_": [0],
            "^": [1],
            "$": [2],
            "a": [14, 99],
            "ʃ": [42],
            "b": [15],
        }
        with tempfile.TemporaryDirectory() as tmp:
            out_path = Path(tmp) / "tokens.txt"
            count = vpt.write_tokens_from_phoneme_id_map(sample_map, out_path)
            self.assertEqual(count, 7)
            lines = out_path.read_text(encoding="utf-8").splitlines()
            self.assertEqual(
                lines,
                [
                    "_ 0",
                    "^ 1",
                    "$ 2",
                    "  3",
                    "a 14",
                    "b 15",
                    "ʃ 42",
                ],
            )

    def test_piper_metadata_overrides_copy_gyro_and_override_fields(self) -> None:
        gyro_meta = {
            "model_type": "vits",
            "comment": "piper",
            "has_espeak": "1",
            "sample_rate": "22050",
            "n_speakers": "1",
            "language": "Persian",
            "voice": "fa",
        }
        piper_cfg = {
            "audio": {"sample_rate": 16000},
            "num_speakers": 2,
            "language": {"name_english": "Persian (IR)"},
            "espeak": {"voice": "fa"},
        }
        merged = vpt.build_piper_metadata_overrides(gyro_meta, piper_cfg)
        self.assertEqual(merged["model_type"], "vits")
        self.assertEqual(merged["has_espeak"], "1")
        self.assertEqual(merged["sample_rate"], "16000")
        self.assertEqual(merged["n_speakers"], "2")
        self.assertEqual(merged["language"], "Persian (IR)")
        self.assertEqual(merged["voice"], "fa")


if __name__ == "__main__":
    unittest.main()

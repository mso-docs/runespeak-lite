import json
import unittest
from pathlib import Path

from runespeak.core import chunks
from runespeak.resume import document_key

FIXTURE = Path(__file__).resolve().parents[1] / 'android' / 'app' / 'src' / 'test' / 'resources' / 'parity.json'


class AndroidParityTests(unittest.TestCase):
    """The Android app replays this fixture; it must match what the desktop code produces today."""

    def test_fixture_matches_desktop_chunking_and_keys(self):
        cases = json.loads(FIXTURE.read_text(encoding='utf-8'))
        self.assertTrue(cases)
        for case in cases:
            with self.subTest(text=case['text'][:30]):
                self.assertEqual(case['chunks'], chunks(case['text']))
                self.assertEqual(case['content_hash'], document_key(case['text']))


if __name__ == '__main__':
    unittest.main()

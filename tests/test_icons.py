"""The macOS bundle icon comes from a committed master that keeps its transparency."""
from pathlib import Path
import unittest
from unittest.mock import patch

from PIL import Image

from runespeak import platforms

ROOT = Path(__file__).resolve().parents[1]


class MacIconTests(unittest.TestCase):
    def test_master_is_1024_with_transparent_margin_and_opaque_tile(self):
        image = Image.open(ROOT / 'assets' / 'runespeak-macos-1024.png')
        self.assertEqual(image.size, (1024, 1024))
        self.assertEqual(image.mode, 'RGBA')
        alpha = image.getchannel('A')
        for corner in ((0, 0), (1023, 0), (0, 1023), (1023, 1023), (60, 512), (512, 60)):
            self.assertEqual(alpha.getpixel(corner), 0, corner)
        for inside in ((512, 512), (200, 512), (512, 880), (150, 300)):
            self.assertEqual(alpha.getpixel(inside), 255, inside)
        # No white page behind the art (the Quick Look render that caused a white Dock tile).
        red, green, blue, _ = image.getpixel((140, 140))
        self.assertLess(min(red, green, blue), 200)

    def test_bundle_build_uses_master_not_quick_look(self):
        source = (ROOT / 'packaging' / 'build_bundle.py').read_text()
        body = source[source.index('def mac_icon'):source.index('MAC_LAUNCHER')]
        self.assertIn('runespeak-macos-1024.png', body)
        self.assertNotIn("run(['qlmanage'", body)

    def test_bundle_detection(self):
        with patch.object(platforms.sys, 'platform', 'darwin'):
            self.assertTrue(platforms.in_mac_app_bundle('/Applications/Runespeak Lite.app/Contents/MacOS/runespeak-python'))
            self.assertFalse(platforms.in_mac_app_bundle('/usr/local/bin/python3'))
        with patch.object(platforms.sys, 'platform', 'win32'):
            self.assertFalse(platforms.in_mac_app_bundle('C:/x.app/Contents/MacOS/python.exe'))


if __name__ == '__main__':
    unittest.main()

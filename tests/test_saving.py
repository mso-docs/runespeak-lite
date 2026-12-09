from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch
from runespeak.saving import filename, save_directory, unused_name


class SavingTests(unittest.TestCase):
    def test_url_name_excludes_query_and_fragment(self):
        self.assertEqual(filename('https://distill.pub/2020/circuits/zoom-in/?token=secret#heading'), 'distill-pub-2020-circuits-zoom-in.wav')

    def test_numeric_page_keeps_course_context(self):
        self.assertEqual(filename('https://bluedot.org/courses/technical-ai-safety/4/2'), 'bluedot-org-courses-technical-ai-safety-4-2.wav')

    def test_pasted_text_name_is_safe_and_bounded(self):
        name = filename(text='A tale: of dragons / and stars?')
        self.assertEqual(name, 'a-tale-of-dragons-and-stars.wav')
        self.assertLessEqual(len(filename(text='a' * 1000)), 114)

    def test_collision_checks_audio_and_metadata(self):
        with tempfile.TemporaryDirectory() as folder:
            directory = Path(folder)
            (directory / 'book.wav').touch()
            (directory / 'book-2.json').touch()
            self.assertEqual(unused_name(directory, 'book.wav'), 'book-3.wav')

    def test_uses_desktop_music_directory(self):
        music = Path(tempfile.gettempdir()) / 'My Music'      # Absolute on every OS.
        with patch('runespeak.saving.is_windows', return_value=False), patch('runespeak.saving.is_macos', return_value=False), \
                patch('runespeak.saving.shutil.which', return_value='/usr/bin/xdg-user-dir'), \
                patch('runespeak.saving.subprocess.check_output', return_value=f'{music}\n'):
            self.assertEqual(save_directory(), music / 'Runespeak')

    def test_default_music_folder(self):
        with patch('runespeak.saving.is_windows', return_value=False), patch('runespeak.saving.is_macos', return_value=False), \
                patch('runespeak.saving.shutil.which', return_value=None), patch('runespeak.saving.Path.home', return_value=Path('/tmp/home')):
            self.assertEqual(save_directory(), Path('/tmp/home/Music/Runespeak'))

    def test_windows_uses_the_known_music_folder_even_when_moved(self):
        moved = Path(tempfile.gettempdir()) / 'OneDrive' / 'Music'
        with patch('runespeak.saving.is_windows', return_value=True), patch('runespeak.saving.windows_music_folder', return_value=moved):
            self.assertEqual(save_directory(), moved / 'Runespeak')
        with patch('runespeak.saving.is_windows', return_value=True), patch('runespeak.saving.windows_music_folder', side_effect=OSError), \
                patch('runespeak.saving.Path.home', return_value=Path('/tmp/home')):
            self.assertEqual(save_directory(), Path('/tmp/home/Music/Runespeak'))

    def test_macos_does_not_ask_xdg(self):
        with patch('runespeak.saving.is_windows', return_value=False), patch('runespeak.saving.is_macos', return_value=True), \
                patch('runespeak.saving.xdg_music_folder', side_effect=AssertionError), patch('runespeak.saving.Path.home', return_value=Path('/tmp/home')):
            self.assertEqual(save_directory(), Path('/tmp/home/Music/Runespeak'))

    @unittest.skipUnless(sys.platform == 'win32', 'Windows Known Folders')
    def test_windows_known_folder_lookup_returns_a_real_path(self):
        from runespeak.saving import windows_music_folder
        folder = windows_music_folder()
        self.assertTrue(folder is not None and folder.is_absolute())

    def test_local_document_filename_uses_original_stem(self):
        self.assertEqual(filename('file:///home/user/My%20Research.pdf', 'First paragraph'), 'my-research.wav')


class SavingSuffixTests(unittest.TestCase):
    def test_filename_and_unused_name_keep_chosen_suffix(self):
        import tempfile
        self.assertEqual(filename('https://distill.pub/2020/circuits/zoom-in/', suffix='.mp3'), 'distill-pub-2020-circuits-zoom-in.mp3')
        with tempfile.TemporaryDirectory() as folder:
            directory = Path(folder)
            (directory / 'book.mp3').write_bytes(b'')
            self.assertEqual(unused_name(directory, 'book.mp3'), 'book-2.mp3')

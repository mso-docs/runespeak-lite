import math
from pathlib import Path
import tempfile
import unittest
import wave

import numpy as np

from runespeak import library


class Clock:
    now = 1_700_000_000.0

    def __call__(self):
        Clock.now += 1
        return Clock.now


def tone(path, seconds, rate=24000):
    samples = (0.3 * np.sin(2 * math.pi * 220 * np.arange(int(rate * seconds)) / rate) * 32767).astype('<i2')
    with wave.open(str(path), 'wb') as output:
        output.setnchannels(1)
        output.setsampwidth(2)
        output.setframerate(rate)
        output.writeframes(samples.tobytes())


class LibraryTests(unittest.TestCase):
    def setUp(self):
        self.folder = tempfile.TemporaryDirectory()
        self.root = Path(self.folder.name)
        self.lib = library.Library(self.root / 'lib', Clock())
        self.wav = self.root / 'clip.wav'
        tone(self.wav, 2.0)
        self.passages = [{'text': 'The lamps were lit.', 'duration': 1.0}, {'text': 'Night fell softly.', 'duration': 1.0}]

    def tearDown(self):
        self.lib.close()
        self.folder.cleanup()

    def test_add_stores_audio_in_preset_with_metadata(self):
        item = self.lib.add(library.CLIP, self.wav, self.passages, 'mp3-64', 'doc1', 'Lamplighter.pdf', '/x/Lamplighter.pdf', 4, page=2, label='Opening', tags=['Night', 'favorite', ' '])
        self.assertEqual(item.format, 'mp3-64')
        self.assertTrue(self.lib.audio_path(item).read_bytes().startswith(b'\xff'))
        self.assertEqual(item.bytes, self.lib.audio_path(item).stat().st_size)
        self.assertEqual(item.tags, ['favorite', 'night'])
        self.assertEqual(item.text, 'The lamps were lit. Night fell softly.')
        self.assertEqual((item.page, item.position, item.seconds), (2, 4, 2.0))
        self.assertEqual(self.lib.storage_bytes(), item.bytes)

    def test_index_survives_reopen_and_search(self):
        self.lib.add(library.CLIP, self.wav, self.passages, 'wav-16k', 'doc1', 'Lamplighter.pdf', label='Opening')
        self.lib.add(library.CLIP, self.wav, [{'text': 'A storm came.', 'duration': 2.0}], 'wav-16k', 'doc2', 'Storms.pdf', tags=['weather'])
        self.lib.close()
        self.lib = library.Library(self.root / 'lib', Clock())
        self.assertEqual(len(self.lib.items()), 2)
        self.assertEqual([i.doc_name for i in self.lib.items('lamps')], ['Lamplighter.pdf'])
        self.assertEqual([i.doc_name for i in self.lib.items('weather')], ['Storms.pdf'])
        self.assertEqual([i.label for i in self.lib.items('opening night')], ['Opening'])
        self.assertEqual(self.lib.items('nothing-matches'), [])

    def test_rename_delete_export(self):
        item = self.lib.add(library.CLIP, self.wav, self.passages, 'wav-16k', 'doc1', 'Lamplighter.pdf', page=3)
        self.lib.rename(item.id, 'Best line', ['quote'])
        renamed = self.lib.get(item.id)
        self.assertEqual((renamed.label, renamed.tags), ('Best line', ['quote']))
        audio, notes = self.lib.export(item.id, self.root / 'out')
        self.assertEqual(audio.name, 'best-line.wav')
        body = notes.read_text()
        self.assertIn('# Best line', body)
        self.assertIn('Source: Lamplighter.pdf, page 3', body)
        self.assertIn('The lamps were lit. Night fell softly.', body)
        _, plain = self.lib.export(item.id, self.root / 'out', 'txt')
        self.assertEqual(plain.read_text(), 'The lamps were lit. Night fell softly.\n')
        path = self.lib.audio_path(renamed)
        self.lib.delete(item.id)
        self.assertFalse(path.exists())
        self.assertIsNone(self.lib.get(item.id))
        self.assertEqual(self.lib.storage_bytes(), 0)

    def test_empty_clip_is_refused(self):
        with self.assertRaises(ValueError):
            self.lib.add(library.CLIP, self.wav, [], 'mp3-64')

    def test_cut_and_span(self):
        self.assertEqual(library.passage_span([1.0, 2.0, 3.0], 1, 3), (1.0, 6.0))
        out = self.root / 'cut.wav'
        library.cut(self.wav, out, 0.5, 1.5)
        with wave.open(str(out)) as audio:
            self.assertEqual(audio.getnframes(), 24000)

    def test_download_resume_finish_and_remove(self):
        texts = ['One.', 'Two.', 'Three.']
        partial = self.lib.partial_dir('doc1')
        partial.mkdir(parents=True)
        tone(partial / '00000.wav', 0.5)
        tone(partial / '00001.wav', 0.5)
        (partial / '00002.wav').write_bytes(b'RIFF')  # cut off by a cancel
        self.assertEqual(self.lib.partial_count('doc1'), 2)
        tone(partial / '00002.wav', 0.5)
        self.assertEqual(self.lib.partial_count('doc1'), 3)
        item = self.lib.finish_download('doc1', 'Book.pdf', '/x/Book.pdf', texts, 'mp3-96')
        self.assertEqual(item.kind, library.DOWNLOAD)
        self.assertEqual([p['text'] for p in item.passages], texts)
        self.assertAlmostEqual(item.seconds, 1.5, places=2)
        self.assertFalse(partial.exists())
        self.assertEqual(self.lib.download_for('doc1').id, item.id)
        self.assertEqual([i.id for i in self.lib.items(offline_only=True)], [item.id])
        self.assertEqual(self.lib.storage_bytes(library.DOWNLOAD), item.bytes)
        self.assertEqual(self.lib.remove_download('doc1'), item.bytes)
        self.assertIsNone(self.lib.download_for('doc1'))
        self.assertFalse(self.lib.audio_path(item).exists())

    def test_progress_auto_finishes_and_toggles(self):
        self.assertEqual(self.lib.record_progress('doc1', 'Book.pdf', 3, 10).fraction, 0.3)
        self.assertEqual(self.lib.record_progress('doc1', 'Book.pdf', 1, 10).read, 3)  # furthest point kept
        self.assertTrue(self.lib.record_progress('doc1', '', 10, 10).finished)
        self.lib.set_finished('doc1', False)
        progress = self.lib.progress('doc1')
        self.assertFalse(progress.finished)
        self.assertEqual(progress.name, 'Book.pdf')
        self.lib.set_finished('doc1', True)
        self.assertEqual(self.lib.progress('doc1').fraction, 1.0)
        self.assertEqual([d.doc_key for d in self.lib.documents()], ['doc1'])


class WorkerResumeTests(unittest.TestCase):
    def test_complete_wav(self):
        from runespeak.worker import complete_wav
        with tempfile.TemporaryDirectory() as folder:
            good, bad = Path(folder) / 'a.wav', Path(folder) / 'b.wav'
            tone(good, 0.1)
            bad.write_bytes(b'RIFF\x00')
            self.assertTrue(complete_wav(good))
            self.assertFalse(complete_wav(bad))
            self.assertFalse(complete_wav(Path(folder) / 'missing.wav'))


if __name__ == '__main__':
    unittest.main()

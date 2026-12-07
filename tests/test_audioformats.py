import math
from pathlib import Path
import struct
import tempfile
import unittest
import wave

import numpy as np

from runespeak import audioformats as af
from runespeak.saving import save_target


def write_tone(path, rate=24000, seconds=3.0, channels=1, frequency=300.0):
    t = np.arange(int(rate * seconds)) / rate
    tone = (0.5 * np.sin(2 * math.pi * frequency * t) * 32767).astype('<i2')
    if channels > 1:
        tone = np.repeat(tone, channels)
    with wave.open(str(path), 'wb') as output:
        output.setnchannels(channels)
        output.setsampwidth(2)
        output.setframerate(rate)
        output.writeframes(tone.tobytes())


def read_wav(path):
    with wave.open(str(path), 'rb') as source:
        samples = np.frombuffer(source.readframes(source.getnframes()), '<i2') / 32768.0
        return source.getframerate(), source.getnchannels(), source.getsampwidth(), samples


class PresetTests(unittest.TestCase):
    def test_catalog_offers_mp3_and_wav_qualities(self):
        mp3 = [p.bitrate_kbps for p in af.PRESETS if p.container == 'mp3']
        wav = [p.sample_rate for p in af.PRESETS if p.container == 'wav']
        self.assertEqual(mp3, [64, 96, 128, 192])
        self.assertEqual(wav, [16000, 22050, 24000, 44100])
        self.assertEqual(len({p.key for p in af.PRESETS}), len(af.PRESETS))

    def test_default_and_unknown_keys(self):
        self.assertEqual(af.preset(None).key, af.DEFAULT_PRESET)
        self.assertEqual(af.preset('flac-9000').key, af.DEFAULT_PRESET)
        self.assertEqual(af.preset('wav-16k').sample_rate, 16000)
        self.assertEqual(af.preset(af.DEFAULT_PRESET).container, 'mp3')

    def test_size_per_minute_estimates(self):
        self.assertEqual(af.preset('mp3-64').bytes_per_minute(), 480_000)
        self.assertEqual(af.preset('wav-16k').bytes_per_minute(), 16000 * 2 * 60)
        self.assertEqual(af.preset('wav-44k').size_hint(), 'about 5.3 MB/min')
        self.assertEqual(af.preset('mp3-96').menu_label(), 'MP3 96 kbps mono (about 720 KB/min)')
        self.assertEqual(af.estimate_bytes(af.preset('mp3-128'), 120), 1_920_000)
        sizes = [p.bytes_per_minute() for p in af.PRESETS if p.container == 'mp3']
        self.assertEqual(sizes, sorted(sizes))

    def test_short_labels(self):
        self.assertEqual(af.preset('mp3-192').short, 'MP3 192 kbps')
        self.assertEqual(af.preset('wav-22k').short, 'WAV 22.05 kHz')

    def test_mp3_rate_keeps_speech_rate_and_moves_up_for_high_bitrates(self):
        self.assertEqual(af.mp3_rate(24000, 64), 24000)
        self.assertEqual(af.mp3_rate(24000, 192), 48000)
        self.assertEqual(af.mp3_rate(22050, 192), 44100)
        self.assertEqual(af.mp3_rate(44100, 192), 44100)
        self.assertEqual(af.mp3_rate(23500, 96), 24000)


class ExportTests(unittest.TestCase):
    def setUp(self):
        self.folder = tempfile.TemporaryDirectory()
        self.dir = Path(self.folder.name)
        self.source = self.dir / 'narration.wav'
        write_tone(self.source, seconds=3.0)

    def tearDown(self):
        self.folder.cleanup()

    def test_wav_presets_resample_without_drift_or_distortion(self):
        for key in ('wav-16k', 'wav-22k', 'wav-24k', 'wav-44k'):
            with self.subTest(key=key):
                selected = af.preset(key)
                target = self.dir / f'{key}.wav'
                size = af.export(self.source, target, selected)
                rate, channels, width, samples = read_wav(target)
                self.assertEqual((rate, channels, width), (selected.sample_rate, 1, 2))
                self.assertEqual(len(samples), selected.sample_rate * 3)
                self.assertEqual(size, target.stat().st_size)
                t = np.arange(len(samples)) / rate
                reference = 0.5 * np.sin(2 * math.pi * 300 * t)
                middle = slice(rate // 10, len(samples) - rate // 10)
                self.assertLess(np.abs(samples[middle] - reference[middle]).max(), 0.01)

    def test_stereo_input_becomes_mono(self):
        stereo = self.dir / 'stereo.wav'
        write_tone(stereo, seconds=1.0, channels=2)
        af.export(stereo, self.dir / 'mono.wav', af.preset('wav-24k'))
        self.assertEqual(read_wav(self.dir / 'mono.wav')[1], 1)

    def test_mp3_presets_write_mpeg_frames_near_estimate(self):
        for key in ('mp3-64', 'mp3-96', 'mp3-128', 'mp3-192'):
            with self.subTest(key=key):
                selected = af.preset(key)
                target = self.dir / f'{key}.mp3'
                size = af.export(self.source, target, selected)
                data = target.read_bytes()
                self.assertEqual(data[0], 0xFF)
                self.assertEqual(data[1] & 0xE0, 0xE0)  # MPEG frame sync
                self.assertEqual((data[3] >> 6) & 3, 3)  # single channel
                estimate = af.estimate_bytes(selected, 3.0)
                self.assertLess(abs(size - estimate) / estimate, 0.15)

    def test_mp3_192_uses_an_mpeg1_rate(self):
        target = self.dir / 'high.mp3'
        af.export(self.source, target, af.preset('mp3-192'))
        header = struct.unpack('>I', target.read_bytes()[:4])[0]
        self.assertEqual((header >> 19) & 3, 3)  # MPEG-1
        self.assertEqual((header >> 12) & 0xF, 11)  # 192 kbps

    def test_failed_export_leaves_no_file(self):
        bad = self.dir / 'eight-bit.wav'
        with wave.open(str(bad), 'wb') as output:
            output.setnchannels(1)
            output.setsampwidth(1)
            output.setframerate(8000)
            output.writeframes(b'\x80' * 800)
        target = self.dir / 'out.mp3'
        with self.assertRaises(ValueError):
            af.export(bad, target, af.preset('mp3-64'))
        self.assertEqual(sorted(p.name for p in self.dir.iterdir()), ['eight-bit.wav', 'narration.wav'])

    def test_resampler_blocks_join_seamlessly(self):
        rate = 24000
        signal = (0.5 * np.sin(2 * math.pi * 440 * np.arange(rate) / rate)).astype(np.float32)
        whole = af.Resampler(rate, 16000)
        expected = np.concatenate([whole.process(signal), whole.flush()])
        pieces = af.Resampler(rate, 16000)
        parts = [pieces.process(signal[i:i + 997]) for i in range(0, len(signal), 997)]
        actual = np.concatenate(parts + [pieces.flush()])
        self.assertEqual(len(actual), 16000)
        np.testing.assert_allclose(actual, expected, atol=1e-5)


class SaveTargetTests(unittest.TestCase):
    def test_typed_suffix_wins_and_missing_suffix_is_added(self):
        mp3 = af.preset('mp3-96')
        self.assertEqual(save_target(Path('/x/a.mp3'), mp3), (Path('/x/a.mp3'), mp3))
        path, chosen = save_target(Path('/x/a.WAV'), mp3)
        self.assertEqual((path, chosen.container), (Path('/x/a.WAV'), 'wav'))
        path, chosen = save_target(Path('/x/chapter 1'), af.preset('wav-16k'))
        self.assertEqual((path, chosen.key), (Path('/x/chapter 1.wav'), 'wav-16k'))
        path, chosen = save_target(Path('/x/notes.v2'), mp3)
        self.assertEqual(path, Path('/x/notes.v2.mp3'))


if __name__ == '__main__':
    unittest.main()


class DecodeTests(unittest.TestCase):
    def test_mp3_decodes_back_to_mono_wav_of_same_length(self):
        with tempfile.TemporaryDirectory() as folder:
            folder = Path(folder)
            write_tone(folder / 'a.wav', seconds=2.0)
            af.export(folder / 'a.wav', folder / 'a.mp3', af.preset('mp3-64'))
            seconds = af.decode_to_wav(folder / 'a.mp3', folder / 'b.wav')
            rate, channels, _, samples = read_wav(folder / 'b.wav')
            self.assertEqual((rate, channels), (24000, 1))
            self.assertLess(abs(seconds - 2.0), 0.15)
            self.assertGreater(np.abs(samples).max(), 0.3)

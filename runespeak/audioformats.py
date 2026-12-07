"""Saved-narration formats: MP3 and WAV presets for limited storage.

Narration is always generated and played as 16-bit PCM WAV. These presets only
affect what Save writes. MP3 uses the bundled LAME encoder (``lameenc``), so no
system ffmpeg is needed. Speech is mono, so every preset writes one channel.
"""
from dataclasses import dataclass
from pathlib import Path
import math
import wave

import numpy as np

MP3_RATES = (8000, 11025, 12000, 16000, 22050, 24000, 32000, 44100, 48000)
WAV_HEADER_BYTES = 44
BLOCK_FRAMES = 1 << 18


@dataclass(frozen=True)
class Preset:
    key: str
    label: str
    container: str            # 'mp3' or 'wav'
    sample_rate: int | None   # None keeps the narration's own rate
    bitrate_kbps: int | None = None

    @property
    def short(self):
        """Compact button text, for example 'MP3 96 kbps'."""
        return f'MP3 {self.bitrate_kbps} kbps' if self.container == 'mp3' else f'WAV {self.label.split()[1]} kHz'

    @property
    def suffix(self):
        return '.' + self.container

    def bytes_per_minute(self, source_rate=24000):
        """Estimated output size for one minute of narration."""
        if self.container == 'mp3':
            return self.bitrate_kbps * 1000 * 60 // 8
        return (self.sample_rate or source_rate) * 2 * 60

    def size_hint(self, source_rate=24000):
        return f'about {format_size(self.bytes_per_minute(source_rate))}/min'

    def menu_label(self, source_rate=24000):
        return f'{self.label} ({self.size_hint(source_rate)})'


PRESETS = (
    Preset('mp3-64', 'MP3 64 kbps mono', 'mp3', None, 64),
    Preset('mp3-96', 'MP3 96 kbps mono', 'mp3', None, 96),
    Preset('mp3-128', 'MP3 128 kbps mono', 'mp3', None, 128),
    Preset('mp3-192', 'MP3 192 kbps mono', 'mp3', None, 192),
    Preset('wav-16k', 'WAV 16 kHz 16-bit mono', 'wav', 16000),
    Preset('wav-22k', 'WAV 22.05 kHz 16-bit mono', 'wav', 22050),
    Preset('wav-24k', 'WAV 24 kHz 16-bit mono (native)', 'wav', 24000),
    Preset('wav-44k', 'WAV 44.1 kHz 16-bit mono', 'wav', 44100),
)
DEFAULT_PRESET = 'mp3-96'
_BY_KEY = {preset.key: preset for preset in PRESETS}


def preset(key):
    """The preset for ``key``; unknown or missing keys fall back to the default."""
    return _BY_KEY.get(key) or _BY_KEY[DEFAULT_PRESET]


def format_size(count):
    if count >= 1_000_000:
        return f'{count / 1_000_000:.1f} MB'
    return f'{max(1, round(count / 1000))} KB'


def estimate_bytes(selected, seconds, source_rate=24000):
    return int(selected.bytes_per_minute(source_rate) * max(0.0, seconds) / 60) + (WAV_HEADER_BYTES if selected.container == 'wav' else 0)


def mp3_rate(source_rate, kbps):
    """An MPEG sample rate that can carry ``kbps``.

    MPEG-2 rates (16-24 kHz) top out at 160 kbps, so higher bitrates move to the
    MPEG-1 rate family. Otherwise the narration keeps its own rate when MP3 allows it.
    """
    rate = source_rate if source_rate in MP3_RATES else min(MP3_RATES, key=lambda value: (abs(value - source_rate), -value))
    if kbps > 160 and rate < 32000:
        rate = 44100 if rate in (11025, 22050) else 48000
    return rate


def _lowpass(cutoff, taps=63):
    """Kaiser-windowed sinc; ``cutoff`` is a fraction of the input Nyquist (0-1]."""
    n = np.arange(taps) - (taps - 1) / 2
    kernel = cutoff * np.sinc(cutoff * n) * np.kaiser(taps, 8.0)
    return (kernel / kernel.sum()).astype(np.float32)


class Resampler:
    """Streaming band-limited resampler for mono float32 blocks.

    A low-pass FIR at the lower Nyquist followed by linear interpolation; plenty
    for speech, and blocks join without clicks because filter and phase state carry over.
    """

    def __init__(self, source_rate, target_rate):
        self.step = source_rate / target_rate
        self.identity = source_rate == target_rate
        self.kernel = _lowpass(min(1.0, target_rate / source_rate) * 0.92)
        self.delay = (len(self.kernel) - 1) // 2
        self.history = np.zeros(len(self.kernel) - 1, dtype=np.float32)
        self.filtered = np.zeros(0, dtype=np.float32)
        self.base = -self.delay        # input index of self.filtered[0]
        self.position = 0.0            # next output time, in input samples
        self.consumed = 0              # real input samples seen
        self.produced = 0              # output samples returned

    def _emit(self):
        data = self.filtered
        last = self.base + len(data) - 1
        count = int(math.floor((last - self.position) / self.step)) + 1 if last >= self.position else 0
        if count <= 0:
            return np.zeros(0, dtype=np.float32)
        times = self.position + self.step * np.arange(count)
        local = times - self.base
        left = np.floor(local).astype(np.int64)
        right = np.minimum(left + 1, len(data) - 1)
        frac = (local - left).astype(np.float32)
        out = data[left] * (1 - frac) + data[right] * frac
        self.position += self.step * count
        keep = max(0, int(math.floor(self.position)) - self.base)
        self.filtered = data[keep:]
        self.base += keep
        return out.astype(np.float32)

    def process(self, block):
        block = np.asarray(block, dtype=np.float32)
        if self.identity:
            return block
        self.consumed += len(block)
        out = self._filter(block)
        self.produced += len(out)
        return out

    def _filter(self, block):
        padded = np.concatenate([self.history, block])
        self.history = padded[len(padded) - len(self.history):] if len(self.history) else self.history
        self.filtered = np.concatenate([self.filtered, np.convolve(padded, self.kernel, mode='valid').astype(np.float32)])
        return self._emit()

    def flush(self):
        if self.identity:
            return np.zeros(0, dtype=np.float32)
        tail = self._filter(np.zeros(self.delay, dtype=np.float32))
        # Output length is exactly input length x rate ratio; the final fraction of a
        # sample past the last input repeats the last value rather than being dropped.
        wanted = max(0, round(self.consumed / self.step) - self.produced)
        tail = tail[:wanted]
        if len(tail) < wanted:
            hold = tail[-1] if len(tail) else np.float32(0)
            tail = np.concatenate([tail, np.full(wanted - len(tail), hold, dtype=np.float32)])
        self.produced += len(tail)
        return tail


def _mono_blocks(source):
    """Yield float32 mono blocks in [-1, 1] from a 16-bit PCM WAV."""
    channels = source.getnchannels()
    if source.getsampwidth() != 2 or source.getcomptype() != 'NONE':
        raise ValueError('Narration audio must be 16-bit PCM WAV.')
    while True:
        frames = source.readframes(BLOCK_FRAMES)
        if not frames:
            return
        samples = np.frombuffer(frames, dtype='<i2').astype(np.float32) / 32768.0
        if channels > 1:
            samples = samples[: len(samples) // channels * channels].reshape(-1, channels).mean(axis=1)
        yield samples


def _pcm16(samples):
    return (np.clip(samples, -1.0, 1.0 - 1 / 32768) * 32768.0).round().astype('<i2').tobytes()


def export(source_path, destination, selected):
    """Write ``source_path`` (16-bit WAV) to ``destination`` in ``selected`` format.

    Writes to a temporary sibling first so a failed export never leaves a
    half-written file under the chosen name. Returns the bytes written.
    """
    destination = Path(destination)
    temporary = destination.with_name(destination.name + '.part')
    with wave.open(str(source_path), 'rb') as source:
        source_rate = source.getframerate()
        if selected.container == 'mp3':
            target_rate = mp3_rate(source_rate, selected.bitrate_kbps)
        else:
            target_rate = selected.sample_rate or source_rate
        resampler = Resampler(source_rate, target_rate)
        try:
            if selected.container == 'mp3':
                import lameenc
                encoder = lameenc.Encoder()
                encoder.set_bit_rate(selected.bitrate_kbps)
                encoder.set_in_sample_rate(target_rate)
                encoder.set_channels(1)
                encoder.set_quality(2)
                with open(temporary, 'wb') as handle:
                    for block in _mono_blocks(source):
                        handle.write(encoder.encode(_pcm16(resampler.process(block))))
                    handle.write(encoder.encode(_pcm16(resampler.flush())))
                    handle.write(encoder.flush())
            elif selected.container == 'wav':
                with wave.open(str(temporary), 'wb') as output:
                    output.setnchannels(1)
                    output.setsampwidth(2)
                    output.setframerate(target_rate)
                    for block in _mono_blocks(source):
                        output.writeframes(_pcm16(resampler.process(block)))
                    output.writeframes(_pcm16(resampler.flush()))
            else:
                raise ValueError(f'Unknown audio format: {selected.container}')
            temporary.replace(destination)
        except BaseException:
            temporary.unlink(missing_ok=True)
            raise
    return destination.stat().st_size


def decode_to_wav(source, destination):
    """Decode a saved MP3 (or copy a WAV) to 16-bit mono PCM WAV for the player.

    Uses the bundled miniaudio decoder, so playback of Library MP3s needs no system codec.
    Returns the duration in seconds.
    """
    source, destination = Path(source), Path(destination)
    if source.suffix.lower() == '.wav':
        if source.resolve() != destination.resolve():
            destination.write_bytes(source.read_bytes())
        with wave.open(str(destination), 'rb') as audio:
            return audio.getnframes() / audio.getframerate()
    import miniaudio
    rate = miniaudio.mp3_get_file_info(str(source)).sample_rate
    decoded = miniaudio.decode_file(str(source), output_format=miniaudio.SampleFormat.SIGNED16, nchannels=1, sample_rate=rate)
    with wave.open(str(destination), 'wb') as output:
        output.setnchannels(1)
        output.setsampwidth(2)
        output.setframerate(rate)
        output.writeframes(bytes(decoded.samples))
    return len(decoded.samples) / rate

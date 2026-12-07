"""Predictable narration destinations and descriptive, filesystem-safe names."""
from datetime import datetime
from pathlib import Path
import re
import shutil
import subprocess
import unicodedata
from urllib.parse import unquote, urlparse

from . import audioformats


def save_directory():
    music = Path.home() / 'Music'
    if shutil.which('xdg-user-dir'):
        try:
            result = subprocess.check_output(['xdg-user-dir', 'MUSIC'], text=True, timeout=3).strip()
            if result and Path(result).is_absolute() and Path(result) != Path.home():
                music = Path(result)
        except (OSError, subprocess.SubprocessError):
            pass
    return music / 'Runespeak'


def slug(value):
    value = unicodedata.normalize('NFKC', value).lower()
    return re.sub(r'[^\w]+', '-', value, flags=re.UNICODE).replace('_', '-').strip('-')


def filename(source='', text='', fallback='', suffix='.wav'):
    parsed = urlparse(source)
    if parsed.scheme in ('http', 'https') and parsed.hostname:
        host = parsed.hostname.removeprefix('www.')
        path = unquote(parsed.path).strip('/')
        path = re.sub(r'\.(?:html?|php|aspx?)$', '', path, flags=re.I)
        base = slug(host + '-' + path)
    elif parsed.scheme == 'file':
        base = slug(Path(unquote(parsed.path)).stem)
    else:
        base = slug(' '.join(text.split()[:10])) or slug(fallback)
    base = base[:110].rstrip('-') or datetime.now().strftime('reading-%Y-%m-%d-%H%M%S')
    return base + suffix


def unused_name(directory, name):
    candidate = Path(name)
    suffix = candidate.suffix or '.wav'
    number = 1
    while (directory / candidate).exists() or (directory / candidate.with_suffix('.json')).exists():
        number += 1
        candidate = Path(f'{Path(name).stem}-{number}{suffix}')
    return candidate.name

def save_target(path, selected):
    """Honor a typed .mp3/.wav suffix; otherwise append the chosen preset's suffix."""
    suffix = path.suffix.lower()
    if suffix == selected.suffix:
        return path, selected
    if suffix == '.wav':
        return path, audioformats.preset('wav-24k')
    if suffix == '.mp3':
        return path, audioformats.preset(audioformats.DEFAULT_PRESET)
    return path.with_name(path.name + selected.suffix), selected

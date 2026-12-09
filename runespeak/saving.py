"""Predictable narration destinations and descriptive, filesystem-safe names."""
from datetime import datetime
from pathlib import Path
import re
import shutil
import subprocess
import unicodedata
from urllib.parse import unquote, urlparse

from . import audioformats
from .platforms import is_macos, is_windows


def windows_music_folder():
    """The user's Music known folder, which can be moved (for example into OneDrive)."""
    import ctypes
    from ctypes import wintypes

    class GUID(ctypes.Structure):
        _fields_ = [('Data1', wintypes.DWORD), ('Data2', wintypes.WORD), ('Data3', wintypes.WORD), ('Data4', ctypes.c_ubyte * 8)]

    folder_id_music = GUID(0x4BD8D571, 0x6D19, 0x48D3, (ctypes.c_ubyte * 8)(0xBE, 0x97, 0x42, 0x22, 0x20, 0x08, 0x0E, 0x43))
    shell32, ole32 = ctypes.windll.shell32, ctypes.windll.ole32
    shell32.SHGetKnownFolderPath.argtypes = [ctypes.POINTER(GUID), wintypes.DWORD, wintypes.HANDLE, ctypes.POINTER(ctypes.c_void_p)]
    shell32.SHGetKnownFolderPath.restype = ctypes.c_long
    ole32.CoTaskMemFree.argtypes = [ctypes.c_void_p]
    pointer = ctypes.c_void_p()
    try:
        if shell32.SHGetKnownFolderPath(ctypes.byref(folder_id_music), 0, None, ctypes.byref(pointer)) == 0 and pointer.value:
            return Path(ctypes.wstring_at(pointer.value))
    finally:
        if pointer.value:
            ole32.CoTaskMemFree(pointer)
    return None


def xdg_music_folder():
    if not shutil.which('xdg-user-dir'):
        return None
    try:
        result = subprocess.check_output(['xdg-user-dir', 'MUSIC'], text=True, timeout=3).strip()
    except (OSError, subprocess.SubprocessError):
        return None
    folder = Path(result) if result else None
    return folder if folder and folder.is_absolute() and folder != Path.home() else None


def save_directory():
    """Music/Runespeak, honoring the desktop's own Music folder (XDG on Linux, Known Folders on Windows)."""
    music = None
    try:
        if is_windows():
            music = windows_music_folder()
        elif not is_macos():
            music = xdg_music_folder()
    except (OSError, AttributeError, ValueError):
        music = None
    return (music or Path.home() / 'Music') / 'Runespeak'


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

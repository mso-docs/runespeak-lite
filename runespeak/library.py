"""The Library: favorite clips, offline downloads and read progress, kept locally.

Everything lives under ``data_dir()/library``: ``library.sqlite3`` is the index and
``audio/`` holds clip and download audio in the user's chosen MP3/WAV preset.
Each item stores its text and per-passage durations, so playback highlights along
with the audio and never needs the network or the speech model.
"""
from dataclasses import dataclass, field
import json
from pathlib import Path
import shutil
import sqlite3
import time
import wave

from . import audioformats
from .core import combine
from .platforms import data_dir
from .saving import slug

SCHEMA = 1
CLIP, DOWNLOAD = 'clip', 'download'


@dataclass
class Item:
    id: int
    kind: str
    created: float
    label: str
    tags: list[str]
    text: str
    passages: list[dict]
    doc_key: str
    doc_name: str
    source: str
    position: int
    page: int | None
    audio: str
    format: str
    bytes: int

    @property
    def title(self):
        return self.label or self.doc_name or self.text[:60]

    @property
    def durations(self):
        return [float(part.get('duration', 0)) for part in self.passages]

    @property
    def seconds(self):
        return sum(self.durations)


@dataclass
class Progress:
    doc_key: str
    name: str = ''
    passages: int = 0
    read: int = 0
    finished: bool = False
    updated: float = 0.0

    @property
    def fraction(self):
        if self.finished:
            return 1.0
        return min(1.0, self.read / self.passages) if self.passages else 0.0


def library_dir():
    return data_dir() / 'library'


def passage_span(durations, start, end):
    """(start_seconds, end_seconds) of passages [start, end) from their durations."""
    begin = sum(max(0.0, value) for value in durations[:start])
    return begin, begin + sum(max(0.0, value) for value in durations[start:end])


def cut(source, destination, start_seconds, end_seconds):
    """Copy [start, end) seconds of a WAV into a new WAV."""
    with wave.open(str(source), 'rb') as original:
        rate = original.getframerate()
        first = min(original.getnframes(), max(0, int(round(start_seconds * rate))))
        last = min(original.getnframes(), max(first, int(round(end_seconds * rate))))
        original.setpos(first)
        with wave.open(str(destination), 'wb') as output:
            output.setparams(original.getparams())
            remaining = last - first
            while remaining:
                size = min(remaining, 65536)
                output.writeframes(original.readframes(size))
                remaining -= size


class Library:
    def __init__(self, root=None, clock=time.time):
        self.root = Path(root) if root else library_dir()
        self.audio_dir = self.root / 'audio'
        self.audio_dir.mkdir(parents=True, exist_ok=True)
        self.clock = clock
        self.db = sqlite3.connect(str(self.root / 'library.sqlite3'))
        self.db.row_factory = sqlite3.Row
        self.db.executescript('''
            CREATE TABLE IF NOT EXISTS meta (key TEXT PRIMARY KEY, value TEXT);
            CREATE TABLE IF NOT EXISTS items (
                id INTEGER PRIMARY KEY AUTOINCREMENT, kind TEXT NOT NULL, created REAL NOT NULL,
                label TEXT NOT NULL DEFAULT '', tags TEXT NOT NULL DEFAULT '', text TEXT NOT NULL,
                passages TEXT NOT NULL, doc_key TEXT NOT NULL DEFAULT '', doc_name TEXT NOT NULL DEFAULT '',
                source TEXT NOT NULL DEFAULT '', position INTEGER NOT NULL DEFAULT 0, page INTEGER,
                audio TEXT NOT NULL, format TEXT NOT NULL, bytes INTEGER NOT NULL DEFAULT 0);
            CREATE INDEX IF NOT EXISTS items_doc ON items (doc_key, kind);
            CREATE TABLE IF NOT EXISTS progress (
                doc_key TEXT PRIMARY KEY, name TEXT NOT NULL DEFAULT '', passages INTEGER NOT NULL DEFAULT 0,
                read INTEGER NOT NULL DEFAULT 0, finished INTEGER NOT NULL DEFAULT 0, updated REAL NOT NULL DEFAULT 0);
        ''')
        self.db.execute("INSERT OR IGNORE INTO meta VALUES ('schema', ?)", (str(SCHEMA),))
        self.db.commit()

    def close(self):
        self.db.close()

    # Items ---------------------------------------------------------------

    def _item(self, row):
        return Item(row['id'], row['kind'], row['created'], row['label'],
                    [tag for tag in row['tags'].split(',') if tag], row['text'], json.loads(row['passages']),
                    row['doc_key'], row['doc_name'], row['source'], row['position'], row['page'],
                    row['audio'], row['format'], row['bytes'])

    def add(self, kind, wav, passages, preset_key, doc_key='', doc_name='', source='', position=0,
            page=None, label='', tags=()):
        """Encode ``wav`` (the item's audio, 16-bit PCM) into the chosen preset and index it.

        ``passages`` is a list of {'text', 'duration'} covering exactly that audio.
        """
        if not passages:
            raise ValueError('Nothing to save: no passages were selected.')
        selected = audioformats.preset(preset_key)
        stem = slug(label or doc_name or passages[0]['text'][:40])[:60] or 'clip'
        name = f'{kind}-{int(self.clock() * 1000)}-{stem}{selected.suffix}'
        size = audioformats.export(wav, self.audio_dir / name, selected)
        text = ' '.join(part['text'] for part in passages)
        tags_text = ','.join(sorted({tag.strip().lower() for tag in tags if tag.strip()}))
        cursor = self.db.execute(
            'INSERT INTO items (kind, created, label, tags, text, passages, doc_key, doc_name, source, position, page, audio, format, bytes)'
            ' VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)',
            (kind, self.clock(), label.strip(), tags_text, text, json.dumps(passages), doc_key or '', doc_name, source,
             int(position), page, name, selected.key, size))
        self.db.commit()
        return self.get(cursor.lastrowid)

    def get(self, item_id):
        row = self.db.execute('SELECT * FROM items WHERE id = ?', (item_id,)).fetchone()
        return self._item(row) if row else None

    def items(self, query='', kind=None, offline_only=False):
        """Newest first. ``query`` matches text, label, tags or document name."""
        sql, args = 'SELECT * FROM items WHERE 1=1', []
        if kind:
            sql += ' AND kind = ?'
            args.append(kind)
        if offline_only:
            sql += " AND kind = 'download'"
        for word in query.split():
            sql += ' AND (text LIKE ? OR label LIKE ? OR tags LIKE ? OR doc_name LIKE ?)'
            args += [f'%{word}%'] * 4
        return [self._item(row) for row in self.db.execute(sql + ' ORDER BY created DESC, id DESC', args)]

    def audio_path(self, item):
        return self.audio_dir / item.audio

    def rename(self, item_id, label, tags=None):
        if tags is None:
            self.db.execute('UPDATE items SET label = ? WHERE id = ?', (label.strip(), item_id))
        else:
            tags_text = ','.join(sorted({tag.strip().lower() for tag in tags if tag.strip()}))
            self.db.execute('UPDATE items SET label = ?, tags = ? WHERE id = ?', (label.strip(), tags_text, item_id))
        self.db.commit()

    def delete(self, item_id):
        item = self.get(item_id)
        if item:
            self.audio_path(item).unlink(missing_ok=True)
            self.db.execute('DELETE FROM items WHERE id = ?', (item_id,))
            self.db.commit()

    def export(self, item_id, folder, text_format='md'):
        """Copy the audio and write its text beside it (.md with details, or plain .txt)."""
        item = self.get(item_id)
        folder = Path(folder)
        folder.mkdir(parents=True, exist_ok=True)
        stem = slug(item.title)[:80] or f'item-{item.id}'
        audio = folder / (stem + Path(item.audio).suffix)
        shutil.copyfile(self.audio_path(item), audio)
        if text_format == 'txt':
            document = folder / (stem + '.txt')
            document.write_text(item.text + '\n')
        else:
            document = folder / (stem + '.md')
            lines = [f'# {item.title}', '']
            if item.doc_name:
                where = f', page {item.page}' if item.page else f', passage {item.position + 1}'
                lines.append(f'Source: {item.doc_name}{where}')
            lines.append('Saved: ' + time.strftime('%Y-%m-%d %H:%M', time.localtime(item.created)))
            if item.tags:
                lines.append('Tags: ' + ', '.join(item.tags))
            lines += [f'Audio: {audio.name}', '', item.text, '']
            document.write_text('\n'.join(lines))
        return audio, document

    def storage_bytes(self, kind=None):
        sql = 'SELECT COALESCE(SUM(bytes), 0) FROM items' + (' WHERE kind = ?' if kind else '')
        return int(self.db.execute(sql, (kind,) if kind else ()).fetchone()[0])

    def bookmark_clips(self, doc_key):
        """Clips from this document by position, for listing beside its bookmarks."""
        return [item for item in self.items(kind=CLIP) if item.doc_key == doc_key]

    # Offline downloads -----------------------------------------------------

    def download_for(self, doc_key):
        row = self.db.execute("SELECT * FROM items WHERE kind = 'download' AND doc_key = ? ORDER BY id DESC", (doc_key,)).fetchone()
        return self._item(row) if row else None

    def partial_dir(self, doc_key):
        return self.root / 'partial' / doc_key

    def partial_count(self, doc_key):
        folder = self.partial_dir(doc_key)
        from .worker import complete_wav
        count = 0
        while complete_wav(folder / f'{count:05d}.wav'):
            count += 1
        return count

    def finish_download(self, doc_key, doc_name, source, texts, preset_key):
        """Assemble the passage WAVs of a finished download into one stored item."""
        folder = self.partial_dir(doc_key)
        parts = [folder / f'{index:05d}.wav' for index in range(len(texts))]
        from .timing import duration
        passages = [{'text': text, 'duration': duration(part) or 0} for text, part in zip(texts, parts)]
        combined = folder / 'combined.wav'
        combine(parts, combined)
        old = self.download_for(doc_key)
        item = self.add(DOWNLOAD, combined, passages, preset_key, doc_key, doc_name, source, 0)
        if old:
            self.delete(old.id)
        shutil.rmtree(folder, ignore_errors=True)
        return item

    def remove_download(self, doc_key):
        item = self.download_for(doc_key)
        freed = item.bytes if item else 0
        if item:
            self.delete(item.id)
        shutil.rmtree(self.partial_dir(doc_key), ignore_errors=True)
        return freed

    # Read state ---------------------------------------------------------------

    def progress(self, doc_key):
        row = self.db.execute('SELECT * FROM progress WHERE doc_key = ?', (doc_key,)).fetchone()
        if not row:
            return Progress(doc_key)
        return Progress(row['doc_key'], row['name'], row['passages'], row['read'], bool(row['finished']), row['updated'])

    def record_progress(self, doc_key, name, read, passages):
        """Furthest passage reached; reaching the last passage marks the document finished."""
        if not doc_key:
            return None
        current = self.progress(doc_key)
        read = max(current.read, min(int(read), int(passages)))
        finished = current.finished or (passages > 0 and read >= passages)
        self.db.execute('INSERT OR REPLACE INTO progress VALUES (?, ?, ?, ?, ?, ?)',
                        (doc_key, name or current.name, int(passages), read, int(finished), self.clock()))
        self.db.commit()
        return self.progress(doc_key)

    def set_finished(self, doc_key, finished, name=''):
        current = self.progress(doc_key)
        read = current.passages if finished else min(current.read, max(0, current.passages - 1))
        self.db.execute('INSERT OR REPLACE INTO progress VALUES (?, ?, ?, ?, ?, ?)',
                        (doc_key, name or current.name, current.passages, read, int(bool(finished)), self.clock()))
        self.db.commit()

    def documents(self):
        """Every document with progress or a download, most recent first."""
        return [Progress(row['doc_key'], row['name'], row['passages'], row['read'], bool(row['finished']), row['updated'])
                for row in self.db.execute('SELECT * FROM progress ORDER BY updated DESC')]

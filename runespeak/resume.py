"""Resume points, bookmarks and recaps, keyed by document content.

A document is identified by a hash of its normalized text, so a renamed or moved
PDF still finds its place. Positions are passage indexes (the same sentence-sized
passages that drive narration and highlighting) plus the passage text, so a small
edit that shifts passages can still be matched back.
"""
from dataclasses import dataclass
import hashlib
import json
import os
from pathlib import Path
import re
import time
import unicodedata
import urllib.error
import urllib.request

from .platforms import config_dir

MAX_DOCUMENTS = 300
RECAP_DEFAULTS = {'recap': True, 'recap_sentences': 3, 'recap_mode': 'last',
                  'recap_after_minutes': 2.0, 'summary': False, 'summary_url': '', 'summary_model': ''}
RECAP_MODES = ('last', 'paragraph')
SUMMARY_KEY_ENV = 'RUNESPEAK_SUMMARY_KEY'


def normalize(text):
    return ' '.join(unicodedata.normalize('NFKC', text or '').split())


def document_key(text):
    """Stable id for a document's content; empty text has no key."""
    value = normalize(text)
    return hashlib.sha256(value.encode('utf-8')).hexdigest()[:32] if value else None


def recap_settings(preferences):
    value = preferences.get('resume') if isinstance(preferences.get('resume'), dict) else {}
    settings = dict(RECAP_DEFAULTS)
    for key, default in RECAP_DEFAULTS.items():
        if key not in value or isinstance(value[key], bool) != isinstance(default, bool):
            continue
        try:
            settings[key] = type(default)(value[key])
        except (TypeError, ValueError):
            pass
    settings['recap_sentences'] = min(10, max(1, settings['recap_sentences']))
    settings['recap_after_minutes'] = min(24 * 60.0, max(0.0, settings['recap_after_minutes']))
    if settings['recap_mode'] not in RECAP_MODES:
        settings['recap_mode'] = 'last'
    return settings


def should_recap(away_seconds, settings):
    return bool(settings['recap']) and away_seconds is not None and away_seconds >= settings['recap_after_minutes'] * 60


def locate(passages, index, text):
    """Best passage index for a saved position after the passages may have shifted."""
    if 0 <= index < len(passages) and normalize(passages[index]) == normalize(text):
        return index
    wanted = normalize(text)
    if wanted:
        matches = [i for i, passage in enumerate(passages) if normalize(passage) == wanted]
        if matches:
            return min(matches, key=lambda i: abs(i - index))
    return min(max(0, index), max(0, len(passages) - 1)) if passages else 0


def paragraph_start(source, passages, index):
    """Index of the first passage of the paragraph that holds passage ``index``.

    Paragraphs are blank-line separated blocks of ``source``. Passages are located in
    order, so repeated sentences resolve to the right paragraph.
    """
    flat, starts = [], []
    for match in re.finditer(r'\S(?:.*?\S)?(?=\n\s*\n|\Z)', source or '', re.S):
        starts.append(len(' '.join(flat)) + (1 if flat else 0))
        flat.append(normalize(match.group(0)))
    joined = ' '.join(flat)
    cursor, offsets = 0, []
    for passage in passages[: index + 1]:
        found = joined.find(normalize(passage), cursor)
        offsets.append(found)
        if found >= 0:
            cursor = found + len(normalize(passage))
    if not offsets or offsets[-1] < 0:
        return index
    current = offsets[-1]
    paragraph = max((start for start in starts if start <= current), default=0)
    for i, offset in enumerate(offsets):
        if offset >= paragraph:
            return i
    return index


def recap_range(passages, index, settings, source=''):
    """(start, end) passages to replay before resuming at ``index`` (end exclusive)."""
    if not passages or index <= 0:
        return index, index
    index = min(index, len(passages))
    if settings['recap_mode'] == 'paragraph':
        start = paragraph_start(source, passages, min(index, len(passages) - 1))
        if start < index:
            return start, min(index, start + settings['recap_sentences'])
    return max(0, index - settings['recap_sentences']), index


def extractive_recap(passages, index, settings, source=''):
    start, end = recap_range(passages, index, settings, source)
    return ' '.join(passages[start:end]).strip()


def _sentences(text):
    return [part for part in re.split(r'(?<=[.!?])\s+', text.strip()) if part]


def faithful(summary, source):
    """Reject summaries that are long or bring in numbers or names not in the read text."""
    summary = normalize(summary)
    if not summary or len(_sentences(summary)) > 2 or len(summary.split()) > 60:
        return False
    lowered = source.lower()
    for number in re.findall(r'\d+(?:[.,]\d+)?', summary):
        if number not in source:
            return False
    words = summary.split()
    for position, word in enumerate(words):
        name = word.strip('.,;:!?"\'()[]“”‘’')
        starts_sentence = position == 0 or words[position - 1].endswith(('.', '!', '?'))
        if name[:1].isupper() and not starts_sentence and name.lower() not in lowered and name not in ('I',):
            return False
    return True


def summary_recap(read_text, settings, opener=urllib.request.urlopen, timeout=6.0):
    """A 1-2 sentence summary of text already read, from an OpenAI-compatible endpoint.

    Returns None when summaries are off, the endpoint is unreachable, or the reply
    fails the faithfulness check; callers then use the extractive recap.
    """
    url, model = settings.get('summary_url', '').strip(), settings.get('summary_model', '').strip()
    if not settings.get('summary') or not url or not model or not read_text.strip():
        return None
    excerpt = read_text.strip()[-6000:]
    body = json.dumps({'model': model, 'temperature': 0, 'max_tokens': 120, 'messages': [
        {'role': 'system', 'content': 'You write a recap for a listener returning to an audiobook. '
                                      'Summarize ONLY the passage you are given in one or two short sentences. '
                                      'Do not add names, numbers, events or conclusions that are not in the passage. '
                                      'Do not guess what happens next.'},
        {'role': 'user', 'content': excerpt}]}).encode()
    headers = {'Content-Type': 'application/json', 'User-Agent': 'runespeak-lite'}
    if os.environ.get(SUMMARY_KEY_ENV):
        headers['Authorization'] = 'Bearer ' + os.environ[SUMMARY_KEY_ENV]
    endpoint = url.rstrip('/') + ('' if url.rstrip('/').endswith('/chat/completions') else '/v1/chat/completions')
    try:
        with opener(urllib.request.Request(endpoint, data=body, headers=headers, method='POST'), timeout=timeout) as reply:
            text = json.loads(reply.read(65536))['choices'][0]['message']['content']
    except (OSError, ValueError, KeyError, IndexError, TypeError, urllib.error.URLError):
        return None
    text = normalize(re.sub(r'<think>.*?</think>', '', str(text), flags=re.S))
    return text if faithful(text, excerpt) else None


@dataclass
class Bookmark:
    passage: int
    text: str
    label: str = ''
    created: float = 0.0

    def title(self):
        return self.label or (self.text[:60] + ('…' if len(self.text) > 60 else ''))


class ResumeStore:
    """resume.json in the config folder: {key: {title, passage, text, saved, away, bookmarks}}."""

    def __init__(self, path=None, clock=time.time):
        self.path = Path(path) if path else config_dir() / 'resume.json'
        self.clock = clock
        self.data = self._load()

    def _load(self):
        try:
            value = json.loads(self.path.read_text())
            return value if isinstance(value, dict) else {}
        except (OSError, ValueError):
            return {}

    def flush(self):
        if len(self.data) > MAX_DOCUMENTS:
            keep = sorted(self.data, key=lambda key: self.data[key].get('saved', 0), reverse=True)[:MAX_DOCUMENTS]
            self.data = {key: self.data[key] for key in keep}
        self.path.parent.mkdir(parents=True, exist_ok=True)
        temporary = self.path.with_suffix('.tmp')
        temporary.write_text(json.dumps(self.data, indent=1) + '\n')
        temporary.replace(self.path)

    def entry(self, key):
        return self.data.get(key) if key else None

    def save_position(self, key, passage, text, title='', away=False):
        if not key:
            return
        entry = self.data.setdefault(key, {})
        entry.update({'passage': int(passage), 'text': text, 'saved': self.clock()})
        if title:
            entry['title'] = title
        if away:
            entry['away'] = self.clock()
        self.flush()

    def mark_back(self, key):
        entry = self.entry(key)
        if entry and entry.pop('away', None) is not None:
            self.flush()

    def away_seconds(self, key):
        entry = self.entry(key)
        if not entry:
            return None
        since = entry.get('away', entry.get('saved'))
        return max(0.0, self.clock() - since) if isinstance(since, (int, float)) else None

    def bookmarks(self, key):
        entry = self.entry(key) or {}
        marks = []
        for item in entry.get('bookmarks', []):
            try:
                marks.append(Bookmark(int(item['passage']), str(item['text']), str(item.get('label', '')), float(item.get('created', 0))))
            except (KeyError, TypeError, ValueError):
                continue
        return sorted(marks, key=lambda mark: mark.passage)

    def add_bookmark(self, key, passage, text, label='', title=''):
        if not key:
            raise ValueError('Open or paste a document before adding a bookmark.')
        entry = self.data.setdefault(key, {})
        if title:
            entry.setdefault('title', title)
        mark = Bookmark(int(passage), text, label.strip(), self.clock())
        marks = [item for item in entry.get('bookmarks', []) if item.get('passage') != mark.passage]
        marks.append(mark.__dict__)
        entry['bookmarks'] = marks
        self.flush()
        return mark

    def remove_bookmark(self, key, passage):
        entry = self.entry(key)
        if entry:
            entry['bookmarks'] = [item for item in entry.get('bookmarks', []) if item.get('passage') != passage]
            self.flush()


def text_from_passage(reading_text, passages, index):
    """The reading text starting at passage ``index`` (passages located in order)."""
    cursor, start = 0, None
    for position, passage in enumerate(passages[: index + 1]):
        words = passage.split()
        if not words:
            continue
        match = re.compile(r'\s+'.join(re.escape(word) for word in words)).search(reading_text, cursor)
        if not match:
            return None
        start, cursor = match.start(), match.end()
    return reading_text[start:] if start is not None else None

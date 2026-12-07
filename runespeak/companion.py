"""Desktop resume, bookmarks, recaps, the Library and offline downloads.

A mixin for ``App``: it reads the app's narration state (passages, playback
position, stream parts) and adds menus, an offer bar and a Library window.
Logic that does not need Tk lives in ``resume`` and ``library``.
"""
import json
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import threading
import time
import tkinter as tk
from tkinter import filedialog, messagebox, simpledialog, ttk
from urllib.parse import unquote, urlparse

from . import audioformats, library, resume
from .core import chunks, combine
from .narration import prepare_reading
from .platforms import hidden_window_flags, kill_tree, python_command

SAVE_EVERY_SECONDS = 15


def document_title(source, text):
    parsed = urlparse(source or '')
    if parsed.scheme == 'file':
        return Path(unquote(parsed.path)).name
    if parsed.scheme in ('http', 'https') and parsed.hostname:
        return parsed.hostname.removeprefix('www.') + unquote(parsed.path).rstrip('/')
    words = ' '.join((text or '').split()[:8])
    return words[:60] or 'Pasted text'


def split_tags(value):
    """'Key quote #exam #ch2' -> ('Key quote', ['exam', 'ch2'])."""
    tags = re.findall(r'#([\w-]+)', value or '')
    label = re.sub(r'\s*#[\w-]+', '', value or '').strip()
    return label, tags


class CompanionMixin:
    def init_companion(self, outer):
        self.doc_key = None
        self.display_pieces = []
        self.paused_at = None
        self.last_resume_save = 0.0
        self.pending_jump = None
        self.download_job = None
        self.library_window = None
        self._library = None
        try:
            self.resume_store = resume.ResumeStore()
        except OSError:
            self.resume_store = None
        self.offer = ttk.Frame(outer, style='Tome.TFrame')
        self.offer_text = tk.StringVar(master=self.root, value='')
        ttk.Label(self.offer, textvariable=self.offer_text, wraplength=640, style='Tome.TLabel').pack(side='left', fill='x', expand=True)
        self.offer_buttons = ttk.Frame(self.offer, style='Tome.TFrame')
        self.offer_buttons.pack(side='right')
        self.offer.grid(row=10, column=0, sticky='ew', pady=(8, 0))
        self.offer.grid_remove()
        self.root.bind('<FocusOut>', self.focus_lost, add='+')

    # State -----------------------------------------------------------------

    @property
    def library(self):
        if self._library is None:
            self._library = library.Library()
        return self._library

    def settings(self):
        return resume.recap_settings(self.preferences)

    def title(self):
        return document_title(self.url.get().strip(), self.text.get('1.0', 'end'))

    def follow_prepared(self, pieces):
        """Called by prepare_follow: remember which document these passages belong to."""
        self.display_pieces = list(pieces)
        self.doc_key = resume.document_key(self.text.get('1.0', 'end')) if pieces else None

    def current_passage(self):
        if self.follow_active is not None:
            return self.follow_active
        return None

    def remember(self, away=False):
        index = self.current_passage()
        if not self.resume_store or not self.doc_key or index is None or index >= len(self.display_pieces):
            return
        try:
            self.resume_store.save_position(self.doc_key, index, self.display_pieces[index], self.title(), away=away)
            self.library.record_progress(self.doc_key, self.title(), index, len(self.display_pieces))
        except OSError:
            pass
        self.last_resume_save = time.monotonic()

    def companion_tick(self):
        """From poll(): periodic saves while playing."""
        playing = self.player is not None and not self.paused
        if playing and time.monotonic() - self.last_resume_save > SAVE_EVERY_SECONDS:
            self.remember()

    def finished_document(self):
        if self.doc_key and self.display_pieces:
            try:
                self.library.record_progress(self.doc_key, self.title(), len(self.display_pieces), len(self.display_pieces))
                if self.resume_store:
                    self.resume_store.save_position(self.doc_key, 0, self.display_pieces[0], self.title())
            except OSError:
                pass
            self.refresh_library()

    def paused_now(self):
        self.paused_at = time.time()
        self.remember(away=True)

    def focus_lost(self, event=None):
        if event is not None and event.widget is not self.root and self.root.focus_get() is not None:
            return
        if self.player is not None or self.paused:
            if self.paused_at is None:
                self.paused_at = time.time()
            self.remember(away=True)

    # Offers: continue and recap -------------------------------------------

    def show_offer(self, message, actions):
        for child in self.offer_buttons.winfo_children():
            child.destroy()
        self.offer_text.set(message)
        for label, action in actions:
            ttk.Button(self.offer_buttons, text=label, style='Tome.TButton',
                       command=lambda action=action: (self.hide_offer(), action())).pack(side='left', padx=(8, 0))
        self.offer.grid()

    def hide_offer(self):
        self.offer.grid_remove()
        self.offer_text.set('')

    def offer_continue(self, text):
        """After a document loads: offer its saved place (or jump there if asked to)."""
        key = resume.document_key(text)
        if self.pending_jump and self.pending_jump[0] == key:
            _, position = self.pending_jump
            self.pending_jump = None
            self.root.after(50, lambda: self.continue_from(position, recap=False))
            return
        self.pending_jump = None
        entry = self.resume_store.entry(key) if self.resume_store else None
        if not entry or not entry.get('passage'):
            return
        quote = entry.get('text', '')
        quote = quote if len(quote) < 90 else quote[:87] + '…'
        away = self.resume_store.away_seconds(key)
        recap = resume.should_recap(away, self.settings())
        self.show_offer(f'Continue where you left off: “{quote}”',
                        [('Continue', lambda: self.continue_from(entry['passage'], recap=recap, text=quote)),
                         ('Start over', lambda: None)])

    def reading_text(self):
        return prepare_reading(self.text.get('1.0', 'end').strip(), self.include_backmatter.get()).text

    def continue_from(self, passage, recap=False, text=''):
        reading = self.reading_text()
        passages = chunks(reading)
        index = resume.locate(passages, passage, text or (passages[passage] if passage < len(passages) else ''))
        start = index
        if recap:
            start, _ = resume.recap_range(passages, index, self.settings(), reading)
            self.announce_recap(passages, index)
        override = resume.text_from_passage(reading, passages, start)
        if self.resume_store and self.doc_key:
            self.resume_store.mark_back(self.doc_key)
        if override:
            self.request_reading(override)

    def announce_recap(self, passages, index):
        """Show the extractive recap now; swap in a grounded summary if one arrives."""
        settings = self.settings()
        extract = resume.extractive_recap(passages, index, settings, self.reading_text())
        if not extract:
            return
        self.engine_notice.set('Recap: ' + extract)
        if settings['summary']:
            read = ' '.join(passages[:index])

            def work():
                summary = resume.summary_recap(read, settings)
                if summary:
                    self.events.put(('recap', summary))
            threading.Thread(target=work, daemon=True).start()

    def recap_before_resume(self):
        """From play(): True when it showed a recap offer instead of resuming."""
        if not self.paused or self.paused_at is None:
            return False
        away = time.time() - self.paused_at
        index = self.current_passage()
        if index is None or not resume.should_recap(away, self.settings()):
            return False
        self.paused_at = None
        start, _ = resume.recap_range(self.display_pieces, index, self.settings(), self.reading_text())
        if start >= index:
            return False
        extract = ' '.join(self.display_pieces[start:index])
        self.show_offer('Recap before you resume: ' + extract,
                        [('Replay recap', lambda: self.replay_from(start)), ('Resume', self.play)])
        self.announce_recap(self.display_pieces, index)
        return True

    def replay_from(self, passage):
        """Play again from an earlier passage using audio already generated."""
        playback = passage - self.playback_passage_offset
        if self.stream and 0 <= playback < len(self.stream.parts):
            self.stop_player()
            self.paused = False
            self.stream.cursor = playback
            self.stream.active = True
            self.next_section()
        elif self.audio and self.follow_durations and playback >= 0:
            self.stop_player()
            self.paused = False
            self.start_file(self.audio, seek=library.passage_span(self.follow_durations, 0, playback)[1])
        else:
            self.continue_from(passage)

    # Bookmarks ---------------------------------------------------------------

    def add_bookmark(self):
        index = self.current_passage()
        if index is None or not self.doc_key:
            self.status.set('Play a narration first; bookmarks mark the passage being read.')
            return
        label = simpledialog.askstring('Add bookmark', 'Label (optional):', parent=self.root)
        if label is None:
            return
        try:
            mark = self.resume_store.add_bookmark(self.doc_key, index, self.display_pieces[index], label, self.title())
            self.status.set(f'Bookmarked: {mark.title()}')
        except (OSError, ValueError, AttributeError) as exc:
            messagebox.showerror('Bookmark', str(exc))

    def build_bookmarks_menu(self, menu):
        menu.delete(0, 'end')
        menu.add_command(label='Add Bookmark…', command=self.add_bookmark)
        marks = self.resume_store.bookmarks(self.doc_key) if self.resume_store and self.doc_key else []
        if marks:
            menu.add_separator()
            for mark in marks:
                menu.add_command(label=f'{mark.passage + 1}. {mark.title()}', command=lambda mark=mark: self.continue_from(mark.passage, text=mark.text))
            remove = tk.Menu(menu, tearoff=False)
            for mark in marks:
                remove.add_command(label=mark.title(), command=lambda mark=mark: self.resume_store.remove_bookmark(self.doc_key, mark.passage))
            menu.add_cascade(label='Remove Bookmark', menu=remove)
        menu.add_separator()
        menu.add_command(label='Resume and Recap Settings…', command=self.recap_settings_dialog)

    def recap_settings_dialog(self):
        settings = self.settings()
        dialog = tk.Toplevel(self.root)
        dialog.title('Resume and recap')
        dialog.transient(self.root)
        frame = ttk.Frame(dialog, padding=16)
        frame.pack(fill='both', expand=True)
        enabled = tk.BooleanVar(master=dialog, value=settings['recap'])
        sentences = tk.IntVar(master=dialog, value=settings['recap_sentences'])
        minutes = tk.DoubleVar(master=dialog, value=settings['recap_after_minutes'])
        mode = tk.StringVar(master=dialog, value=settings['recap_mode'])
        summary = tk.BooleanVar(master=dialog, value=settings['summary'])
        url = tk.StringVar(master=dialog, value=settings['summary_url'])
        model = tk.StringVar(master=dialog, value=settings['summary_model'])
        ttk.Checkbutton(frame, text='Offer a recap before resuming', variable=enabled).grid(row=0, column=0, columnspan=2, sticky='w')
        ttk.Label(frame, text='Recap length (sentences)').grid(row=1, column=0, sticky='w', pady=4)
        ttk.Spinbox(frame, from_=1, to=10, textvariable=sentences, width=6).grid(row=1, column=1, sticky='w')
        ttk.Label(frame, text='Only after away for (minutes)').grid(row=2, column=0, sticky='w', pady=4)
        ttk.Spinbox(frame, from_=0, to=1440, increment=1, textvariable=minutes, width=6).grid(row=2, column=1, sticky='w')
        ttk.Radiobutton(frame, text='Replay the last sentences', value='last', variable=mode).grid(row=3, column=0, columnspan=2, sticky='w')
        ttk.Radiobutton(frame, text='Replay the paragraph opening', value='paragraph', variable=mode).grid(row=4, column=0, columnspan=2, sticky='w')
        ttk.Checkbutton(frame, text='Also show a 1 to 2 sentence summary from a model (falls back to the replay)', variable=summary).grid(row=5, column=0, columnspan=2, sticky='w', pady=(10, 0))
        ttk.Label(frame, text='OpenAI-compatible or Ollama URL').grid(row=6, column=0, sticky='w')
        ttk.Entry(frame, textvariable=url, width=36).grid(row=6, column=1, sticky='ew')
        ttk.Label(frame, text='Model name').grid(row=7, column=0, sticky='w')
        ttk.Entry(frame, textvariable=model, width=36).grid(row=7, column=1, sticky='ew')

        def save():
            try:
                self.preferences['resume'] = {'recap': enabled.get(), 'recap_sentences': int(sentences.get()),
                                              'recap_after_minutes': float(minutes.get()), 'recap_mode': mode.get(),
                                              'summary': summary.get(), 'summary_url': url.get().strip(), 'summary_model': model.get().strip()}
            except (tk.TclError, ValueError):
                messagebox.showerror('Resume and recap', 'Enter whole numbers for length and minutes.', parent=dialog)
                return
            self.preferences['resume'] = resume.recap_settings(self.preferences)
            self.save_preferences_quietly()
            dialog.destroy()
        ttk.Button(frame, text='Save', command=save).grid(row=8, column=1, sticky='e', pady=(12, 0))

    # Library clips --------------------------------------------------------------

    def selected_passages(self):
        """Passages covered by the Reader selection, or None."""
        try:
            first, last = self.reader.index('sel.first'), self.reader.index('sel.last')
        except tk.TclError:
            return None
        hits = [i for i, (start, end) in enumerate(self.follow_ranges)
                if self.reader.compare(end, '>', first) and self.reader.compare(start, '<', last)]
        return (hits[0], hits[-1] + 1) if hits else None

    def passage_audio(self, start, end, destination):
        """Write the audio for passages [start, end) to ``destination``; returns durations or None."""
        offset = self.playback_passage_offset
        first, last = start - offset, end - offset
        if first < 0:
            return None
        if self.stream and last <= len(self.stream.parts):
            parts = self.stream.parts[first:last]
            combine(parts, destination)
            return self.section_durations[first:last] if len(self.section_durations) >= last else None
        if self.audio and len(self.follow_durations) >= last:
            begin, finish = library.passage_span(self.follow_durations, first, last)
            library.cut(self.audio, destination, begin, finish)
            return self.follow_durations[first:last]
        return None

    def save_clip(self, scope='sentence'):
        if not self.display_pieces:
            self.status.set('Play a narration first, then save a favorite.')
            return
        if scope == 'selection':
            span = self.selected_passages()
            if not span:
                self.status.set('Select sentences in the Reader tab first.')
                return
        elif scope == 'all':
            span = (self.playback_passage_offset, len(self.display_pieces))
        else:
            index = self.current_passage()
            if index is None:
                self.status.set('Play or pause on a sentence to save it.')
                return
            span = (index, index + 1)
        answer = simpledialog.askstring('Save to Library', 'Label (optional). Add tags with #, for example: Key quote #exam', parent=self.root)
        if answer is None:
            return
        label, tags = split_tags(answer)
        wav = Path(self.temp.name) / f'clip-{time.time_ns()}.wav'
        durations = self.passage_audio(span[0], span[1], wav)
        if durations is None:
            self.status.set('That part has not been narrated yet. Play it first, then save it.')
            return
        passages = [{'text': self.display_pieces[i], 'duration': seconds} for i, seconds in zip(range(*span), durations)]
        try:
            item = self.library.add(library.CLIP, wav, passages, self.save_preset().key, self.doc_key or '', self.title(),
                                    self.url.get().strip(), span[0], label=label, tags=tags)
            self.status.set(f'Saved to Library: {item.title} ({audioformats.format_size(item.bytes)})')
            self.refresh_library()
        except (OSError, ValueError) as exc:
            messagebox.showerror('Save to Library', str(exc))
        finally:
            wav.unlink(missing_ok=True)

    def play_item(self, item):
        """Play a Library item fully offline, with read-along highlighting."""
        if self.busy:
            self.status.set('Stop the current job before playing from the Library.')
            return
        wav = Path(self.temp.name) / f'library-{item.id}-{time.time_ns()}.wav'
        try:
            audioformats.decode_to_wav(self.library.audio_path(item), wav)
        except Exception as exc:  # Missing or damaged file.
            messagebox.showerror('Library', f'Could not open this item: {exc}')
            return
        texts = [part['text'] for part in item.passages]
        context = texts and ('\n\n'.join(texts) if item.kind == library.CLIP else None)
        wav.with_suffix('.json').write_text(json.dumps({
            'text': ' '.join(texts), 'context_text': context or item.text, 'read_along': texts,
            'playback_passage_offset': 0, 'sections': item.passages, 'source': item.source}))
        if item.kind == library.DOWNLOAD and item.source:
            self.url.set(item.source)
        self.load_audio(wav)
        self.play()

    def go_to_source(self, item):
        parsed = urlparse(item.source or '')
        path = Path(unquote(parsed.path)) if parsed.scheme == 'file' else None
        if path is None or not path.exists():
            self.status.set('The source document is not available on this computer.')
            return
        self.pending_jump = (item.doc_key, item.position)
        self.replace_document([str(path)])

    def refresh_library(self):
        if self.library_window is not None:
            self.library_window.refresh()

    def open_library(self):
        if self.library_window is not None and self.library_window.window.winfo_exists():
            self.library_window.window.lift()
            return
        self.library_window = LibraryWindow(self)

    # Offline downloads -------------------------------------------------------------

    def download_current(self):
        if self.download_job:
            self.status.set('A download is already running.')
            return
        text = self.text.get('1.0', 'end').strip()
        key = resume.document_key(text)
        if not key:
            self.status.set('Open a document first, then download it for offline listening.')
            return
        texts = chunks(self.reading_text())
        title, source, preset = self.title(), self.url.get().strip(), self.save_preset().key
        folder = self.library.partial_dir(key)
        folder.mkdir(parents=True, exist_ok=True)
        engine, environment = self.engine_job()
        job_file = folder / 'job.json'
        job_file.write_text(json.dumps({'chunks': texts, 'directory': str(folder), 'voice': self.voice.get(), 'engine': engine, 'resume': True}))
        state = {'cancel': False, 'process': None, 'key': key}
        self.download_job = state

        def work():
            try:
                process = subprocess.Popen(python_command('runespeak.worker', job_file), stdout=subprocess.PIPE,
                                           stderr=subprocess.DEVNULL, text=True, creationflags=hidden_window_flags(), env=environment)
                state['process'] = process
                for line in process.stdout:
                    if line.strip().isdigit():
                        self.events.put(('download_progress', (int(line), len(texts), title)))
                code = process.wait()
                if state['cancel']:
                    self.events.put(('download_done', (False, 'Download paused. Choose Download again to resume.')))
                    return
                if code:
                    raise RuntimeError('Narration failed while downloading.')
                item = library.Library().finish_download(key, title, source, texts, preset)
                self.events.put(('download_done', (True, f'Downloaded for offline listening: {title} ({audioformats.format_size(item.bytes)})')))
            except Exception as exc:
                self.events.put(('download_done', (False, f'Download stopped: {exc}')))
        threading.Thread(target=work, daemon=True).start()
        done = self.library.partial_count(key)
        self.status.set(f'Downloading {title}: {done} of {len(texts)} passages…')

    def cancel_download(self):
        job = self.download_job
        if job:
            job['cancel'] = True
            if job['process'] is not None:
                kill_tree(job['process'])

    def remove_download(self, key=None):
        key = key or self.doc_key
        if key:
            freed = self.library.remove_download(key)
            self.status.set(f'Removed the offline copy, freeing {audioformats.format_size(freed)}.' if freed else 'No offline copy to remove.')
            self.refresh_library()

    def companion_event(self, kind, value):
        """poll() hands these events here; returns True when handled."""
        if kind == 'download_progress':
            count, total, title = value
            self.status.set(f'Downloading {title}: {count} of {total} passages…')
            if self.library_window is not None:
                self.library_window.progress.set(f'Downloading: {count} / {total}')
            return True
        if kind == 'download_done':
            self.download_job = None
            ok, message = value
            self.status.set(message)
            if self.library_window is not None:
                self.library_window.progress.set('')
            self.refresh_library()
            return True
        if kind == 'recap':
            self.engine_notice.set('Recap: ' + value)
            return True
        return False

    def build_library_menu(self, menu):
        menu.delete(0, 'end')
        menu.add_command(label='Open Library…', command=self.open_library)
        menu.add_separator()
        menu.add_command(label='Save Current Sentence', command=lambda: self.save_clip('sentence'))
        menu.add_command(label='Save Selected Sentences', command=lambda: self.save_clip('selection'))
        menu.add_command(label='Save Whole Narration', command=lambda: self.save_clip('all'))
        menu.add_separator()
        if self.download_job:
            menu.add_command(label='Cancel Download', command=self.cancel_download)
        else:
            menu.add_command(label='Download Document for Offline', command=self.download_current)
        menu.add_command(label='Remove Offline Copy', command=self.remove_download)
        if self.doc_key:
            finished = self.library.progress(self.doc_key).finished
            menu.add_command(label='Mark as Unread' if finished else 'Mark as Finished',
                             command=lambda: (self.library.set_finished(self.doc_key, not finished, self.title()), self.refresh_library()))


class LibraryWindow:
    """Browse, search, play, rename, delete and export favorites and downloads."""

    def __init__(self, app):
        self.app = app
        self.window = tk.Toplevel(app.root)
        self.window.title('Runespeak Library')
        self.window.geometry('860x560')
        self.window.minsize(640, 420)
        frame = ttk.Frame(self.window, padding=12)
        frame.pack(fill='both', expand=True)
        top = ttk.Frame(frame)
        top.pack(fill='x')
        self.query = tk.StringVar(master=self.window)
        self.view = tk.StringVar(master=self.window, value='all')
        ttk.Label(top, text='Search').pack(side='left')
        entry = ttk.Entry(top, textvariable=self.query)
        entry.pack(side='left', fill='x', expand=True, padx=6)
        entry.bind('<KeyRelease>', lambda event: self.refresh())
        for label, value in (('All', 'all'), ('Favorites', 'clip'), ('Offline / downloaded', 'download'), ('Documents', 'documents')):
            ttk.Radiobutton(top, text=label, value=value, variable=self.view, command=self.refresh).pack(side='left', padx=4)
        self.tree = ttk.Treeview(frame, columns=('done', 'title', 'source', 'length', 'size'), show='headings', height=12)
        for column, heading, width in (('done', '✓', 40), ('title', 'Title', 300), ('source', 'Source', 200), ('length', 'Length', 70), ('size', 'Size', 80)):
            self.tree.heading(column, text=heading)
            self.tree.column(column, width=width, stretch=column in ('title', 'source'))
        self.tree.pack(fill='both', expand=True, pady=8)
        self.tree.bind('<<TreeviewSelect>>', lambda event: self.show_text())
        self.tree.bind('<Double-1>', lambda event: self.play())
        self.text = tk.Text(frame, height=5, wrap='word')
        self.text.pack(fill='x')
        buttons = ttk.Frame(frame)
        buttons.pack(fill='x', pady=(8, 0))
        for label, action in (('Play', self.play), ('Go to source', self.source), ('Rename…', self.rename), ('Export…', self.export),
                              ('Delete', self.delete), ('Mark read / unread', self.toggle_read)):
            ttk.Button(buttons, text=label, command=action).pack(side='left', padx=(0, 6))
        self.storage = tk.StringVar(master=self.window)
        self.progress = tk.StringVar(master=self.window)
        footer = ttk.Frame(frame)
        footer.pack(fill='x', pady=(6, 0))
        ttk.Label(footer, textvariable=self.storage).pack(side='left')
        ttk.Label(footer, textvariable=self.progress).pack(side='right')
        self.refresh()

    def selected(self):
        chosen = self.tree.selection()
        return chosen[0] if chosen else None

    def item(self):
        key = self.selected()
        return self.app.library.get(int(key[1:])) if key and key.startswith('i') else None

    def refresh(self):
        lib = self.app.library
        self.tree.delete(*self.tree.get_children())
        view = self.view.get()
        if view == 'documents':
            for doc in lib.documents():
                offline = lib.download_for(doc.doc_key)
                size = audioformats.format_size(offline.bytes) if offline else ''
                mark = '✓' if doc.finished else f'{round(doc.fraction * 100)}%'
                self.tree.insert('', 'end', iid='d' + doc.doc_key, values=(mark, doc.name, 'offline' if offline else '', '', size))
        else:
            kind = None if view == 'all' else view
            for item in lib.items(self.query.get(), kind=kind):
                done = lib.progress(item.doc_key).finished if item.kind == library.DOWNLOAD else False
                tags = (' #' + ' #'.join(item.tags)) if item.tags else ''
                kind_label = '⬇ ' if item.kind == library.DOWNLOAD else '★ '
                self.tree.insert('', 'end', iid=f'i{item.id}', values=('✓' if done else '', kind_label + item.title + tags, item.doc_name,
                                                                       time.strftime('%M:%S', time.gmtime(item.seconds)), audioformats.format_size(item.bytes)))
        total, offline = lib.storage_bytes(), lib.storage_bytes(library.DOWNLOAD)
        self.storage.set(f'Library uses {audioformats.format_size(total) if total else "0 KB"} (offline: {audioformats.format_size(offline) if offline else "0 KB"})')

    def show_text(self):
        item = self.item()
        self.text.delete('1.0', 'end')
        if item:
            when = time.strftime('%Y-%m-%d', time.localtime(item.created))
            self.text.insert('1.0', f'{item.doc_name}, passage {item.position + 1}, saved {when}\n\n{item.text}')

    def play(self):
        item = self.item()
        if item:
            self.app.play_item(item)

    def source(self):
        item = self.item()
        if item:
            self.app.go_to_source(item)

    def rename(self):
        item = self.item()
        if not item:
            return
        current = item.label + ''.join(f' #{tag}' for tag in item.tags)
        answer = simpledialog.askstring('Rename', 'Label and #tags:', initialvalue=current, parent=self.window)
        if answer is not None:
            label, tags = split_tags(answer)
            self.app.library.rename(item.id, label, tags)
            self.refresh()

    def export(self):
        item = self.item()
        if not item:
            return
        folder = filedialog.askdirectory(parent=self.window, title='Export audio and text to…')
        if folder:
            audio, notes = self.app.library.export(item.id, folder)
            self.app.status.set(f'Exported {audio.name} and {notes.name}')

    def delete(self):
        key = self.selected()
        if not key:
            return
        if key.startswith('d'):
            self.app.remove_download(key[1:])
            return
        item = self.item()
        if item and messagebox.askyesno('Delete', f'Delete “{item.title}” and its audio?', parent=self.window):
            self.app.library.delete(item.id)
            self.refresh()

    def toggle_read(self):
        key = self.selected()
        if not key:
            return
        doc_key = key[1:] if key.startswith('d') else (self.item().doc_key if self.item() else '')
        if doc_key:
            lib = self.app.library
            lib.set_finished(doc_key, not lib.progress(doc_key).finished)
            self.refresh()

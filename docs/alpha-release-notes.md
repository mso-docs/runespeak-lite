Runespeak Lite 0.2.0a1 is an alpha for Linux, macOS, Windows and, new in this release, Android.

New in 0.2.0a1:
- **Android app.** Open a PDF or text file from the system picker (or Open with), tap a sentence to start there, play and pause, skip, change speed and save audio. Speech uses the phone's own text to speech, so it works offline; an optional Runespeak speech server on your network is used when reachable, and a dropped connection continues on the phone.
- **MP3 and WAV quality choices on every platform.** MP3 64, 96, 128 or 192 kbps and WAV 16, 22.05, 24 (native) or 44.1 kHz, all mono, each shown with an estimated size per minute. The choice is remembered; the default is MP3 96 kbps (about 720 KB a minute).
- **Bookmarks, resume and recap.** Your place is saved automatically per document; reopening offers Continue where you left off. Add labeled bookmarks and jump to them. After a longer pause, Play offers a short recap first; its length and waiting time are in Settings.
- **Library of favorites.** Save a sentence, a selection or a whole document with its audio, text, source and an optional label or #tags. Search, play with highlighting, jump back to the source, rename, export (audio plus .md or .txt) and delete, with storage use shown.
- **Offline downloads and read progress.** Download a document's full narration to play with no network, with progress, cancel and resume. Downloaded items show their size and a delete button; an Offline filter and total storage are in the Library. Documents show partial progress and a read checkmark, set automatically at the end or by hand.
- **Live mode (preview, off by default).** Ask questions about the document, explain a passage, define a term, or get a short grounded recap, answered only from the document and read aloud. It connects to a small model through an OpenAI-compatible or Ollama endpoint, which can run on the phone itself for fully offline use. One-tap model downloads are not in this release.
- **macOS Dock icon fix.** The icon now follows the macOS 26 icon grid, so the Dock no longer shows a white tile when the app is not active.

Downloads:
- `Runespeak-Lite-0.2.0a1-android.apk`: Android 8.0 or newer. Allow installs from your browser or file manager when asked.
- `Runespeak-Lite-0.2.0a1-macos-x86_64.dmg` (Intel) and `…-macos-aarch64.dmg` (Apple Silicon): open and drag to Applications. Ad-hoc signed and not notarized; the first time, Control-click the app and choose Open.
- `Runespeak-Lite-0.2.0a1-windows-x64-setup.exe` or the portable `.zip`: unsigned, so SmartScreen may ask you to choose More info, then Run anyway.
- The amd64 `.deb` for Ubuntu 24.04+ / Debian 12+: `sudo apt install ./runespeak-lite_0.2.0a1_amd64.deb`.
- SHA256SUMS files list checksums for the attached files.

Known limits: passage-level rather than word-level highlighting; scanned PDFs need the desktop app's OCR; Live mode needs a model you run yourself; first desktop use downloads the speech model. See README for details.

Earlier alpha notes (0.1.0a1):

Runespeak Lite is an early Linux alpha: an offline speaking tome powered by Phonon.

Included: webpage/Wikipedia and document reading, local OCR, streaming narration, selectable English/character voices, read-along highlighting, navigation and WAV export.

Downloads:
- The amd64 `.deb` is the desktop app installer for Ubuntu 24.04+ / Debian 12+. Install with `sudo apt install ./runespeak-lite_0.1.0a1_amd64.deb`, then open Runespeak Lite from Applications. First launch shows a setup window while downloading locked dependencies into your user account. No checkout or uv is required.
- The Linux source archive is an alternative alpha download. Extract it, install the Linux prerequisites from README, then run uv sync and the desktop/integration installers. Keep the extracted folder in place.
- The wheel and Python source distribution contain the app. Desktop installers and Firefox companion source are in the Linux source bundle.
- The unsigned Firefox ZIP is a development extension. Load temporarily through Firefox's about:debugging page; it is not Mozilla-signed.
- SHA256SUMS contains checksums for all attached artifacts.

The `.deb` installs system prerequisites through apt; its first launch and first model use require internet. It is not a fully offline bundled executable. Source installations require Python/uv and the documented Linux dependencies. Windows executables and AppImage are deferred. Model/voice files download on first use and are not bundled. No sample narrations or personal documents are included.

Known limits: passage-level rather than word-timestamp highlighting; heuristic reference filtering; imperfect OCR/complex PDF reading order; compositor-dependent file drops; generated-audio limits on seeking. See README for details.

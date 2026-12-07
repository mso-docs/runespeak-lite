import io
import json
from pathlib import Path
import tempfile
import unittest

from runespeak import resume


class Clock:
    def __init__(self, now=1000.0):
        self.now = now

    def __call__(self):
        return self.now


class KeyTests(unittest.TestCase):
    def test_key_ignores_whitespace_and_layout_not_content(self):
        self.assertEqual(resume.document_key('One  two\n\nthree.'), resume.document_key(' One two three. '))
        self.assertNotEqual(resume.document_key('One two three.'), resume.document_key('One two four.'))
        self.assertIsNone(resume.document_key('  \n'))


class StoreTests(unittest.TestCase):
    def setUp(self):
        self.folder = tempfile.TemporaryDirectory()
        self.path = Path(self.folder.name) / 'resume.json'
        self.clock = Clock()

    def tearDown(self):
        self.folder.cleanup()

    def test_position_survives_reload_and_tracks_time_away(self):
        store = resume.ResumeStore(self.path, self.clock)
        store.save_position('k', 7, 'Seventh sentence.', 'book.pdf', away=True)
        self.clock.now += 300
        again = resume.ResumeStore(self.path, self.clock)
        self.assertEqual(again.entry('k')['passage'], 7)
        self.assertEqual(again.entry('k')['title'], 'book.pdf')
        self.assertEqual(again.away_seconds('k'), 300)
        again.mark_back('k')
        self.assertNotIn('away', resume.ResumeStore(self.path, self.clock).entry('k'))

    def test_bookmarks_add_replace_list_remove(self):
        store = resume.ResumeStore(self.path, self.clock)
        store.add_bookmark('k', 9, 'Ninth.', 'Big idea')
        store.add_bookmark('k', 2, 'Second sentence that is long enough to be cut in a title for the list view.')
        store.add_bookmark('k', 9, 'Ninth.', 'Renamed')
        marks = resume.ResumeStore(self.path, self.clock).bookmarks('k')
        self.assertEqual([m.passage for m in marks], [2, 9])
        self.assertEqual(marks[1].title(), 'Renamed')
        self.assertTrue(marks[0].title().endswith('…'))
        store.remove_bookmark('k', 2)
        self.assertEqual([m.passage for m in store.bookmarks('k')], [9])
        with self.assertRaises(ValueError):
            store.add_bookmark(None, 1, 'x')

    def test_store_is_capped(self):
        store = resume.ResumeStore(self.path, self.clock)
        for number in range(resume.MAX_DOCUMENTS + 5):
            self.clock.now += 1
            store.save_position(f'k{number}', 1, 'x')
        self.assertEqual(len(store.data), resume.MAX_DOCUMENTS)
        self.assertNotIn('k0', store.data)

    def test_corrupt_file_starts_empty(self):
        self.path.write_text('{nope')
        self.assertEqual(resume.ResumeStore(self.path, self.clock).data, {})


class RecapTests(unittest.TestCase):
    passages = ['First one.', 'Second one.', 'Third one.', 'Fourth one.', 'Fifth one.']
    source = 'First one. Second one.\n\nThird one. Fourth one. Fifth one.'

    def test_settings_defaults_and_validation(self):
        settings = resume.recap_settings({'resume': {'recap_sentences': 99, 'recap_mode': 'odd', 'recap_after_minutes': 5, 'recap': 'yes'}})
        self.assertEqual(settings['recap_sentences'], 10)
        self.assertEqual(settings['recap_mode'], 'last')
        self.assertEqual(settings['recap_after_minutes'], 5.0)
        self.assertTrue(settings['recap'])  # a string is not a valid boolean; default kept
        self.assertEqual(resume.recap_settings({})['recap_sentences'], 3)

    def test_threshold(self):
        settings = resume.recap_settings({'resume': {'recap_after_minutes': 2}})
        self.assertFalse(resume.should_recap(119, settings))
        self.assertTrue(resume.should_recap(121, settings))
        self.assertFalse(resume.should_recap(None, settings))
        settings['recap'] = False
        self.assertFalse(resume.should_recap(9999, settings))

    def test_last_sentences_and_paragraph_opening(self):
        last = resume.recap_settings({'resume': {'recap_sentences': 2}})
        self.assertEqual(resume.recap_range(self.passages, 4, last), (2, 4))
        self.assertEqual(resume.extractive_recap(self.passages, 4, last), 'Third one. Fourth one.')
        self.assertEqual(resume.recap_range(self.passages, 0, last), (0, 0))
        paragraph = resume.recap_settings({'resume': {'recap_mode': 'paragraph', 'recap_sentences': 1}})
        self.assertEqual(resume.paragraph_start(self.source, self.passages, 4), 2)
        self.assertEqual(resume.extractive_recap(self.passages, 4, paragraph, self.source), 'Third one.')

    def test_locate_follows_shifted_passages(self):
        self.assertEqual(resume.locate(self.passages, 3, 'Fourth one.'), 3)
        self.assertEqual(resume.locate(['New.'] + self.passages, 3, 'Fourth one.'), 4)
        self.assertEqual(resume.locate(self.passages, 40, 'Missing.'), 4)


class SummaryTests(unittest.TestCase):
    read = 'Mara lit the lamps along the harbor road. The storm had taken three boats that spring.'
    settings = dict(resume.RECAP_DEFAULTS, summary=True, summary_url='http://127.0.0.1:9/', summary_model='any-model')

    def opener(self, content):
        def fake(request, timeout):
            self.request = request
            return io.BytesIO(json.dumps({'choices': [{'message': {'content': content}}]}).encode())
        return fake

    def test_grounded_summary_is_used(self):
        text = resume.summary_recap(self.read, self.settings, self.opener('Mara lit the harbor lamps after a storm took three boats.'))
        self.assertEqual(text, 'Mara lit the harbor lamps after a storm took three boats.')
        self.assertTrue(self.request.full_url.endswith('/v1/chat/completions'))
        self.assertIn(self.read, json.loads(self.request.data)['messages'][1]['content'])

    def test_invented_names_numbers_or_long_replies_fall_back(self):
        for reply in ('Mara met Captain Ortega by the harbor.', 'The storm took 7 boats.',
                      'One. Two. Three sentences.', 'word ' * 70):
            with self.subTest(reply=reply):
                self.assertIsNone(resume.summary_recap(self.read, self.settings, self.opener(reply)))

    def test_unreachable_or_off_returns_none(self):
        def down(request, timeout):
            raise OSError('refused')
        self.assertIsNone(resume.summary_recap(self.read, self.settings, down))
        self.assertIsNone(resume.summary_recap(self.read, dict(self.settings, summary=False), self.opener('x')))

    def test_reasoning_block_is_removed(self):
        text = resume.summary_recap(self.read, self.settings, self.opener('<think>hmm</think>Mara lit the lamps.'))
        self.assertEqual(text, 'Mara lit the lamps.')


if __name__ == '__main__':
    unittest.main()


class TextFromPassageTests(unittest.TestCase):
    def test_finds_repeated_passages_in_order(self):
        text = 'Again.\n\nMiddle part here.  Again.\nEnd.'
        passages = ['Again.', 'Middle part here.', 'Again.', 'End.']
        self.assertEqual(resume.text_from_passage(text, passages, 2), 'Again.\nEnd.')
        self.assertEqual(resume.text_from_passage(text, passages, 0), text)
        self.assertIsNone(resume.text_from_passage(text, ['Missing.'], 0))

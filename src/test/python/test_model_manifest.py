"""Tests of the manifest reader. They need no model package."""
import hashlib
import json
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / 'main/python/model_worker'))
import model_manifest as manifests

REVISION = 'a' * 40


class ManifestTest(unittest.TestCase):
    def load(self, document):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / 'models.json'
            path.write_text(document if isinstance(document, str) else json.dumps(document))
            return manifests.load(path)

    def hub(self, **changes):
        entry = dict(library='gliner', model='example/model', revision=REVISION, window=dict(size=250, overlap=50))
        entry.update(changes)
        return {key: value for key, value in entry.items() if value is not None}

    def test_entries_and_digest_come_from_the_file(self):
        text = json.dumps({'names': dict(library='spacy', model='en_example', version='1.2.3'),
                           'pii': self.hub(maxLabels=20)})
        manifest = self.load(text)
        self.assertEqual(hashlib.sha256(text.encode()).hexdigest(), manifest.digest)
        self.assertEqual(manifests.ModelEntry('names', 'spacy', 'en_example', '1.2.3', None, None, None),
                         manifest.entries['names'])
        self.assertEqual(manifests.ModelEntry('pii', 'gliner', 'example/model', None, REVISION,
                                              manifests.Window(250, 50), 20), manifest.entries['pii'])

    def test_the_shipped_manifest_loads(self):
        manifest = manifests.load()
        self.assertEqual({'spacy', 'medical', 'gliner'}, set(manifest.entries))
        self.assertEqual('transformers', manifest.entries['medical'].library)

    def test_a_hub_model_without_an_exact_revision_is_refused(self):
        for revision in [None, 'main', 'A' * 40, 'a' * 39]:
            with self.subTest(revision=revision), self.assertRaises(manifests.ManifestError):
                self.load({'pii': self.hub(revision=revision)})

    def test_a_window_that_cannot_advance_is_refused(self):
        windows = [None, dict(size=0, overlap=0), dict(size=10, overlap=10), dict(size=10, overlap=-1),
                   dict(size=True, overlap=0), dict(size=10), dict(size=10, overlap=2, extra=1)]
        for window in windows:
            with self.subTest(window=window), self.assertRaises(manifests.ManifestError):
                self.load({'pii': self.hub(window=window)})

    def test_entries_the_worker_cannot_run_are_refused(self):
        entries = [dict(library='other', model='x'), dict(library='spacy'), dict(library='spacy', model=' '),
                   dict(library='spacy', model='x', path='/tmp/model'), self.hub(maxLabels=0), 'spacy']
        for entry in entries:
            with self.subTest(entry=entry), self.assertRaises(manifests.ManifestError):
                self.load({'model': entry})
        with self.assertRaises(manifests.ManifestError):
            self.load([])


if __name__ == '__main__':
    unittest.main()

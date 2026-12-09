"""Tests of the download script with the model libraries replaced. They need no network."""
import os
import subprocess
import sys
import tempfile
import textwrap
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / 'main/python/model_worker'))
import download_models
import model_manifest as manifests

REVISION = 'c' * 40


class DownloadModelsTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.cache = Path(self.temp.name)
        self.hub = SimpleNamespace(snapshot_download=Mock())
        modules = patch.dict(sys.modules, huggingface_hub=self.hub)
        modules.start()
        self.addCleanup(modules.stop)
        environment = patch.dict(os.environ, {'PYTHONPATH': str(self.cache), 'TEST_MODEL_CACHE': str(self.cache),
                                              'HF_HUB_OFFLINE': '0', 'TRANSFORMERS_OFFLINE': '0'})
        environment.start()
        self.addCleanup(environment.stop)
        # Stands in for GLiNER. Like the real one, a load fetches a tokenizer that a later offline load needs.
        (self.cache / 'gliner.py').write_text(textwrap.dedent('''
            import os
            from pathlib import Path

            class GLiNER:
                @staticmethod
                def from_pretrained(model, revision, map_location):
                    assert (model, revision, map_location) == ('example/pii', 'c' * 40, 'cpu')
                    cache = Path(os.environ['TEST_MODEL_CACHE'])
                    offline = os.environ.get('HF_HUB_OFFLINE') == '1'
                    with (cache / 'loads').open('a') as loads:
                        loads.write('offline\\n' if offline else 'online\\n')
                    if offline:
                        assert os.environ['TRANSFORMERS_OFFLINE'] == '1'
                        if not (cache / 'tokenizer').is_file():
                            raise OSError('The tokenizer is not in the cache.')
                    elif not (cache / 'incomplete').exists():
                        (cache / 'tokenizer').touch()
        '''))

    def entry(self, library):
        return manifests.ModelEntry('key', library, 'example/pii', None, REVISION, manifests.Window(10, 2), None)

    def test_a_gliner_model_is_loaded_once_online_and_then_checked_offline(self):
        download_models.download_hub_model(self.entry('gliner'), 'test-token')
        self.hub.snapshot_download.assert_called_once_with('example/pii', revision=REVISION, token='test-token')
        self.assertEqual('online\noffline\n', (self.cache / 'loads').read_text())
        self.assertEqual('0', os.environ['HF_HUB_OFFLINE'])

    def test_a_cache_that_cannot_load_offline_fails_the_download(self):
        (self.cache / 'incomplete').touch()
        with self.assertRaises(subprocess.CalledProcessError):
            download_models.download_hub_model(self.entry('gliner'), None)

    def test_another_hub_model_is_fetched_at_its_revision_and_not_loaded(self):
        download_models.download_hub_model(self.entry('transformers'), None)
        self.hub.snapshot_download.assert_called_once_with('example/pii', revision=REVISION, token=None)
        self.assertFalse((self.cache / 'loads').exists())

    def test_a_spacy_model_with_a_version_is_fetched_at_that_version(self):
        cli = SimpleNamespace(download=Mock())
        with patch.dict(sys.modules, {'spacy': SimpleNamespace(cli=cli), 'spacy.cli': cli}):
            download_models.download_spacy_model(
                manifests.ModelEntry('names', 'spacy', 'en_example', '1.2.3', None, None, None))
        cli.download.assert_called_once_with('en_example-1.2.3', direct=True)


if __name__ == '__main__':
    unittest.main()

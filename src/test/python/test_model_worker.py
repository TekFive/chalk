"""Tests of the worker with the model libraries replaced. They need no model package and no weights."""
import hashlib
import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock, call, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / 'main/python/model_worker'))
import model_manifest as manifests
import model_worker as worker

SCRIPT = Path(worker.__file__)
SECRET = 'SECRET-TEXT'


def entry(library='transformers', key='medical', size=12, overlap=5, max_labels=None):
    return manifests.ModelEntry(key, library, 'approved', None, 'f' * 40, manifests.Window(size, overlap), max_labels)


def libraries(cuda=False):
    return {'torch': SimpleNamespace(cuda=SimpleNamespace(is_available=lambda: cuda)),
            'transformers': SimpleNamespace(pipeline=Mock()),
            'gliner': SimpleNamespace(GLiNER=SimpleNamespace(from_pretrained=Mock()))}


class FakeRunner:
    def __init__(self, model_entry):
        self.entry = model_entry
        self.calls = []

    def analyze(self, text, labels, threshold):
        self.calls.append((text, labels, threshold))
        if text == 'fail':
            raise ValueError(SECRET)
        return [{'start': 0, 'end': len(text), 'label': 'PERSON', 'score': .85}]


class ProcessTest(unittest.TestCase):
    def run_worker(self, manifest_text, lines):
        with tempfile.TemporaryDirectory() as directory:
            manifest = Path(directory) / 'models.json'
            manifest.write_text(manifest_text)
            result = subprocess.run([sys.executable, str(SCRIPT), '--manifest', str(manifest)],
                                    input=''.join(line + '\n' for line in lines).encode(),
                                    capture_output=True, timeout=20)
        return result, [json.loads(line) for line in result.stdout.decode().splitlines()]

    def test_ready_line_carries_the_manifest_digest(self):
        text = json.dumps({'names': dict(library='spacy', model='en_example')})
        result, answers = self.run_worker(text, [json.dumps(dict(version=1, close=True))])
        self.assertEqual(0, result.returncode)
        digest = hashlib.sha256(text.encode()).hexdigest()
        self.assertEqual([dict(version=1, ready=True, manifestDigest=digest)], answers)

    def test_a_manifest_that_cannot_be_used_is_reported_without_its_contents(self):
        result, answers = self.run_worker(json.dumps({SECRET: dict(library='other', model=SECRET)}), [])
        self.assertEqual(1, result.returncode)
        self.assertEqual([dict(version=1, ready=False, errorCode='INITIALIZATION_FAILED')], answers)
        self.assertNotIn(SECRET.encode(), result.stdout + result.stderr)

    def test_lines_that_are_not_requests_get_an_answer_each(self):
        text = json.dumps({'names': dict(library='spacy', model='en_example')})
        request = dict(version=1, requestId='r1', model='absent', candidateThreshold=.3, labels=[], units=[])
        result, answers = self.run_worker(text, ['not json', '[1]', '', json.dumps(request)])
        self.assertEqual(0, result.returncode)
        self.assertEqual([dict(version=1, requestId=None, error='ProtocolError'),
                          dict(version=1, requestId=None, error='ProtocolError'),
                          dict(version=1, requestId='r1', error='ProtocolError')], answers[1:])


class SessionTest(unittest.TestCase):
    def session(self, library='spacy'):
        return worker.WorkerSession(manifests.Manifest('digest', {'names': entry(library, 'names')}))

    def request(self, *texts):
        units = [dict(unitId=index, text=text) for index, text in enumerate(texts or ['hello'])]
        return dict(version=1, requestId='test', model='names', candidateThreshold=.3, labels=['person'], units=units)

    def test_a_model_is_loaded_once_and_given_each_text(self):
        session = self.session()
        with patch.dict(worker.RUNNERS, {'spacy': FakeRunner}):
            first = session.handle(self.request('hello', '', 'again'))
            second = session.handle(self.request('other'))
        self.assertEqual([dict(start=0, end=5, label='PERSON', score=.85, unitId=0),
                          dict(start=0, end=5, label='PERSON', score=.85, unitId=2)], first['results'])
        self.assertEqual([], first['failedUnits'])
        self.assertEqual(5, second['results'][0]['end'])
        self.assertEqual([('hello', ['person'], .3), ('again', ['person'], .3), ('other', ['person'], .3)],
                         session._runners['names'].calls)

    def test_a_unit_that_fails_is_listed_by_error_class_only(self):
        session = self.session()
        with patch.dict(worker.RUNNERS, {'spacy': FakeRunner}):
            answer = session.handle(self.request('fail', 'hello'))
        self.assertEqual([dict(unitId=0, error='ValueError')], answer['failedUnits'])
        self.assertEqual([1], [result['unitId'] for result in answer['results']])
        self.assertNotIn(SECRET, json.dumps(answer))

    def test_a_model_that_cannot_load_is_reported_by_error_class_only(self):
        session = self.session()
        with patch.dict(worker.RUNNERS, {'spacy': Mock(side_effect=MemoryError(SECRET))}):
            answer = session.handle(self.request())
        self.assertEqual(dict(version=1, requestId='test', error='MemoryError'), answer)

    def test_requests_that_are_not_well_formed_are_declined(self):
        changes = [('version', 2), ('requestId', ''), ('model', None), ('model', 'absent'), ('labels', [1]),
                   ('candidateThreshold', True), ('candidateThreshold', -1), ('candidateThreshold', 2),
                   ('candidateThreshold', float('nan')), ('units', None),
                   ('units', [dict(unitId=True, text='x')]), ('units', [dict(unitId=0, text=42)])]
        for key, value in changes:
            with self.subTest(key=key, value=value), patch.dict(worker.RUNNERS, {'spacy': FakeRunner}):
                request = self.request()
                request[key] = value
                self.assertEqual('ProtocolError', self.session().handle(request)['error'])


class RunnerTest(unittest.TestCase):
    def test_spacy_reports_entities_at_its_fixed_score(self):
        runner = worker.SpacyRunner.__new__(worker.SpacyRunner)
        runner._nlp = lambda text: SimpleNamespace(ents=[SimpleNamespace(start_char=0, end_char=3, label_='PERSON')])
        self.assertEqual([dict(start=0, end=3, label='PERSON', score=.85)], runner.analyze('Ada', [], .85))
        self.assertEqual([], runner.analyze('Ada', [], .9))

    def test_transformers_loads_the_pinned_revision_and_strips_label_prefixes(self):
        modules = libraries()
        factory = modules['transformers'].pipeline
        factory.return_value.return_value = [dict(start=2, end=5, entity_group='B-PER', score=.7),
                                             dict(start=2, end=5, entity='I-PER', score=.2)]
        with patch.dict(sys.modules, modules):
            runner = worker.TransformersRunner(entry())
            results = runner.analyze('😀 Ada', [], .6)
            self.assertEqual([], runner.analyze('😀 Ada', [], .8))
        factory.assert_called_once_with('token-classification', model='approved', tokenizer='approved',
                                        revision='f' * 40, aggregation_strategy='simple', device=-1)
        self.assertEqual([dict(start=2, end=5, label='PER', score=.7)], results)

    def test_transformers_uses_a_gpu_when_there_is_one(self):
        modules = libraries(cuda=True)
        with patch.dict(sys.modules, modules):
            worker.TransformersRunner(entry())
        self.assertEqual(0, modules['transformers'].pipeline.call_args.kwargs['device'])

    def test_gliner_loads_the_pinned_revision_and_looks_for_the_request_labels(self):
        modules = libraries(cuda=True)
        factory = modules['gliner'].GLiNER.from_pretrained
        model = factory.return_value
        model.predict_entities.return_value = [dict(start=0, end=3, label='person', score=.7)]
        with patch.dict(sys.modules, modules):
            runner = worker.GlinerRunner(entry('gliner', 'gliner'))
            results = runner.analyze('Ada', ['person', 'address'], .6)
        factory.assert_called_once_with('approved', revision='f' * 40, map_location='cuda')
        self.assertEqual([call(text='Ada', labels=['person', 'address'], flat_ner=True, threshold=.6,
                               multi_label=False)], model.predict_entities.call_args_list)
        self.assertEqual([dict(start=0, end=3, label='person', score=.7)], results)

    def test_gliner_declines_no_labels_and_too_many(self):
        with patch.dict(sys.modules, libraries()):
            runner = worker.GlinerRunner(entry('gliner', 'gliner', max_labels=2))
        with self.assertRaises(worker.ProtocolError):
            runner.analyze('hello', [], .3)
        with self.assertRaises(worker.ProtocolError):
            runner.analyze('hello', ['a', 'b', 'c'], .3)

    def test_windows_break_between_words_and_count_code_points(self):
        window = manifests.Window(12, 5)
        self.assertEqual([(0, '😀 Alice Brown'), (13, ' lives here')],
                         list(worker.text_windows('😀 Alice Brown lives here', window)))
        self.assertEqual([], list(worker.text_windows('', window)))
        self.assertEqual([(0, 'longunbrokenword')], list(worker.text_windows('longunbrokenword', window)))

    def test_positions_in_a_later_window_are_moved_to_the_whole_text(self):
        modules = libraries()
        predictions = modules['transformers'].pipeline.return_value
        predictions.side_effect = [[dict(start=7, end=12, entity_group='PERSON', score=.7)],
                                   [dict(start=1, end=6, entity_group='PERSON', score=.8)]]
        with patch.dict(sys.modules, modules):
            results = worker.TransformersRunner(entry(size=12, overlap=6)).analyze('😀 Alex Brown here', [], .3)
        self.assertEqual([call('😀 Alex Brown'), call(' Brown here')], predictions.call_args_list)
        self.assertEqual([dict(start=7, end=12, label='PERSON', score=.7),
                          dict(start=7, end=12, label='PERSON', score=.8)], results)

    def test_a_failure_in_a_later_window_drops_what_the_earlier_one_found(self):
        cases = [(worker.TransformersRunner, 'transformers'), (worker.GlinerRunner, 'gliner')]
        for runner_class, library in cases:
            modules = libraries()
            failure = ValueError(SECRET)
            modules['transformers'].pipeline.return_value.side_effect = [
                [dict(start=2, end=6, entity_group='PERSON', score=.8)], failure]
            modules['gliner'].GLiNER.from_pretrained.return_value.predict_entities.side_effect = [
                [dict(start=2, end=6, label='person', score=.8)], failure]
            with self.subTest(library=library), patch.dict(sys.modules, modules):
                session = worker.WorkerSession(manifests.Manifest('digest', {'m': entry(library, 'm', 12, 6)}))
                with patch.dict(worker.RUNNERS, {library: runner_class}):
                    answer = session.handle(dict(version=1, requestId='test', model='m', candidateThreshold=.3,
                                                 labels=['person'], units=[dict(unitId=0, text='😀 Alex Brown here')]))
                self.assertEqual([], answer['results'])
                self.assertEqual([dict(unitId=0, error='ValueError')], answer['failedUnits'])

    def test_a_prediction_that_makes_no_sense_fails_the_unit(self):
        invalid = [None, [None], [dict(start=-1, end=2, entity_group='PER', score=.7)],
                   [dict(start=0, end=4, entity_group='PER', score=.7)],
                   [dict(start=True, end=2, entity_group='PER', score=.7)],
                   [dict(start=0, end=2, entity_group='PER', score=float('nan'))],
                   [dict(start=0, end=2, entity_group='', score=.7)]]
        for predictions in invalid:
            with self.subTest(predictions=predictions):
                modules = libraries()
                modules['transformers'].pipeline.return_value.return_value = predictions
                with patch.dict(sys.modules, modules):
                    runner = worker.TransformersRunner(entry())
                    with self.assertRaises((TypeError, ValueError)):
                        runner.analyze('Ada', [], .3)


if __name__ == '__main__':
    unittest.main()

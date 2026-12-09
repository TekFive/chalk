#!/usr/bin/env python3
"""Runs language models for the Kotlin classification pipeline.

One process stays up and speaks JSON lines: one request per line read, one answer per line written. A request
names one model by its key in the manifest. Models load on first use and stay loaded while the process lives.

    {"version": 1, "requestId": "...", "model": "gliner", "candidateThreshold": 0.3,
     "labels": ["person"], "units": [{"unitId": 7, "text": "..."}]}
    ->
    {"version": 1, "requestId": "...", "results": [{"unitId": 7, "start": 0, "end": 4, "label": "person",
     "score": 0.9}], "failedUnits": []}

Positions count Unicode code points, which is how Python indexes text. The Kotlin side converts them.

The text examined is protected data. It leaves this process only as positions and labels in an answer. An error
is reported by its class name, never its message, and logging carries counts, keys, and durations only.
"""

from __future__ import annotations

import argparse
import json
import logging
import math
import os
import sys
import time
from collections.abc import Iterator
from numbers import Integral
from typing import Any

try:
    from . import model_manifest
except ImportError:  # Run as a script: the script's directory is on sys.path.
    import model_manifest

PROTOCOL_VERSION = 1
INITIALIZATION_FAILED = "INITIALIZATION_FAILED"

# spaCy gives no confidence, so every entity it finds is reported with this score.
SPACY_SCORE = 0.85

# Joins the pieces of one entity that a token model labels word by word.
AGGREGATION = "simple"
LABEL_PREFIXES = ("B-", "I-", "U-", "L-")
WORD_BOUNDARIES = (" ", "\n")

log = logging.getLogger("model_worker")


class ProtocolError(Exception):
    """A request the worker cannot serve. The message is fixed text."""


class SpacyRunner:
    def __init__(self, entry: model_manifest.ModelEntry) -> None:
        import spacy

        self._nlp = spacy.load(entry.model)

    def analyze(self, text: str, labels: list[str], threshold: float) -> list[dict[str, Any]]:
        if SPACY_SCORE < threshold:
            return []
        doc = self._nlp(text)
        return [
            {"start": entity.start_char, "end": entity.end_char, "label": entity.label_, "score": SPACY_SCORE}
            for entity in doc.ents
        ]


class TransformersRunner:
    """A token-classification model with a fixed set of labels."""

    def __init__(self, entry: model_manifest.ModelEntry) -> None:
        import torch
        from transformers import pipeline

        self._window = _window_of(entry)
        self._pipeline = pipeline(
            "token-classification",
            model=entry.model,
            tokenizer=entry.model,
            revision=entry.revision,
            aggregation_strategy=AGGREGATION,
            device=0 if torch.cuda.is_available() else -1,
        )

    def analyze(self, text: str, labels: list[str], threshold: float) -> list[dict[str, Any]]:
        results = []
        for offset, piece in text_windows(text, self._window):
            predictions = self._pipeline(piece)
            if not isinstance(predictions, list):
                raise TypeError("Unexpected model output.")
            for prediction in predictions:
                if not isinstance(prediction, dict):
                    raise TypeError("Unexpected prediction.")
                label = prediction.get("entity_group") or prediction.get("entity")
                if isinstance(label, str) and label.startswith(LABEL_PREFIXES):
                    label = label[2:]
                result = prediction_result(prediction, label, offset, len(piece))
                if result["score"] >= threshold:
                    results.append(result)
        return results


class GlinerRunner:
    """A model that looks for whatever labels the request gives it."""

    def __init__(self, entry: model_manifest.ModelEntry) -> None:
        import torch
        from gliner import GLiNER

        self._window = _window_of(entry)
        self._max_labels = entry.max_labels
        device = "cuda" if torch.cuda.is_available() else "cpu"
        self._model = GLiNER.from_pretrained(entry.model, revision=entry.revision, map_location=device)

    def analyze(self, text: str, labels: list[str], threshold: float) -> list[dict[str, Any]]:
        if not labels:
            raise ProtocolError("This model needs at least one label.")
        if self._max_labels is not None and len(labels) > self._max_labels:
            raise ProtocolError("The request has more labels than this model takes.")
        results = []
        for offset, piece in text_windows(text, self._window):
            predictions = self._model.predict_entities(
                text=piece, labels=labels, flat_ner=True, threshold=threshold, multi_label=False,
            )
            if not isinstance(predictions, list):
                raise TypeError("Unexpected model output.")
            for prediction in predictions:
                if not isinstance(prediction, dict):
                    raise TypeError("Unexpected prediction.")
                result = prediction_result(prediction, prediction.get("label"), offset, len(piece))
                if result["score"] >= threshold:
                    results.append(result)
        return results


RUNNERS = {
    model_manifest.SPACY: SpacyRunner,
    model_manifest.TRANSFORMERS: TransformersRunner,
    model_manifest.GLINER: GlinerRunner,
}


def _window_of(entry: model_manifest.ModelEntry) -> model_manifest.Window:
    if entry.window is None:
        raise ProtocolError("The model has no window in the manifest.")
    return entry.window


def text_windows(text: str, window: model_manifest.Window) -> Iterator[tuple[int, str]]:
    """Cuts text into overlapping pieces that begin and end between words.

    A model reads a limited length. The overlap lets something that straddles the end of one piece be found
    whole in the next. Each piece comes with the position it starts at in the text.
    """
    start = 0
    while start < len(text):
        end = min(start + window.size, len(text))
        while end < len(text) and text[end] not in WORD_BOUNDARIES:
            end += 1
        yield start, text[start:end]
        if end == len(text):
            return
        start = end - window.overlap
        while start < end and text[start] not in WORD_BOUNDARIES:
            start += 1


def prediction_result(prediction: dict[str, Any], label: Any, offset: int, length: int) -> dict[str, Any]:
    """Checks one thing a model reported and moves its positions from the piece to the whole text."""
    start, end = prediction.get("start"), prediction.get("end")
    if not _is_position(start) or not _is_position(end):
        raise TypeError("A prediction's positions are not whole numbers.")
    if not 0 <= start < end <= length:
        raise ValueError("A prediction's positions are outside the text the model was given.")
    if not isinstance(label, str) or not label.strip():
        raise ValueError("A prediction has no label.")
    score = float(prediction["score"])
    if not math.isfinite(score) or not 0.0 <= score <= 1.0:
        raise ValueError("A prediction's score is not between zero and one.")
    return {"start": int(start) + offset, "end": int(end) + offset, "label": label, "score": score}


def _is_position(value: Any) -> bool:
    # numpy integers count, and booleans do not.
    return isinstance(value, Integral) and not isinstance(value, bool)


class WorkerSession:
    """The manifest and the models loaded so far, one per manifest key."""

    def __init__(self, manifest: model_manifest.Manifest) -> None:
        self._manifest = manifest
        self._runners: dict[str, Any] = {}

    def handle(self, request: dict[str, Any]) -> dict[str, Any]:
        request_id = request.get("requestId")
        try:
            return self._analyze(request)
        except Exception as exc:  # noqa: BLE001 - every failure has to become an answer line
            log.warning("A request failed: %s", type(exc).__name__)
            return {"version": PROTOCOL_VERSION, "requestId": request_id, "error": type(exc).__name__}

    def _analyze(self, request: dict[str, Any]) -> dict[str, Any]:
        if request.get("version") != PROTOCOL_VERSION:
            raise ProtocolError("Unsupported protocol version.")
        request_id = request.get("requestId")
        if not isinstance(request_id, str) or not request_id:
            raise ProtocolError("A request needs a text 'requestId'.")
        model_key = request.get("model")
        if not isinstance(model_key, str) or not model_key:
            raise ProtocolError("A request needs a text 'model'.")
        threshold = request.get("candidateThreshold")
        if not isinstance(threshold, (int, float)) or isinstance(threshold, bool):
            raise ProtocolError("A request needs a numeric 'candidateThreshold'.")
        if not 0.0 <= threshold <= 1.0:
            raise ProtocolError("The candidate threshold must be between zero and one.")
        labels = request.get("labels")
        if not isinstance(labels, list) or not all(isinstance(label, str) for label in labels):
            raise ProtocolError("A request needs a list of text 'labels'.")
        units = parse_units(request.get("units"))

        runner = self._runner(model_key)
        results: list[dict[str, Any]] = []
        failed_units: list[dict[str, Any]] = []
        started = time.monotonic()

        for unit_id, text in units:
            if not text:
                continue
            try:
                unit_results = runner.analyze(text, labels, float(threshold))
            except Exception as exc:  # noqa: BLE001 - one unit failing is part of the answer, not a crash
                # Whatever the model found before it failed is dropped, so a unit is never half examined.
                failed_units.append({"unitId": unit_id, "error": type(exc).__name__})
                continue
            for result in unit_results:
                result["unitId"] = unit_id
                results.append(result)

        log.info(
            "model=%s units=%d results=%d failed=%d ms=%d",
            model_key,
            len(units),
            len(results),
            len(failed_units),
            int((time.monotonic() - started) * 1000),
        )
        return {
            "version": PROTOCOL_VERSION,
            "requestId": request_id,
            "results": results,
            "failedUnits": failed_units,
        }

    def _runner(self, model_key: str) -> Any:
        runner = self._runners.get(model_key)
        if runner is not None:
            return runner

        entry = self._manifest.entries.get(model_key)
        if entry is None:
            raise ProtocolError("The manifest has no model with this key.")

        started = time.monotonic()
        runner = RUNNERS[entry.library](entry)
        log.info("Loaded model %s in %d ms", model_key, int((time.monotonic() - started) * 1000))
        self._runners[model_key] = runner
        return runner


def parse_units(value: Any) -> list[tuple[int, str]]:
    if not isinstance(value, list):
        raise ProtocolError("A request needs a list of 'units'.")

    units = []
    for unit in value:
        if not isinstance(unit, dict):
            raise ProtocolError("Every unit must be an object.")
        unit_id = unit.get("unitId")
        if not isinstance(unit_id, int) or isinstance(unit_id, bool):
            raise ProtocolError("Every unit needs a whole-number 'unitId'.")
        text = unit.get("text")
        if not isinstance(text, str):
            raise ProtocolError("Every unit needs a 'text'.")
        units.append((unit_id, text))
    return units


def serve(manifest_path: str | None = None) -> int:
    """Answers requests until the input closes or a close message arrives."""
    # Libraries print progress bars and warnings. Answers go to a private copy of the output, and everything
    # else that is printed is sent to the error output, so nothing can land in the middle of an answer.
    protocol_out = os.fdopen(os.dup(sys.stdout.fileno()), "w", encoding="utf-8", buffering=1)
    sys.stdout = sys.stderr
    logging.basicConfig(stream=sys.stderr, level=logging.INFO, format="%(asctime)s %(name)s %(levelname)s %(message)s")

    try:
        manifest = model_manifest.load(manifest_path)
    except Exception:  # noqa: BLE001 - the reason may quote a path or the file's contents
        write_line(protocol_out, {"version": PROTOCOL_VERSION, "ready": False, "errorCode": INITIALIZATION_FAILED})
        return 1
    session = WorkerSession(manifest)
    write_line(protocol_out, {"version": PROTOCOL_VERSION, "ready": True, "manifestDigest": manifest.digest})

    # Read as bytes and decoded here, so the encoding never depends on how the process was started.
    for raw_line in sys.stdin.buffer:
        try:
            line = raw_line.decode("utf-8").strip()
            if not line:
                continue
            request = json.loads(line)
        except ValueError:
            write_line(protocol_out, {"version": PROTOCOL_VERSION, "requestId": None, "error": "ProtocolError"})
            continue
        if not isinstance(request, dict):
            write_line(protocol_out, {"version": PROTOCOL_VERSION, "requestId": None, "error": "ProtocolError"})
            continue
        if request.get("close") is True:
            log.info("Close received.")
            break
        write_line(protocol_out, session.handle(request))
    return 0


def write_line(stream: Any, message: dict[str, Any]) -> None:
    stream.write(json.dumps(message, separators=(",", ":")) + "\n")
    stream.flush()


def main() -> int:
    parser = argparse.ArgumentParser(description="Runs language models for the classification pipeline.")
    parser.add_argument("--manifest", default=None, help="Path to models.json. Defaults to the one beside this script.")
    return serve(parser.parse_args().manifest)


if __name__ == "__main__":
    raise SystemExit(main())

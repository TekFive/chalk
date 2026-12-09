"""Reads models.json, the list of models the worker may load.

The Kotlin side names a model only by its key. Which library runs it, where its weights come from, and how long
text is cut up for it are decided here and nowhere else.
"""

from __future__ import annotations

import hashlib
import json
import re
from dataclasses import dataclass
from pathlib import Path
from typing import Any

DEFAULT_PATH = Path(__file__).resolve().with_name("models.json")

SPACY = "spacy"
TRANSFORMERS = "transformers"
GLINER = "gliner"
LIBRARIES = (SPACY, TRANSFORMERS, GLINER)

# Models fetched from the Hugging Face Hub. Each names the exact commit it was approved at.
HUB_LIBRARIES = (TRANSFORMERS, GLINER)

FIELDS = {"library", "model", "version", "revision", "window", "maxLabels"}
REVISION = re.compile(r"[0-9a-f]{40}")


class ManifestError(Exception):
    """The manifest cannot be used. The message is fixed text and names a key at most."""


@dataclass(frozen=True)
class Window:
    """How long text reaches a model: pieces of about `size` characters that share `overlap` characters."""

    size: int
    overlap: int


@dataclass(frozen=True)
class ModelEntry:
    key: str
    library: str
    model: str
    version: str | None
    revision: str | None
    window: Window | None
    max_labels: int | None


@dataclass(frozen=True)
class Manifest:
    # The SHA-256 of the file's bytes. The Kotlin side compares it with its own reading of the same file.
    digest: str
    entries: dict[str, ModelEntry]


def load(path: str | Path | None = None) -> Manifest:
    content = Path(path or DEFAULT_PATH).read_bytes()
    document = json.loads(content.decode("utf-8"))
    if not isinstance(document, dict):
        raise ManifestError("The manifest must be a JSON object.")

    entries = {}
    for key, section in document.items():
        entries[key] = _entry(key, section)
    return Manifest(digest=hashlib.sha256(content).hexdigest(), entries=entries)


def _entry(key: str, section: Any) -> ModelEntry:
    if not isinstance(section, dict):
        raise ManifestError(f"Model '{key}' must be a JSON object.")
    if not set(section) <= FIELDS:
        raise ManifestError(f"Model '{key}' has a field the worker does not know.")

    library = section.get("library")
    if library not in LIBRARIES:
        raise ManifestError(f"Model '{key}' names a library the worker does not run.")

    revision = _text(key, section, "revision")
    window = _window(key, section.get("window"))
    if library in HUB_LIBRARIES:
        # A name alone follows whatever the repository holds today, which nobody reviewed.
        if revision is None or not REVISION.fullmatch(revision):
            raise ManifestError(f"Model '{key}' must name its revision as a full commit hash.")
        if window is None:
            raise ManifestError(f"Model '{key}' must say how long text is cut up.")

    model = _text(key, section, "model")
    if model is None:
        raise ManifestError(f"Model '{key}' names no model.")
    return ModelEntry(
        key=key,
        library=library,
        model=model,
        version=_text(key, section, "version"),
        revision=revision,
        window=window,
        max_labels=_positive(key, section.get("maxLabels")),
    )


def _window(key: str, value: Any) -> Window | None:
    if value is None:
        return None
    if not isinstance(value, dict) or set(value) != {"size", "overlap"}:
        raise ManifestError(f"Model '{key}' has a window without exactly a size and an overlap.")
    size, overlap = value["size"], value["overlap"]
    if not _is_int(size) or not _is_int(overlap) or size <= 0 or not 0 <= overlap < size:
        raise ManifestError(f"Model '{key}' needs a window size above zero and an overlap below the size.")
    return Window(size=size, overlap=overlap)


def _text(key: str, section: dict[str, Any], field: str) -> str | None:
    value = section.get(field)
    if value is None:
        return None
    if not isinstance(value, str) or not value.strip():
        raise ManifestError(f"Model '{key}' has a {field} that is not text.")
    return value.strip()


def _positive(key: str, value: Any) -> int | None:
    if value is None:
        return None
    if not _is_int(value) or value <= 0:
        raise ManifestError(f"Model '{key}' has a limit that is not a whole number above zero.")
    return value


def _is_int(value: Any) -> bool:
    # bool is a kind of int in Python, and `true` is not a size.
    return isinstance(value, int) and not isinstance(value, bool)

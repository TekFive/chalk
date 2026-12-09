#!/usr/bin/env python3
"""Fetches every model in models.json, so that the worker never has to.

The worker runs with downloads turned off. Run this once when the environment is built: the spaCy model is
installed into the environment and each Hub model into the Hugging Face cache (HF_HOME). Running it again is
harmless.

Usage: python download_models.py [--manifest PATH]
Reads HF_TOKEN for a repository that needs one.
"""

from __future__ import annotations

import argparse
import os
import subprocess
import sys

import model_manifest

GLINER_LOAD_SCRIPT = (
    "import sys; from gliner import GLiNER; "
    "GLiNER.from_pretrained(sys.argv[1], revision=sys.argv[2], map_location='cpu')"
)


def download_spacy_model(entry: model_manifest.ModelEntry) -> None:
    from spacy.cli import download

    print(f"Downloading spaCy model: {entry.model}", flush=True)
    if entry.version is None:
        download(entry.model)
    else:
        download(f"{entry.model}-{entry.version}", direct=True)


def download_hub_model(entry: model_manifest.ModelEntry, token: str | None) -> None:
    from huggingface_hub import snapshot_download

    print(f"Downloading Hugging Face model: {entry.model} at {entry.revision}", flush=True)
    snapshot_download(entry.model, revision=entry.revision, token=token)
    if entry.library == model_manifest.GLINER:
        _prepare_gliner(entry, token)


def _prepare_gliner(entry: model_manifest.ModelEntry, token: str | None) -> None:
    # GLiNER takes its tokenizer and encoder settings from another repository. Loading it once fetches them.
    command = [sys.executable, "-c", GLINER_LOAD_SCRIPT, entry.model, entry.revision or ""]
    env = os.environ.copy()
    if token:
        env["HF_TOKEN"] = token
    print(f"Fetching what GLiNER loads besides its weights: {entry.model}", flush=True)
    subprocess.run(command, env=env, check=True)

    # The worker runs offline, so a load is tried the same way. The flags are read when the libraries are
    # imported, which is why this is a new process.
    print(f"Checking that GLiNER loads offline: {entry.model}", flush=True)
    env.update(HF_HUB_OFFLINE="1", TRANSFORMERS_OFFLINE="1")
    subprocess.run(command, env=env, check=True)


def main() -> int:
    parser = argparse.ArgumentParser(description="Fetches every model in models.json.")
    parser.add_argument("--manifest", default=None, help="Path to models.json. Defaults to the one beside this script.")
    manifest = model_manifest.load(parser.parse_args().manifest)

    token = os.environ.get("HF_TOKEN") or None
    for entry in manifest.entries.values():
        if entry.library == model_manifest.SPACY:
            download_spacy_model(entry)
        else:
            download_hub_model(entry, token)
    print("Every model in the manifest is downloaded.", flush=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

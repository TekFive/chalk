# Classification model worker

`model_worker/model_worker.py` runs language models for the classification pipeline. The library starts it as a
child process and exchanges one line of JSON per request with it. The Kotlin side is
`org.tekfive.chalk.classification.model`, whose `_package.md` describes the design.

| File | Purpose |
| --- | --- |
| `model_worker/model_worker.py` | The worker: reads requests, runs a model, writes answers. |
| `model_worker/model_manifest.py` | Reads and checks `models.json`. |
| `model_worker/models.json` | The models the worker may load. |
| `model_worker/download_models.py` | Fetches every model in the manifest ahead of time. |
| `requirements.txt` | The two packages the worker needs. |

## Setup

Use Python 3.10 or newer. From the repository root:

```bash
python3 -m venv src/main/python/.venv
source src/main/python/.venv/bin/activate
python -m pip install --upgrade pip
python -m pip install -r src/main/python/requirements.txt
python src/main/python/model_worker/download_models.py
```

- `gliner` brings torch, transformers, and huggingface-hub. To choose a CPU or CUDA build of torch, install torch
  first from the index for that build.
- The download fetches about 2 GB of model weights into the environment and the Hugging Face cache (`HF_HOME`).
- The library finds the worker through `CLASSIFICATION_MODEL_PYTHON_ROOT` and
  `CLASSIFICATION_MODEL_PYTHON_EXECUTABLE`. The defaults are `src/main/python` and its `.venv`, from the directory
  the program runs in. An application that takes the library from a repository copies these files and sets both.

## The manifest

Each entry of `models.json` is one model, under the key the library asks for it by.

| Field | Meaning |
| --- | --- |
| `library` | `spacy`, `transformers`, or `gliner`: what runs the model. |
| `model` | The spaCy package or the Hugging Face repository. |
| `version` | The exact version of a spaCy model package. |
| `revision` | The full commit hash of a Hugging Face repository. Required, so a model cannot change unreviewed. |
| `window` | `size` and `overlap` in characters: how long text is cut up for the model. Required for Hub models. |
| `maxLabels` | The most labels a prompted model takes in one request. |

Changing the file changes its digest. A pipeline version published before the change then refuses to run its model
stages until the pipeline is published again, and a new environment has to be built with the download script.

## What the worker does and does not do

- It never downloads. The library starts it with `HF_HUB_OFFLINE=1` and `TRANSFORMERS_OFFLINE=1`.
- It loads a model the first time that model is asked for and keeps it until the process ends.
- It cuts long text into overlapping pieces that begin and end between words, and reports positions in the whole
  text, counted in Unicode code points.
- When a model fails on one value, the answer lists that value as failed and drops anything found in it so far.
- The text it examines is protected data. It never logs text, and it reports an error by class name only.

## Tests

```bash
python3 -B -m unittest discover --start-directory src/test/python
```

The tests replace the model libraries, so they need `python3` and nothing installed. The Kotlin tests also
start this script, with a stand-in for spaCy, to check the two sides against each other.

Nothing in the repository's tests loads a real model.

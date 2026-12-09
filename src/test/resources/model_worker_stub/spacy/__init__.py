"""Stands in for spaCy in the worker pool's tests, so the real worker script runs without any model.

What it does depends on the text it is given, which lets a test make the worker misbehave on demand.
"""
import os
import re
import time


class _Entity:
    def __init__(self, start, end, label):
        self.start_char = start
        self.end_char = end
        self.label_ = label


class _Doc:
    def __init__(self, ents):
        self.ents = ents


def _analyze(text):
    if text == 'exit':
        os._exit(3)
    if text == 'hang':
        time.sleep(600)
    if text == 'garbage':
        # Written straight to the worker's real output, ahead of its answer.
        os.write(1, b'this is not a message\n')
    if text == 'flood':
        os.write(1, b'x' * 200_000)
    if text == 'raise':
        raise ValueError('SECRET-TEXT')
    if text.startswith('env '):
        # Reports each named environment variable that this process has.
        found = [match for match in re.finditer(r'[A-Z_0-9]+', text) if match.group() in os.environ]
        return _Doc([_Entity(match.start(), match.end(), 'SET') for match in found])
    return _Doc([_Entity(match.start(), match.end(), 'PERSON') for match in re.finditer('Alice', text)])


def load(name):
    return _analyze

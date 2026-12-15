"""Shared test setup.

The in-game menu and screen text of the Android app lives in res/values/strings_*.xml and
is referenced from Kotlin as getString(R.string.gm_..., gd_..., rr_..., pr_...). Several contract tests assert on
the visible English wording in the Kotlin source, so reading a Kotlin file from the
app expands those references back into the English literal they stand for. The tests
keep checking the real wording, and a missing or renamed string still fails them.
"""
import re
import xml.etree.ElementTree as ET
from pathlib import Path

import pytest

_REPO = Path(__file__).resolve().parent.parent
_JAVA = _REPO / "android/app/src/main/java"
_STRINGS_DIR = _REPO / "android/app/src/main/res/values"
_REFERENCE = re.compile(r"getString\(R\.string\.((?:gm|gd|rr|pr|gpu|srv|cgt|cty|shd|option)_\w+)")

_original_read_text = Path.read_text


def _english():
    table = {}
    for path in sorted(_STRINGS_DIR.glob("strings_*.xml")):
        for element in ET.parse(path).getroot():
            table[element.get("name")] = element.text or ""
    return table


def _kotlin_literal(resource_text, arguments):
    text = resource_text.replace("\\'", "'").replace("%%", "%")
    text = text.replace("\\n", "\\n")
    for number, argument in enumerate(arguments, 1):
        text = text.replace(f"%{number}$s", "${" + argument.strip() + "}")
    return '"' + text + '"'


def _split_arguments(source, start):
    """Arguments after the resource name, up to the call's closing parenthesis."""
    depth = 0
    index = start
    arguments = []
    current = []
    while index < len(source):
        char = source[index]
        if char == '"':
            end = index + 1
            while end < len(source) and source[end] != '"':
                end += 2 if source[end] == "\\" else 1
            current.append(source[index:end + 1])
            index = end + 1
            continue
        if char in "([{":
            depth += 1
        elif char in ")]}":
            if depth == 0:
                break
            depth -= 1
        if char == "," and depth == 0:
            arguments.append("".join(current))
            current = []
        else:
            current.append(char)
        index += 1
    if "".join(current).strip():
        arguments.append("".join(current))
    return arguments, index


def _expand(source):
    table = _english()
    out = []
    position = 0
    for match in _REFERENCE.finditer(source):
        if match.start() < position:
            continue
        name = match.group(1)
        arguments = []
        end = match.end()
        if source[end:end + 1] == ",":
            arguments, end = _split_arguments(source, end + 1)
        end += 1  # the closing parenthesis
        out.append(source[position:match.start()])
        out.append(_kotlin_literal(table.get(name, ""), arguments))
        position = end
    out.append(source[position:])
    return "".join(out)


def _read_text(self, *args, **kwargs):
    text = _original_read_text(self, *args, **kwargs)
    try:
        in_app = _JAVA in self.resolve().parents and self.suffix == ".kt"
    except OSError:
        in_app = False
    if in_app and _REFERENCE.search(text):
        return _expand(text)
    return text


@pytest.fixture(autouse=True)
def _expand_menu_resources(monkeypatch):
    monkeypatch.setattr(Path, "read_text", _read_text)

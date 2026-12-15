#!/usr/bin/env python3
"""`patch` for the Linux CI runner: apply a unified diff hunk by hunk, in order.

The pinned Dolphin patches contain hunks written against the file as the earlier
hunks leave it. BSD patch (macOS) applies them that way; GNU patch matches every hunk
against the original file and rejects the overlapping ones. Same arguments as patch,
the diff on standard input (the only way the build scripts call it).
"""
import re
import subprocess
import sys

import os
REAL_PATCH = os.environ.get("KARTPAD_REAL_PATCH", "/usr/bin/patch")
text = sys.stdin.read().replace("\r\n", "\n")
lines = text.split("\n")

# [(header lines, [hunk lines, ...])] per file
files = []
header = []
i = 0
while i < len(lines):
    line = lines[i]
    if line.startswith("--- ") and i + 1 < len(lines) and lines[i + 1].startswith("+++ "):
        files.append((header + [line, lines[i + 1]], []))
        header = []
        i += 2
        continue
    if line.startswith("@@") and files:
        hunk = [line]
        i += 1
        while i < len(lines) and not (
            lines[i].startswith("@@")
            or lines[i].startswith("diff ")
            or (lines[i].startswith("--- ") and i + 1 < len(lines) and lines[i + 1].startswith("+++ "))
        ):
            hunk.append(lines[i])
            i += 1
        files[-1][1].append(hunk)
        continue
    if files and not files[-1][1] or not files:
        header.append(line)
    elif line.startswith("diff "):
        header = [line]
    i += 1

args = sys.argv[1:]
for file_header, hunks in files:
    for number, hunk in enumerate(hunks):
        while hunk and hunk[-1] == "":
            hunk.pop()
        head = file_header if number == 0 else file_header[-2:]
        piece = "\n".join(head + hunk) + "\n"
        result = subprocess.run([REAL_PATCH, *args], input=piece, text=True)
        if result.returncode != 0:
            sys.exit(result.returncode)

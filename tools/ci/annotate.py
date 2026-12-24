#!/usr/bin/env python3
"""On CI failure, publish the interesting part of a log as GitHub annotations
(errors first, then the tail), so failures can be read without opening the logs."""
import re, sys
text = open(sys.argv[1], encoding="utf-8", errors="replace").read() if len(sys.argv) > 1 else ""
lines = text.splitlines()
errs = [i for i, l in enumerate(lines) if re.search(r"(^error|error\[|^e: |FAILED|panicked|Exception|What went wrong|FAIL:)", l)]
chunks = []
for i in errs[:6]:
    chunks.append("\n".join(lines[max(0, i - 3): i + 25]))
chunks.append("\n".join(lines[-80:]))
def esc(s): return s.replace("%", "%25").replace("\r", "").replace("\n", "%0A")
for n, c in enumerate(chunks[:9]):
    print(f"::error title=log {n}::{esc(c[-3500:])}")

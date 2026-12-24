#!/usr/bin/env python3
"""Reference implementation of the Nearbox protocol rules that have test vectors.

Run it to regenerate protocol/test-vectors/*.json. Both engines (Rust and Kotlin)
load those files in their unit tests and must produce identical results.
"""
import hashlib
import json
import os
import re
import sys

RESERVED = {"CON", "PRN", "AUX", "NUL"} | {f"COM{i}" for i in range(1, 10)} | {f"LPT{i}" for i in range(1, 10)}
BAD = set('<>:"|?*')


def _fix_component(c: str) -> str:
    c = "".join("_" if (ord(ch) < 0x20 or ord(ch) == 0x7F or ch in BAD) else ch for ch in c)
    c = c.rstrip(". ")
    if c == "":
        c = "_"
    base = c.split(".", 1)[0].upper()
    if base in RESERVED:
        c = "_" + c
    if len(c.encode("utf-8")) > 255:
        dot = c.rfind(".")
        ext = c[dot:] if dot > 0 and len(c[dot:].encode("utf-8")) <= 32 else ""
        stem = c[: len(c) - len(ext)] if ext else c
        while len((stem + ext).encode("utf-8")) > 255:
            stem = stem[:-1]
        c = stem + ext
    return c


def sanitize(path: str):
    if path == "" or len(path.encode("utf-8")) > 4096:
        return None
    p = path.replace("\\", "/")
    if p.startswith("/") or re.match(r"^[A-Za-z]:", p):
        return None
    parts = []
    for comp in p.split("/"):
        if comp == "" or comp == ".":
            continue
        if comp == "..":
            return None
        parts.append(comp)
    if not parts or len(parts) > 64:
        return None
    return "/".join(_fix_component(c) for c in parts)


def unique_name(name: str, existing: set) -> str:
    if name not in existing:
        return name
    dot = name.rfind(".")
    if dot > 0:
        stem, ext = name[:dot], name[dot:]
    else:
        stem, ext = name, ""
    n = 1
    while True:
        cand = f"{stem} ({n}){ext}"
        if cand not in existing:
            return cand
        n += 1


def sas(id_s: str, id_r: str, n_a: str, n_b: str) -> str:
    h = hashlib.sha256(b"NEARBOX-SAS-1" + bytes.fromhex(id_s) + bytes.fromhex(id_r) + bytes.fromhex(n_a) + bytes.fromhex(n_b)).digest()
    return f"{int.from_bytes(h[:4], 'big') % 1000000:06d}"


PATH_CASES = [
    "photo.jpg", "Trip/beach.jpg", "Trip/2024/day 1/IMG_0001.JPG", "a//b///c.txt", "./a/./b.txt",
    "a\\b\\c.txt", "../etc/passwd", "a/../../b", "a/..", "..", ".", "/", "", "/etc/passwd",
    "\\\\server\\share\\x", "C:\\Windows\\win.ini", "c:evil.txt", "Z:/x", "a/C:/b", "ab:c.txt",
    "file?.txt", "what*is<this>|\"\".txt", "tab\there.txt", "nul\u0000byte", "del\u007fchar",
    "trailing.", "trailing ", "trailing. . .", "...", ". .", ".. ", "dots.../x", "CON", "con.txt",
    "Con.tar.gz", "NUL", "COM1.log", "lpt9", "COM0", "CONSOLE", "AUX/inside.txt", "folder/prn",
    ".hidden", "a/.git/config", "éàü/日本語.txt", "emoji 😀.png", "space in name .txt",
    "x" * 300 + ".jpg", "y" * 300, "z" * 250 + "." + "e" * 40, "日" * 100 + ".txt",
    "/".join(["d"] * 64) + "/f", "/".join(["d"] * 65) + "/f", "a" * 5000,
]

NAME_CASES = [
    ("photo.jpg", []), ("photo.jpg", ["photo.jpg"]), ("photo.jpg", ["photo.jpg", "photo (1).jpg"]),
    ("photo.jpg", ["photo.jpg", "photo (1).jpg", "photo (3).jpg"]), ("archive.tar.gz", ["archive.tar.gz"]),
    (".bashrc", [".bashrc"]), ("README", ["README"]), ("Trip", ["Trip", "Trip (1)"]), ("a.", ["a."]),
]

SAS_CASES = [
    ("00" * 32, "11" * 32, "22" * 32, "33" * 32),
    (hashlib.sha256(b"sender").hexdigest(), hashlib.sha256(b"receiver").hexdigest(),
     hashlib.sha256(b"na").hexdigest(), hashlib.sha256(b"nb").hexdigest()),
    ("ff" * 32, "ee" * 32, "01" * 32, "02" * 32),
]


def main():
    out = sys.argv[1] if len(sys.argv) > 1 else os.path.join(os.path.dirname(__file__), "..", "..", "protocol", "test-vectors")
    os.makedirs(out, exist_ok=True)
    paths = [{"in": p, "out": sanitize(p)} for p in PATH_CASES]
    names = [{"name": n, "existing": e, "out": unique_name(n, set(e))} for n, e in NAME_CASES]
    sass = [{"idS": a, "idR": b, "nA": c, "nB": d, "code": sas(a, b, c, d)} for a, b, c, d in SAS_CASES]
    for fname, data in (("paths.json", paths), ("names.json", names), ("sas.json", sass)):
        with open(os.path.join(out, fname), "w", encoding="utf-8") as f:
            json.dump(data, f, ensure_ascii=False, indent=1)
            f.write("\n")
    print(f"wrote {len(paths)} path, {len(names)} name, {len(sass)} SAS cases to {out}")


if __name__ == "__main__":
    main()

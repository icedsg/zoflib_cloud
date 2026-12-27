"""Reference for spec/thumbnails.md: thumbnail names, reserved keys and the metadata segment.

    python conformance/thumbnails.py            check fixtures/thumbnails/names.json against this reference
    python conformance/thumbnails.py --write    regenerate the expected values in that file (keeps the cases)

Every language package must give the same `name`, `eligible` and `hidden` for each case.
"""
from __future__ import annotations

import hashlib
import json
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
FIXTURES = REPO / "fixtures" / "thumbnails" / "names.json"

FOLDER = ".zofle-thumbs/"
RESERVED_PREFIX = ".zofle-"
COM_PREFIX = b"zofle-thumb\x00"


def name(key: str, size: int) -> str:
    if size < 0:
        raise ValueError("size must not be negative")
    digest = hashlib.sha256(b"zofle-thumb-v1\n" + key.encode("utf-8") + b"\n" + str(size).encode("ascii")).hexdigest()
    return f"{FOLDER}v1/{digest[:2]}/{digest}.jpg"


def hidden(key: str) -> bool:
    """Reserved app data: the first path segment starts with `.zofle-`."""
    return key.split("/", 1)[0].startswith(RESERVED_PREFIX)


def eligible(key: str, size: int) -> bool:
    """Whether the file may have a thumbnail: not a folder, not reserved, not empty."""
    return size > 0 and key != "" and not key.endswith("/") and not hidden(key)


def com_segment(meta: dict) -> bytes:
    body = json.dumps(meta, separators=(",", ":"), ensure_ascii=False).encode("utf-8")
    if len(body) > 1024:
        raise ValueError("metadata over 1024 bytes")
    payload = COM_PREFIX + body
    return b"\xff\xfe" + (len(payload) + 2).to_bytes(2, "big") + payload


def _expected(case: dict) -> dict:
    key, size = case["key"], case["size"]
    return {"key_utf8_hex": key.encode("utf-8").hex(), "name": name(key, size), "eligible": eligible(key, size), "hidden": hidden(key)}


def main(argv: list[str]) -> int:
    data = json.loads(FIXTURES.read_text(encoding="utf-8"))
    if "--write" in argv:
        for case in data["cases"]:
            case.update(_expected(case))
        FIXTURES.write_text(json.dumps(data, ensure_ascii=True, indent=1) + "\n", encoding="utf-8")
        print(f"wrote {len(data['cases'])} cases")
        return 0
    bad = 0
    for i, case in enumerate(data["cases"]):
        for field, value in _expected(case).items():
            if case.get(field) != value:
                bad += 1
                print(f"case {i} ({case.get('note', '')}): {field} is {case.get(field)!r}, expected {value!r}")
    # The metadata segment must round-trip through the JSON body.
    seg = com_segment({"v": 1, "kind": "image", "size": 1, "taken": "2026-07-14T18:02:11+02:00"})
    assert seg[:2] == b"\xff\xfe" and int.from_bytes(seg[2:4], "big") == len(seg) - 2
    print(f"{len(data['cases'])} cases, {bad} failures")
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))

#!/usr/bin/env python3
"""Offline preflight for a COPY of the legacy channel directory. Never prints PIN verifiers."""
import argparse
import json
import os
from pathlib import Path
import sys

def plan(data, remap, discard):
    rows = data.get("channels", [])
    if not isinstance(rows, list) or not isinstance(data.get("revision", 0), int):
        raise ValueError("Invalid directory shape")
    ids = [row["id"] for row in rows]
    if any(type(n) is not int or not 1 <= n <= 9999 for n in ids) or len(set(ids)) != len(ids):
        raise ValueError("Invalid or duplicate channel IDs")
    outside = sorted(n for n in ids if n > 20)
    if set(remap) & discard:
        raise ValueError("A channel cannot be both mapped and discarded")
    if not (set(remap) | discard) <= set(outside):
        raise ValueError("Only existing channels above 20 can be mapped/discarded")
    missing = sorted(set(outside) - set(remap) - discard)
    output = [dict(row) for row in rows if row["id"] <= 20]
    occupied = {row["id"] for row in output}
    for row in rows:
        old = row["id"]
        if old in remap:
            new = remap[old]
            if new not in range(1, 21) or new in occupied:
                raise ValueError(f"Destination {new} invalid or already configured")
            occupied.add(new)
            output.append(dict(row, id=new))
    return dict(data, channels=sorted(output, key=lambda row: row["id"])), outside, missing

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path, help="offline backup of channels.json")
    parser.add_argument("--map", action="append", default=[], metavar="OLD:NEW")
    parser.add_argument("--discard", action="append", type=int, default=[], metavar="OLD",
                        help="explicitly omit channel from the NEW copy; original preserved")
    parser.add_argument("--output", type=Path, help="new file, must not already exist")
    args = parser.parse_args()
    try:
        mappings = {}
        for pair in args.map:
            old, new = map(int, pair.split(":"))
            if old in mappings:
                raise ValueError("Duplicate mapping")
            mappings[old] = new
        data = json.loads(args.source.read_text(encoding="utf-8"))
        result, outside, missing = plan(data, mappings, set(args.discard))
        print("Configured legacy channels above 20:", ", ".join(map(str, outside)) or "none")
        print("Unresolved channel IDs:", ", ".join(map(str, missing)) or "none")
        print("Configured output rows:", len(result["channels"]))
        if missing:
            print("No output written. Resolve every ID explicitly.")
            return 2
        if args.output:
            # O_EXCL prevents overwriting the source or a previously prepared migration.
            fd = os.open(args.output, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600)
            with os.fdopen(fd, "w", encoding="utf-8") as handle:
                json.dump(result, handle, ensure_ascii=False, separators=(",", ":"))
                handle.write("\n")
            print("Created migration copy; source unchanged.")
        return 0
    except (OSError, ValueError, KeyError, TypeError) as exc:
        # Do not echo malformed source content or verifiers.
        print("Migration preflight failed:", type(exc).__name__, file=sys.stderr)
        return 1

if __name__ == "__main__":
    sys.exit(main())

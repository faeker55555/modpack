#!/usr/bin/env python3
"""Validate pack/manifest.json invariants and optionally probe remote URLs (--online)."""
import argparse
import json
import re
import sys
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
MANIFEST = ROOT / "pack" / "manifest.json"
ID_RE = re.compile(r"^[a-z0-9][a-z0-9_-]*$")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--online", action="store_true", help="HEAD-check all entry URLs")
    args = ap.parse_args()

    data = json.loads(MANIFEST.read_text(encoding="utf-8"))
    for k in ("schemaVersion", "packId", "packName", "packVersion", "minecraft", "neoforge", "profiles", "entries"):
        if k not in data:
            sys.exit(f"ERROR: missing top-level field '{k}'")

    profiles = set(data["profiles"].keys())
    seen_ids = set()
    seen_paths = set()

    for i, e in enumerate(data["entries"]):
        eid = e.get("id", "")
        if not ID_RE.match(eid):
            sys.exit(f"ERROR: entry[{i}] invalid id '{eid}'")
        if eid in seen_ids:
            sys.exit(f"ERROR: duplicate id '{eid}'")
        seen_ids.add(eid)

        tp = e.get("targetPath", "")
        if not tp or tp.startswith("/") or ".." in Path(tp).parts:
            sys.exit(f"ERROR: entry '{eid}' unsafe targetPath '{tp}'")
        if tp in seen_paths:
            sys.exit(f"ERROR: duplicate targetPath '{tp}'")
        seen_paths.add(tp)

        if not (e.get("sha256") or e.get("sha512")):
            sys.exit(f"ERROR: entry '{eid}' must specify sha256 or sha512")

        if e.get("side") not in ("both", "client", "server"):
            sys.exit(f"ERROR: entry '{eid}' invalid side '{e.get('side')}'")

        for p in e.get("profiles", []):
            if p not in profiles:
                sys.exit(f"ERROR: entry '{eid}' references unknown profile '{p}'")

        url = e.get("url", "")
        if not url.startswith("https://"):
            sys.exit(f"ERROR: entry '{eid}' url must use https://")

        if args.online:
            req = urllib.request.Request(url, method="HEAD", headers={"User-Agent": "faekpack-verify/0.1"})
            with urllib.request.urlopen(req, timeout=15) as resp:
                if resp.status >= 400:
                    sys.exit(f"ERROR: HTTP {resp.status} for {url}")
            print(f"  [online ok] {eid} -> {url}")

    print(f"Manifest OK: {data['packName']} v{data['packVersion']} ({len(data['entries'])} entries, profiles={sorted(profiles)})")


if __name__ == "__main__":
    main()

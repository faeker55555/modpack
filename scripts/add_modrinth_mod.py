#!/usr/bin/env python3
"""Helper for contributors: fetch a NeoForge 1.21.1 mod from Modrinth and print/add its manifest entry."""
import argparse
import json
import sys
import urllib.parse
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
MANIFEST = ROOT / "pack" / "manifest.json"


def main():
    ap = argparse.ArgumentParser(description="Look up a Modrinth NeoForge 1.21.1 mod and format a manifest entry")
    ap.add_argument("slug", help="Modrinth project slug (e.g. 'sodium', 'jade')")
    ap.add_argument("--kind", default="mod", choices=["mod", "resourcepack", "shaderpack"])
    ap.add_argument("--side", default="both", choices=["both", "client", "server"])
    ap.add_argument("--profiles", nargs="+", default=["default", "full"])
    ap.add_argument("--optional", action="store_true")
    ap.add_argument("--write", action="store_true", help="Append directly to pack/manifest.json")
    args = ap.parse_args()

    qs = {"game_versions": json.dumps(["1.21.1"])}
    if args.kind == "mod":
        qs["loaders"] = json.dumps(["neoforge"])
    url = f"https://api.modrinth.com/v2/project/{args.slug}/version?" + urllib.parse.urlencode(qs)
    req = urllib.request.Request(url, headers={"User-Agent": "faekpack-add-mod/0.1"})
    versions = json.loads(urllib.request.urlopen(req, timeout=15).read())
    if not versions:
        sys.exit(f"No 1.21.1 version found for Modrinth project '{args.slug}'")

    proj = json.loads(urllib.request.urlopen(
        urllib.request.Request(f"https://api.modrinth.com/v2/project/{args.slug}",
                               headers={"User-Agent": "faekpack-add-mod/0.1"}),
        timeout=15).read())
    v = versions[0]
    f = next((x for x in v["files"] if x.get("primary")), v["files"][0])
    folder = {"mod": "mods", "resourcepack": "resourcepacks", "shaderpack": "shaderpacks"}[args.kind]
    entry = {
        "id": args.slug.lower(),
        "name": proj.get("title", args.slug),
        "kind": args.kind,
        "targetPath": f"{folder}/{f['filename']}",
        "url": f["url"],
        "sha512": f["hashes"]["sha512"],
        "size": f["size"],
        "side": args.side,
        "profiles": args.profiles,
        "overwrite": True,
        "optional": args.optional,
    }
    print(json.dumps(entry, indent=2))
    if args.write:
        manifest = json.loads(MANIFEST.read_text(encoding="utf-8"))
        manifest["entries"] = [e for e in manifest["entries"] if e["id"] != entry["id"]] + [entry]
        MANIFEST.write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
        print(f"Updated {MANIFEST}")


if __name__ == "__main__":
    main()

#!/usr/bin/env python3
"""
Makes app/src/main/assets/apps.tsv, what "Manage apps" knows about preinstalled apps, from the list of
Universal Android Debloater Next Generation (GPL-3.0, like this launcher):
https://github.com/Universal-Debloater-Alliance/universal-android-debloater-next-generation

    make-app-list.py uad_lists.json

One line per app: package, how safe it is to disable (R, A, E or U: recommended, advanced, expert, unsafe)
and what it is. The words are theirs, only shorter.
"""
import json
import pathlib
import re
import sys

LONGEST = 170
HERE = pathlib.Path(__file__).resolve().parent.parent
OUT = HERE / "app/src/main/assets/apps.tsv"
PACKAGE = re.compile(r"[A-Za-z][\w]*(\.[\w]+)+$|android$")


def short(text):
    """The first sentence or two, without links and notes to the authors."""
    text = re.sub(r"[(\[<]?\s*https?://\S+", " ", text)
    text = re.sub(r"\[?MORE INFO NEEDED\]?|\(More info needed\)", " ", text, flags=re.I)
    text = re.sub(r"\?{2,}", " ", text)
    parts = [re.sub(r"\s+", " ", p).strip(" \t-–:;,") for p in text.splitlines()]
    out = ""
    for p in parts:
        if not re.search(r"\w", p) or p.lower() in ("source", "more info", "see"):
            continue
        p = re.sub(r"\s+([.,;:!?])", r"\1", p)
        joined = f"{out}{'' if not out or out[-1] in '.!?' else '.'} {p}".strip()
        if len(joined) > LONGEST and out:
            break
        out = joined
    if len(out) > LONGEST:
        out = out[:LONGEST].rsplit(" ", 1)[0].rstrip(" .,;:") + "…"
    # Only what the letters of the launcher's own languages can show.
    return "" if re.search(r"[^\u0000-\u024f\u2010-\u2027\u2122\u00ae]", out) else out


def main():
    apps = json.load(open(sys.argv[1], encoding="utf-8"))
    lines = []
    for package, app in sorted(apps.items()):
        if not PACKAGE.match(package):
            continue
        lines.append("\t".join((package, app["removal"][0], short(app["description"]))).rstrip("\t"))
    OUT.parent.mkdir(parents=True, exist_ok=True)
    OUT.write_text("\n".join(lines) + "\n", encoding="utf-8")
    print(f"{len(lines)} apps, {OUT.stat().st_size // 1024} KB")


main()

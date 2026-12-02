#!/usr/bin/env python3
"""Syntax-check the inline JS of the bundled web page.

The whole page is one <script> block, so a single stray token (a doubled
`async`, for example) makes the browser throw a parse error before anything
runs: the settings page then renders every field empty and looks like the
config was wiped. `adb install` never notices, so check it here instead.
"""
import os
import re
import shutil
import subprocess
import sys
import tempfile


def main(pages):
    node = shutil.which("node") or shutil.which("nodejs")
    if node is None:
        print("js-check: node not found, skipping")
        return 0
    bad = 0
    for page in pages:
        src = open(page, encoding="utf-8").read()
        blocks = re.findall(r"<script[^>]*>(.*?)</script>", src, re.S)
        for n, code in enumerate(blocks):
            if not code.strip():
                continue
            with tempfile.NamedTemporaryFile("w", suffix=".js", delete=False,
                                            encoding="utf-8") as tmp:
                tmp.write(code)
                path = tmp.name
            try:
                proc = subprocess.run([node, "--check", path],
                                      capture_output=True, text=True)
            finally:
                os.unlink(path)
            if proc.returncode != 0:
                bad += 1
                line = proc.stderr.strip().splitlines()
                print("js-check: FAIL %s <script #%d>" % (page, n))
                for l in line[:8]:
                    print("  " + l)
        print("js-check: %s verified %d inline script(s)" % (page, len(blocks)))
    if bad:
        print("js-check: %d script(s) do not parse" % bad)
        return 1
    return 0


if __name__ == "__main__":
    pages = [a for a in sys.argv[1:] if not a.startswith("-")]
    if not pages:
        print("usage: js-check.py <page.html> [...]")
        sys.exit(2)
    sys.exit(main(pages))

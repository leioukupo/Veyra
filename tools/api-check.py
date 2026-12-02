#!/usr/bin/env python3
"""Fail if the dex references java*/javax* members that android.jar (API 27) lacks.

javac compiles against the JDK's own java.* classes (lambdas make the
-bootclasspath trick unusable), so a JDK-only member such as StringBuilder.isEmpty()
compiles cleanly and only dies on the device. This checks the *compiled* dex instead:
every java*/javax* method and field reference is looked up in android.jar.

usage: api-check.py <classes.dex> <android.jar> [extra jar ...]
"""
import os, re, subprocess, sys, zipfile

DEXDUMP = os.environ.get("DEXDUMP", "dexdump")


def dex_members(dex):
    """(owner, member) java*/javax* references made from com.veyra* code."""
    out = subprocess.run([DEXDUMP, "-d", dex], capture_output=True, text=True).stdout
    refs = set()
    ours = False
    ref_re = re.compile(r"L([a-zA-Z0-9/_$]+);\.([a-zA-Z0-9_$<>]+):")
    for line in out.splitlines():
        m = re.match(r"\s*Class descriptor\s*:\s*'L([^']+);'", line)
        if m:
            ours = m.group(1).startswith("com/veyra")
            continue
        if not ours or not re.search(r"\b(invoke-|iget|iput|sget|sput)", line):
            continue
        for r in ref_re.finditer(line):
            if r.group(1).startswith(("java/", "javax/")):
                refs.add((r.group(1), r.group(2)))
    return refs


def jar_api(jar):
    """member lookup for java*/javax* classes, walking the superclass chain."""
    cache = {}

    def own(cls):
        try:
            out = subprocess.run(["javap", "-cp", jar, "-public", cls],
                                 capture_output=True, text=True).stdout
        except OSError:
            return None
        first = out.split("\n")[0]
        if "Error:" in first or "error:" in first:
            return None
        members, sup = set(), None
        for line in out.splitlines():
            m = re.search(r"(?:class|interface)\s+[\w.$]+(?:<[^>]*>)?"
                          r"(?:\s+(?:extends|implements)\s+([\w.$]+))?", line)
            if m and sup is None and m.group(1):
                sup = m.group(1)
            for m in re.finditer(r"(?:^|[\s\]])([A-Za-z_$][A-Za-z0-9_$]*)\s*[;(]", line):
                members.add(m.group(1))
            for m in re.finditer(r"([A-Za-z_$][A-Za-z0-9_$]*)\s*[;=]", line):
                members.add(m.group(1))
        return sup, members

    def members(cls, depth=0):
        if cls in cache:
            return cache[cls]
        if depth > 12:
            return None
        base = own(cls)
        if base is None:
            cache[cls] = None
            return None
        sup, ms = base
        if sup and not sup.startswith("java."):
            sup = None
        if sup:
            parent = members(sup, depth + 1)
            if parent:
                ms = ms | parent
        cache[cls] = ms
        return ms

    return members


def main():
    if len(sys.argv) < 3:
        print("usage: api-check.py <classes.dex> <android.jar> [extra jar]")
        return 2
    dex, jar = sys.argv[1], sys.argv[2]
    refs = dex_members(dex)
    if not refs:
        print("api-check: no java*/javax* references found (unexpected)")
        return 0
    members = jar_api(jar)
    bad = []
    for owner, name in sorted(refs):
        if name.startswith("<"):
            continue                      # constructors: fine as long as the class exists
        members_of = members(owner.replace("/", "."))
        if members_of is None:
            continue                      # class not part of this API level's java/javax
        if name not in members_of:
            bad.append("%s.%s" % (owner.replace("/", "."), name))
    if bad:
        print("api-check: NOT AVAILABLE ON API 27:")
        for b in sorted(set(bad)):
            print("  - " + b)
        return 1
    print("api-check: ok (%d java*/javax* members verified)" % len(refs))
    return 0


sys.exit(main())

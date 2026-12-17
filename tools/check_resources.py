#!/usr/bin/env python3
"""Static resource reference checker for manager/src/main.

Not a replacement for aapt2, but catches the class of errors we cannot
otherwise detect in an environment without Android SDK (see DECISIONS.md D1):
 * @color/, @dimen/, @drawable/, @string/, @layout/, @anim/, @style/, @plurals, @array
   references that are not defined in res/values*
 * R.<type>.<name> references in Kotlin/Java sources that don't exist
 * layout ids referenced via viewBinding fields are not checked (too dynamic)

Usage: python3 tools/check_resources.py
"""
import os
import re
import sys
import xml.etree.ElementTree as ET

ROOT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..")
RES = os.path.join(ROOT, "manager/src/main/res")
SRC = os.path.join(ROOT, "manager/src/main/java")

ANDROID_TYPES = {"android"}


def collect_defined():
    defined = {"color": set(), "dimen": set(), "string": set(), "style": set(),
               "drawable": set(), "layout": set(), "anim": set(), "animator": set(),
               "xml": set(), "bool": set(), "integer": set(), "array": set(),
               "plurals": set(), "attr": set(), "id": set(), "font": set(),
               "menu": set(), "mipmap": set(), "raw": set(), "interpolator": set()}
    for base, _dirs, files in os.walk(RES):
        folder = os.path.basename(base)
        folder_type = folder.split("-")[0]
        for f in files:
            name, ext = os.path.splitext(f)
            ext = ext.lstrip(".")
            if ext == "xml":
                if folder_type in ("values", "values"):
                    continue
                if folder_type in defined:
                    defined[folder_type].add(name)
            elif ext in ("png", "jpg", "webp", "9"):
                if folder_type in defined:
                    defined[folder_type].add(name.replace(".9", ""))
    # values/*
    for base, _dirs, files in os.walk(RES):
        if os.path.basename(base).split("-")[0] != "values":
            continue
        for f in files:
            if not f.endswith(".xml"):
                continue
            try:
                tree = ET.parse(os.path.join(base, f))
            except ET.ParseError as e:
                print("PARSE ERROR %s: %s" % (os.path.join(base, f), e))
                continue
            for el in tree.getroot():
                tag = el.tag.split("}")[-1]
                node_name = el.get("name")
                if tag == "item" and el.get("type") and node_name:
                    defined.setdefault(el.get("type"), set()).add(node_name)
                elif tag in ("string", "color", "dimen", "style", "bool", "integer",
                             "array", "string-array", "integer-array", "plurals", "attr",
                             "id", "fraction"):
                    t = {"string-array": "array", "integer-array": "array"}.get(tag, tag)
                    if node_name:
                        defined.setdefault(t, set()).add(node_name)
                        # R.style.Foo_Bar <- <style name="Foo.Bar">
                        defined.setdefault(t, set()).add(node_name.replace(".", "_"))
    return defined


def check_refs(defined):
    problems = []
    ref = re.compile(r"@(?!\+)([a-zA-Z]+)/([a-zA-Z0-9_.]+)")
    for base, _dirs, files in os.walk(RES):
        for f in files:
            if not f.endswith(".xml"):
                continue
            path = os.path.join(base, f)
            try:
                text = open(path, encoding="utf-8").read()
            except UnicodeDecodeError:
                continue
            for m in ref.finditer(text):
                t, n = m.group(1), m.group(2)
                if t in ANDROID_TYPES:
                    continue
                if t not in defined:
                    problems.append("%s: unknown type @%s/%s" % (path, t, n))
                    continue
                if n.endswith(".9"):
                    n = n[:-2]
                if n not in defined[t]:
                    problems.append("%s: missing @%s/%s" % (path, t, n))
    return problems


def check_r_refs(defined):
    problems = []
    ref = re.compile(r"\bR\.([a-z]+)\.([A-Za-z0-9_]+)")
    for base, _dirs, files in os.walk(SRC):
        for f in files:
            if not (f.endswith(".kt") or f.endswith(".java")):
                continue
            path = os.path.join(base, f)
            text = open(path, encoding="utf-8").read()
            for m in ref.finditer(text):
                if text[max(0, m.start() - 10):m.start()].endswith("android."):
                    continue  # android.R.* is provided by the platform
                t, n = m.group(1), m.group(2)
                if t in ("id",):
                    continue
                if t not in defined:
                    problems.append("%s: unknown R.%s" % (path, t))
                    continue
                if n not in defined[t]:
                    problems.append("%s: missing R.%s.%s" % (path, t, n))
    return problems


def main():
    defined = collect_defined()
    problems = check_refs(defined) + check_r_refs(defined)
    for p in problems:
        print(p)
    print("---- %d problem(s)" % len(problems))
    return 1 if problems else 0


if __name__ == "__main__":
    sys.exit(main())

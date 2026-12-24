#!/usr/bin/env python3
"""Pack hanviet.csv + CVDICT.u8 into gzipped assets/hanviet.dat (char\\tpinyin\\treading)."""
import ast
import csv
import gzip
import re
import sys
from collections import defaultdict


def norm_py(py: str) -> str:
    return py.strip().lower().replace("u:", "v").replace("ü", "v")


def main() -> None:
    if len(sys.argv) != 4:
        sys.exit("Usage: pack_hanviet.py <hanviet.csv> <CVDICT.u8> <out.dat>")
    hv_csv, cvdict_path, out_path = sys.argv[1], sys.argv[2], sys.argv[3]

    entries: dict[str, list[tuple[str, str]]] = defaultdict(list)
    seen: set[tuple[str, str]] = set()

    def add_entry(ch: str, py: str, reading: str) -> None:
        if not ch or not reading:
            return
        key = (ch, py)
        if key not in seen:
            seen.add(key)
            entries[ch].append((py, reading))

    with open(hv_csv, encoding="utf-8") as f:
        for row in csv.DictReader(f):
            ch = row["char"].strip()
            py = norm_py(row["pinyin"])
            readings = ast.literal_eval(row["hanviet"])
            if not ch or not readings:
                continue
            reading = "/".join(r.strip() for r in readings[:2] if r.strip())
            add_entry(ch, py, reading)

    line_re = re.compile(r"^(\S+) (\S+) \[([^\]]*)\] /(.+)/\s*$")
    simp_to_trad: dict[str, set[str]] = defaultdict(set)
    simp_py_to_trad: dict[tuple[str, str], set[str]] = defaultdict(set)

    with open(cvdict_path, encoding="utf-8") as f:
        for line in f:
            if line.startswith("#"):
                continue
            m = line_re.match(line)
            if not m:
                continue
            trad, simp, py_str = m.group(1), m.group(2), m.group(3)
            if len(trad) != len(simp):
                continue
            syls = [norm_py(s) for s in py_str.split()]
            for i, (tc, sc) in enumerate(zip(trad, simp)):
                if tc != sc:
                    simp_to_trad[sc].add(tc)
                    if len(syls) == len(trad):
                        simp_py_to_trad[(sc, syls[i])].add(tc)

    added_simp = 0
    # 1. Propagate pinyin-aligned readings to simplified characters (including merged ones like 干/后/面)
    for (sc, py), tcs in sorted(simp_py_to_trad.items()):
        for tc in sorted(tcs):
            for tpy, reading in entries.get(tc, ()):
                if tpy == py or tpy == "*":
                    if (sc, py) not in seen:
                        add_entry(sc, py, reading)
                    break

    # 2. For simplified chars still missing any entry, copy from their traditional counterparts
    for sc, tcs in sorted(simp_to_trad.items()):
        if sc in entries:
            continue
        before = len(entries[sc])
        for tc in sorted(tcs):
            for py, reading in entries.get(tc, ()):
                add_entry(sc, py, reading)
        if len(entries[sc]) > before:
            added_simp += 1

    lines = []
    for ch in sorted(entries.keys()):
        for py, reading in sorted(entries[ch], key=lambda x: (x[0] == "*", x[0])):
            lines.append(f"{ch}\t{py}\t{reading}\n")

    with gzip.open(out_path, "wt", encoding="utf-8", compresslevel=9) as out:
        out.writelines(lines)

    print(f"Packed {len(entries)} chars ({len(lines)} rows, +{added_simp} simp-only) -> {out_path}")


if __name__ == "__main__":
    main()

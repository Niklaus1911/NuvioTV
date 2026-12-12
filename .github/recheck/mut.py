"""Apply one corpus mutant in place. usage: mut.py apply <id> <src dir>. Each edit's fixed text must occur exactly once."""
import json, os, sys
C = json.load(open(os.path.join(os.path.dirname(os.path.abspath(__file__)), "corpus.json")))["B"]
mid, src = sys.argv[2], sys.argv[3]
e = next((x for x in C if x["id"] == mid), None)
if e is None:
    print(f"MUTANT {mid}: not in corpus"); sys.exit(2)
files = {}
for p, old, new in e["edits"]:
    f = os.path.join(src, p)
    if f not in files:
        files[f] = open(f).read()
    n = files[f].count(old)
    if n != 1:
        print(f"MUTANT {mid}: expected 1 match in {p}, found {n}"); sys.exit(1)
    files[f] = files[f].replace(old, new)
for f, s in files.items():
    open(f, "w").write(s)
print(f"MUTANT {mid} applied ({len(e['edits'])} edits)")

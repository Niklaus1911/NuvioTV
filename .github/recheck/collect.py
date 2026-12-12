"""usage: collect.py <test-results dir> <out json> <gradle rc> <secs> <gradle log>  -> status PASS/KILLED/COMPILE_FAIL/TIMEOUT/ERROR"""
import glob, json, sys, xml.etree.ElementTree as ET
d, out, rc, secs, logf = sys.argv[1:6]
rc = int(rc); total = 0; skipped = 0; fails = []; per = {}
for p in glob.glob(d + "/TEST-*.xml"):
    r = ET.parse(p).getroot(); c = r.get("name"); n = int(r.get("tests", 0))
    per[c] = per.get(c, 0) + n; total += n; skipped += int(r.get("skipped", 0))
    for tc in r.iter("testcase"):
        e = tc.find("failure") if tc.find("failure") is not None else tc.find("error")
        if e is not None:
            fails.append({"test": tc.get("classname") + "#" + tc.get("name"), "msg": (e.get("message") or "")[:300]})
try:
    log = open(logf, errors="replace").read()
except OSError:
    log = ""
errs = [l for l in log.splitlines() if l.startswith("e: ")][:20]
if rc == 124:
    status = "TIMEOUT"
elif fails:
    status = "KILLED"
elif rc == 0 and total > 0:
    status = "PASS"
elif errs or "Compilation error" in log or "compileFullDebugKotlin FAILED" in log or "compileFullDebugUnitTestKotlin FAILED" in log:
    status = "COMPILE_FAIL"
else:
    status = "ERROR"
json.dump({"status": status, "rc": rc, "secs": int(secs), "total": total, "skipped": skipped, "failed": len(fails),
           "fails": fails, "per_class": per, "compile_errors": errs}, open(out, "w"), indent=1)
print(f"{status} rc={rc} secs={secs} total={total} failed={len(fails)}")

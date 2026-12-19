"""Verify this export and recompute paper summaries using Python 3.9+."""
import argparse
import csv
import hashlib
from pathlib import Path
from statistics import mean
import subprocess

root = Path(__file__).resolve().parent

def check(condition, detail):
    if not condition:
        raise SystemExit("Verification failed: " + detail)

def rows(name):
    with (root / name).open(encoding="utf-8-sig", newline="") as stream:
        return list(csv.DictReader(stream))

def sha(name):
    return hashlib.sha256((root / name).read_bytes()).hexdigest()

def git(*args):
    return subprocess.check_output(["git", "-C", str(root), *args], text=True).strip()

parser = argparse.ArgumentParser()
parser.add_argument("--git", action="store_true", help="Check all published tags and origin branches in a full clone")
args = parser.parse_args()
for line in (root / "SHA256SUMS").read_text(encoding="utf-8").splitlines():
    digest, path = line.split("  ", 1)
    check(sha(path) == digest, path)
manifest = rows("study-commits.csv")
baseline = manifest[0]["commit"]
check(len(manifest) == len({r["commit"] for r in manifest}) == 13, "revision count")
if args.git:
    check(git("rev-parse", "refs/tags/baseline-v0^{commit}") == baseline, "baseline-v0")
    # Tags pin the experiment. Later revisions of the landing page can move main.
    main = "refs/remotes/origin/main"
    check(git("merge-base", baseline, main) == baseline, "main must descend from baseline-v0")
    check(git("ls-tree", main, "--", "README.md").startswith("100644 blob "),
          "main must contain a regular README.md")
    changed = git("diff", "--no-renames", "--ignore-submodules=none", "--name-only",
                  baseline, main, "--", ".", ":(top,exclude,literal)README.md")
    check(not changed, "main differs from baseline-v0 outside README.md: " + changed)
checks = rows("results/checks.csv")
coverage = {r["snapshot"]: r for r in rows("results/coverage/runs.csv")}
usage = {r["snapshot"]: r for r in rows("results/metrics/usage.csv")}
counts = {"T1": 10, "T2": 21, "T3": 29}
check(len(checks) == 404 and len(usage) == 12 and len(coverage) == 13, "record counts")
for agent in ["claude", "codex"]:
    times, last = [], []
    for rep in (1, 2):
        run = f"{agent}-r{rep}"
        parent, seconds = baseline, 0.0
        required = {}
        for stage, n in counts.items():
            required[stage] = n
            key = run + "-" + stage
            entry, = [r for r in manifest if (r["ref"], r["stage"]) == (run, stage)]
            commit = entry["commit"]
            check(entry["parent"] == parent, "parent " + key)
            check(usage[key]["commit"] == coverage[key]["commit"] == commit, "SHA " + key)
            check(sha(f"tasks/{stage}.md") == entry["task_sha256"] == usage[key]["prompt_sha256"].lower(), "prompt " + key)
            subset = [r for r in checks if r["run"] == run and r["stage"] == stage]
            expected = {(s, j) for s, m in required.items() for j in range(1, m+1)}
            check({(r["suite"], int(r["item"])) for r in subset if r["status"] == "PASS"} == expected, key)
            check(len(subset) == len(expected) == int(entry["cumulative_checks_passed"]) == int(usage[key]["checks_passed"]), "checks " + key)
            if args.git:
                check(git("rev-parse", "refs/tags/" + key + "^{commit}") == commit, "tag " + key)
                check(git("show", "-s", "--format=%P", commit) == parent, "Git parent " + key)
            parent = commit
            seconds += float(usage[key]["elapsed_s"])
        if args.git:
            check(git("rev-parse", "refs/remotes/origin/" + run) == parent, "tip " + run)
        times.append(seconds / 60)
        last.append(coverage[run + "-T3"])
    def pct(field):
        return mean(100 * int(r[field]) / int(r["line_total"]) for r in last)
    print(f"{agent}: mean total {mean(times):.1f} min | T3 service {pct('line_local'):.2f}% | system-only {pct('line_only_system'):.2f}% | combined {pct('line_combined'):.2f}%")
print("OK: 13 revisions, 12 completed tasks, 404 recorded checks including regressions.")
print("Git refs verified." if args.git else "Data verification only. Use --git in a full clone to verify refs.")

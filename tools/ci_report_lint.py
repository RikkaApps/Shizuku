#!/usr/bin/env python3
"""Turn Android lint results into GitHub Actions warnings.

Lint is not a gate here (the repository inherits warnings from libraries), so its
errors are reported as annotations instead of failing the build. Annotations are
readable through api.github.com even when the raw run log is not reachable.

Usage: python3 tools/ci_report_lint.py [report.txt]
"""

import glob
import sys

MAX_LINES = 25
MAX_CHARS = 8000


def find_report(explicit):
    if explicit:
        return explicit
    candidates = sorted(glob.glob("manager/build/reports/lint-results-*.txt"))
    return candidates[0] if candidates else None


def main():
    path = find_report(sys.argv[1] if len(sys.argv) > 1 else None)
    if not path:
        print("::notice title=lint::no lint text report found")
        return

    try:
        with open(path, errors="replace") as handle:
            lines = handle.read().splitlines()
    except OSError as error:
        print("::warning title=lint::cannot read {}: {}".format(path, error))
        return

    errors = [line for line in lines if line.strip().startswith("Error:")]
    if not errors:
        print("::notice title=lint::0 lint errors")
        return

    payload = "\n".join(errors[:MAX_LINES])
    payload = payload.replace("%", "%25").replace("\r", "").replace("\n", "%0A")
    print("::warning title=lint ({} errors)::{}".format(len(errors), payload[:MAX_CHARS]))


if __name__ == "__main__":
    main()

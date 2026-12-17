#!/usr/bin/env python3
"""Echo a failed Gradle build as GitHub Actions annotations.

The run log is served from a host that is not reachable from every network (for
example from the sandbox this repository is developed in), while check-run
annotations are served by api.github.com. So on failure the workflow pipes the
build output through this script, and the interesting lines plus the tail of the
log can then be read with:

    gh api repos/<owner>/<repo>/check-runs/<job-id>/annotations

Usage: python3 tools/ci_report_failure.py [logfile]
"""

import re
import sys

INTERESTING = re.compile(
    r"^e: |^w: .*error|error:|FAILURE:|What went wrong|Caused by|"
    r"Unresolved|not found|Execution failed|Keystore|> Task .* FAILED"
)
MAX_CHARS = 12000
MAX_LINES = 40


def emit(title, lines):
    if not lines:
        return
    payload = "\n".join(lines[:MAX_LINES])
    # escape the annotation protocol: % first, then real newlines
    payload = payload.replace("%", "%25").replace("\r", "").replace("\n", "%0A")
    print("::error title={}::{}".format(title, payload[:MAX_CHARS]))


def main():
    path = sys.argv[1] if len(sys.argv) > 1 else "gradle-build.log"
    try:
        with open(path, errors="replace") as handle:
            lines = handle.read().splitlines()
    except OSError as error:
        print("::error title=report::cannot read {}: {}".format(path, error))
        return

    interesting = [line for line in lines if INTERESTING.search(line)]
    tail = [line for line in lines if line.strip()][-MAX_LINES:]

    emit("gradle errors", interesting or ["(no matching error line)"])
    emit("gradle tail", tail)


if __name__ == "__main__":
    main()

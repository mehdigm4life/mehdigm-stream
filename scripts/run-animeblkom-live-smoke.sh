#!/usr/bin/env bash
set -euo pipefail

if [[ "${ANIMEBLKOM_LIVE_E2E:-}" != "1" ]]; then
  echo "Refusing live requests: set ANIMEBLKOM_LIVE_E2E=1 to opt in." >&2
  exit 2
fi

if [[ -n "${ANIMEBLKOM_BKVIDEO_EMBED_URL:-}" ]]; then
  echo "Using the supplied BKVideo embed URL (path and signed query are not printed)."
elif [[ -n "${ANIMEBLKOM_WATCH_URL:-}" ]]; then
  echo "Using the supplied public episode page (URL and query values are not printed)."
else
  echo "Discovering one recent public episode from the AnimeBlkom homepage."
fi

chmod +x ./gradlew
if [[ -n "${ANDROID_HOME:-}" ]]; then
  printf 'sdk.dir=%s\n' "$ANDROID_HOME" > local.properties
fi

log_dir="${RUNNER_TEMP:-${TMPDIR:-/tmp}}"
mkdir -p "$log_dir"
log="$log_dir/animeblkom-live-smoke.log"
set +e
./gradlew :AnimeBlkom:testDebugUnitTest \
  --tests 'com.animeblkom.AnimeBlkomLiveE2ETest' \
  --no-daemon --stacktrace --console=plain --info > "$log" 2>&1
status=$?
set -e

# Never publish signed query values or cookies in CI logs.
python3 - "$log" <<'PY'
from pathlib import Path
import sys


def scrub_line(line: str) -> str:
    for marker in ("authorization:", "cookie:", "set-cookie:"):
        start = line.lower().find(marker)
        if start >= 0:
            newline = "\n" if line.endswith("\n") else ""
            return line[:start] + marker + " [redacted]" + newline

    # Redact any URL query as a whole, retaining only its host/path for diagnostics.
    cursor = 0
    while True:
        starts = [pos for scheme in ("https://", "http://") if (pos := line.lower().find(scheme, cursor)) >= 0]
        if not starts:
            break
        start = min(starts)
        end = start
        while end < len(line) and line[end] not in " \t\r\n\"'<>],)":
            end += 1
        question = line.find("?", start, end)
        if question >= 0:
            line = line[:question] + "?[query-redacted]" + line[end:]
            cursor = question + len("?[query-redacted]")
        else:
            cursor = end

    # Also scrub token-like key/value pairs outside URLs.
    for key in ("token=", "expires=", "sig=", "signature="):
        cursor = 0
        while True:
            start = line.lower().find(key, cursor)
            if start < 0:
                break
            value_start = start + len(key)
            end = value_start
            while end < len(line) and line[end] not in "& \t\r\n\"'<>],)":
                end += 1
            line = line[:value_start] + "[redacted]" + line[end:]
            cursor = value_start + len("[redacted]")
    return line


text = Path(sys.argv[1]).read_text(encoding="utf-8", errors="replace")
print("".join(scrub_line(line) for line in text.splitlines(keepends=True)), end="")
PY

# Gradle may keep successful test stdout in JUnit XML instead of the console log.
report_status=0
python3 - <<'PY' || report_status=$?
from pathlib import Path
import glob
import sys
import xml.etree.ElementTree as ET

paths = glob.glob("AnimeBlkom/build/test-results/testDebugUnitTest/TEST-com.animeblkom.AnimeBlkomLiveE2ETest.xml")
if not paths:
    print("[AnimeBlkom live] no JUnit result was produced")
    sys.exit(1)

total = passed = skipped = failed = 0
for path in paths:
    try:
        root = ET.parse(path).getroot()
    except (OSError, ET.ParseError):
        continue
    output = root.findtext("system-out") or ""
    if output.strip():
        print("[AnimeBlkom live] captured probe output:")
        print(output.rstrip())
    for case in root.iter("testcase"):
        total += 1
        skip = case.find("skipped")
        failure = case.find("failure")
        if failure is None:
            failure = case.find("error")
        if skip is not None:
            skipped += 1
            reason = (skip.get("message") or skip.text or "no reason").strip()
            print(f"[AnimeBlkom live] skipped: {reason[:1000]}")
        elif failure is not None:
            failed += 1
            message = (failure.get("message") or failure.text or "failed").strip()
            print(f"[AnimeBlkom live] failure: {message[:2000]}")
        else:
            passed += 1

print(f"[AnimeBlkom live] JUnit: total={total} passed={passed} skipped={skipped} failed={failed}")
if total == 0 or passed != total or skipped or failed:
    sys.exit(1)
PY

if [[ "$status" -ne 0 ]]; then
  exit "$status"
fi
exit "$report_status"

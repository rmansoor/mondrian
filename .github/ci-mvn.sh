#!/bin/bash
# Runs mvn, and survives a download that Maven Central or our registry refuses, drops or stalls. Every Maven step in CI
# goes through here: .github/ci-mvn.sh <mvn arguments>
#
# 1. Maven's own retries, for each file: refused (403, 429, 5xx) or the connection reset. By default Maven doesn't retry
#    a 403, and waits half an hour for a stalled download.
# 2. Maven has no setting for a download cut short or stalled, so the whole command runs again after a pause, up to 4
#    times in all, when (and only when) Maven says it stopped on a download. A failed test, a compile error or a file
#    that isn't there (404) fails at once.
#
# CI_MVN_PAUSES: the seconds to wait before each further try.
set -uo pipefail

RETRIES=(
  -Daether.connector.http.retryHandler.count=3
  -Daether.connector.http.retryHandler.interval=5000
  -Daether.connector.http.retryHandler.serviceUnavailable=403,408,429,500,502,503,504
  -Daether.connector.requestTimeout=120000
)
read -ra PAUSES <<< "${CI_MVN_PAUSES:-20 60 120}"
LOG=$(mktemp)
trap 'rm -f "$LOG"' EXIT

# Reads Maven's closing error report only, not what the build or its tests printed before it.
stopped_on_a_download() {
  local report
  report=$(awk '/BUILD FAILURE|Some problems were encountered while processing the POMs/ { r = "" } { r = r $0 "\n" } END { printf "%s", r }' "$LOG" \
    | grep -F '[ERROR]')
  grep -qE 'There are test failures|Compilation failure|in the fork' <<< "$report" && return 1
  grep -qE 'Could not transfer (artifact|metadata)|Unresolveable build extension|Could not download' <<< "$report"
}

for (( try = 0; ; try++ )); do
  mvn "${RETRIES[@]}" "$@" 2>&1 | tee "$LOG"
  status=${PIPESTATUS[0]}
  [ "$status" -eq 0 ] && exit 0
  stopped_on_a_download || exit "$status"
  if [ "$try" -ge "${#PAUSES[@]}" ]; then
    echo "::error title=Maven download::Still failing after $(( try + 1 )) tries"
    exit "$status"
  fi
  echo "::warning title=Maven download::A download failed; trying again in ${PAUSES[$try]} s"
  sleep "${PAUSES[$try]}"
done

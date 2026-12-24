#!/usr/bin/env sh
set -eu

cd "$(dirname "$0")/.."
reports=${PAYROUTE_REPORT_DIR:-test-reports/host}
mkdir -p "$reports"

if [ -n "${PAYROUTE_TEST_DB:-}" ]; then
  echo "Compose test services selected. Host broker pause test is excluded in this runner."
  set -- -DexcludedGroups=host-broker "$@"
else
  docker info --format '{{.ServerVersion}}' || {
    echo "Full verification requires a running Docker engine for Testcontainers." >&2
    exit 1
  }
fi

started=$(date +%s)
code=0
sh ./mvnw -B clean verify "$@" >"$reports/maven.log" 2>&1 || code=$?
cat "$reports/maven.log"
for source in target/surefire-reports target/failsafe-reports target/site/jacoco target/checkstyle-result.xml; do
  if [ -e "$source" ]; then
    cp -R "$source" "$reports/"
  fi
done
printf 'exit=%s elapsed_seconds=%s\n' "$code" "$(( $(date +%s) - started ))" | tee "$reports/result.txt"
exit "$code"

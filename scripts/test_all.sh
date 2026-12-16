#!/usr/bin/env bash
# [test][P-05] Local-only wrapper for the JVM unit-test suite (no device, no APK).
# CI runs the complete suite in .github/workflows/tests.yml; this helper matches
# the CI `clone` variant (which mounts Room schema JSON as test assets).
# Usage: scripts/test_all.sh [gradle-test-filter]
#   e.g. scripts/test_all.sh "com.openminis.app.chat.*"
set -euo pipefail
source "$(dirname "$0")/env.sh"
ensure_toolchain
python3 "$REPO_ROOT/scripts/check_test_manifest.py" --check

cd "$ANDROID_DIR"
FILTER="${1:-}"
if [ -n "$FILTER" ]; then
    ./gradlew --offline -q :app:testCloneUnitTest --tests "$FILTER" 2>&1 | tail -40
else
    ./gradlew --offline -q :app:testCloneUnitTest 2>&1 | tail -40
fi

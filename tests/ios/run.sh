#!/bin/bash
# Local tests only. No Jenkins job, Xcode build, upload command or notification.
set -euo pipefail
cd "$(dirname "$0")/../.."
tests/ios/test-build.sh
for test in tests/ios/test-*.py; do
    /usr/bin/python3 "$test"
done
JAVA_HOME="${JENKINS_TEST_JAVA_HOME:-/opt/homebrew/opt/openjdk@17}" tests/acceptance/run.sh

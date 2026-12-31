#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
export PYTHONPATH="$PWD/resources/unityci/ios"
exec /usr/bin/python3 tests/ios/test_build.py

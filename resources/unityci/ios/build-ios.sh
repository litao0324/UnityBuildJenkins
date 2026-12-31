#!/bin/bash
set -euo pipefail
umask 077
exec /usr/bin/python3 "$(dirname "$0")/ios_build.py" "$@"

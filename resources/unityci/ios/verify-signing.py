#!/usr/bin/env python3
import argparse
import json
from pathlib import Path

from signing import verify_host

parser = argparse.ArgumentParser()
parser.add_argument("--config", required=True, type=Path)
parser.add_argument("--mode", required=True, choices=["Both", "AdHoc", "AppStore"])
args = parser.parse_args()
verify_host(json.loads(args.config.read_text()), args.mode)

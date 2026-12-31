#!/usr/bin/env python3
import argparse
import json
from pathlib import Path

from export_options import write_options

parser = argparse.ArgumentParser()
parser.add_argument("--config", required=True, type=Path)
parser.add_argument("--mode", required=True, choices=["Both", "AdHoc", "AppStore"])
parser.add_argument("--output", required=True, type=Path)
args = parser.parse_args()
write_options(json.loads(args.config.read_text()), args.mode, args.output)

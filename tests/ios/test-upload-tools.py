"""Exercise only the shell status handler. Never invoke altool or copy its credentials."""
import os
from pathlib import Path
import re
import subprocess
import unittest

ROOT = Path(os.environ.get("JENKINS_HOME", Path.home() / ".jenkins")) / "tools"
OLD = '''if [ $? -eq 0 ];then
	echo "Upload succeeded!"
else
	echo "Upload failed!"
fi'''
FIXED = '''upload_status=$?
if [ "$upload_status" -eq 0 ];then
	echo "Upload succeeded!"
else
	echo "Upload failed (exit ${upload_status})!" >&2
fi
exit "$upload_status"'''


def tail(path):
    text = path.read_text()
    command = re.search(r"(?m)^xcrun altool --upload-package .*(?:\\\n[ \t]+-.*)*", text)
    if not command:
        raise ValueError("Unknown upload command")
    lines = text[command.start():].splitlines()
    i = 0
    while lines[i].rstrip().endswith("\\"):
        i += 1
    handler = "\n".join(lines[i+1:]).strip()
    if handler not in (OLD, FIXED):
        raise ValueError("Unknown status handler: " + path.name)
    return handler


def simulate(handler, code):
    assert handler in (OLD, FIXED)
    return subprocess.run(["/bin/bash", "-s"], input=f"(exit {code})\n" + handler, text=True,
                          capture_output=True, env={"PATH":"/usr/bin:/bin"})


class UploadTest(unittest.TestCase):
    def test_handlers(self):
        for suffix in ("", "LongWind", "OrangeOne"):
            path = ROOT / ("UploadAppStoreTool" + suffix + ".sh")
            if not path.is_file():
                self.skipTest("Build-host upload tools unavailable")
            handler = tail(path)
            if suffix == "OrangeOne":
                self.assertEqual(handler, FIXED)
            for code in (0, 42):
                actual = simulate(handler, code)
                self.assertEqual(actual.returncode, code if handler == FIXED else 0)
                candidate = simulate(FIXED, code)
                self.assertEqual(candidate.returncode, code)
                self.assertIn("failed" if code else "succeeded", candidate.stderr if code else candidate.stdout)
                print(path.name, "simulated", code, "installed", actual.returncode, "candidate", candidate.returncode)


if __name__ == "__main__":
    unittest.main()

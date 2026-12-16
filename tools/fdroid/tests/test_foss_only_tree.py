"""ZC-2058: tools/fdroid/foss-only-tree.sh strips the store/CI tooling from a copy of the tracked tree and refuses a
drifted tree. Run: python3 -m unittest discover -s tools/fdroid/tests"""
import re
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[3]
SCRIPT = ROOT / "tools" / "fdroid" / "foss-only-tree.sh"
FLAGGED = re.compile(
    r'id\("wtf\.emulator\.gradle"\)|emulator-wtf-conventions|com\.osacky|fladle \{|androidpublisher|google-auth-library'
    r'|com\.google\.gms:google-services|firebase-crashlytics-gradle|maven\.emulator\.wtf|storage\.googleapis\.com/r8'
    r'|oss\.sonatype\.org|central\.sonatype\.com|-Xmx[7-9]g'
)


class FossOnlyTree(unittest.TestCase):
    def setUp(self):
        self.tmp = Path(tempfile.mkdtemp(prefix="foss-only-"))
        files = subprocess.run(["git", "-C", str(ROOT), "ls-files", "-z"], capture_output=True, check=True).stdout
        for rel in filter(None, files.decode().split("\0")):
            src = ROOT / rel
            if rel.startswith("fastlane/") or not src.is_file():
                continue
            dst = self.tmp / rel
            dst.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(src, dst)

    def tearDown(self):
        shutil.rmtree(self.tmp, ignore_errors=True)

    def run_script(self):
        return subprocess.run(["bash", str(SCRIPT), str(self.tmp)], capture_output=True, text=True)

    def test_strips_every_flagged_reference_from_build_files(self):
        r = self.run_script()
        self.assertEqual(r.returncode, 0, r.stderr)
        hits = []
        for f in self.tmp.rglob("*"):
            if f.is_file() and (f.suffix in (".kts", ".properties", ".lockfile")) and "tools" not in f.parts:
                for n, line in enumerate(f.read_text(errors="replace").splitlines(), 1):
                    if FLAGGED.search(line) and not line.lstrip().startswith("//"):
                        hits.append(f"{f.relative_to(self.tmp)}:{n}")
        self.assertEqual(hits, [])
        self.assertFalse((self.tmp / "ui-screenshot-test").exists())
        self.assertIn("-Xmx6g", (self.tmp / "gradle.properties").read_text())

    def test_a_second_run_stops_on_the_drifted_tree(self):
        self.assertEqual(self.run_script().returncode, 0)
        r = self.run_script()
        self.assertEqual(r.returncode, 1)
        self.assertIn("drifted", r.stderr)


if __name__ == "__main__":
    unittest.main()

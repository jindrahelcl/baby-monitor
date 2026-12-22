"""Private release staging uses the same Make target as a real deployment."""
from pathlib import Path
import stat
import subprocess
from tempfile import TemporaryDirectory
import unittest
from zipfile import ZipFile


ROOT = Path(__file__).resolve().parents[2]


class StagingTest(unittest.TestCase):
    def test_only_a_valid_package_replaces_the_staged_file(self):
        with TemporaryDirectory() as state:
            path = Path(state)
            dest = path / "update.apk"
            src = path / "test release.apk"
            bundle = path / "test release.zip"

            def stage(source, expected):
                run = subprocess.run(
                    ["make", "android-update", f"state={state}", f"APK={source}"],
                    cwd=ROOT, capture_output=True, timeout=10)
                self.assertEqual(run.returncode == 0, expected)

            with ZipFile(src, "w") as archive:
                archive.writestr("AndroidManifest.xml", b"fixture")
                archive.writestr("classes.dex", b"fixture")
            stage(src, True)
            self.assertEqual(dest.read_bytes(), src.read_bytes())
            self.assertEqual(stat.S_IMODE(dest.stat().st_mode), 0o600)
            with ZipFile(bundle, "w") as archive:
                archive.write(src, "release.apk")
            dest.unlink()
            stage(bundle, True)
            self.assertEqual(dest.read_bytes(), src.read_bytes())
            with ZipFile(bundle, "a") as archive:
                archive.writestr("second.apk", b"invalid")
            stage(bundle, False)
            stage(ROOT / "README.md", False)
            self.assertEqual(dest.read_bytes(), src.read_bytes())

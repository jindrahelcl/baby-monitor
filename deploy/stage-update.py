"""Install one private Android update from an APK or a single-APK ZIP."""
import io
import os
from pathlib import Path
import sys
import tempfile
import zipfile

MAX_BYTES = 32 * 1024 * 1024


def stage(source, destination):
    if source.stat().st_size > MAX_BYTES:
        raise ValueError("Update too large")
    data = source.read_bytes()
    if source.suffix.lower() == ".zip":
        with zipfile.ZipFile(io.BytesIO(data)) as archive:
            items = archive.infolist()
            if len(items) != 1 or not items[0].filename.lower().endswith(".apk") or items[0].file_size > MAX_BYTES:
                raise ValueError("Expected a single APK")
            data = archive.read(items[0])
    # The receiver checks the package ID, version and signer before opening
    # the system installer. Catch wrong files here before replacing a release.
    with zipfile.ZipFile(io.BytesIO(data)) as apk:
        if not {"AndroidManifest.xml", "classes.dex"} <= set(apk.namelist()):
            raise ValueError("Expected an Android package")
    directory = destination.parent.stat()
    with tempfile.NamedTemporaryFile(dir=destination.parent, delete=False) as out:
        try:
            out.write(data)
            out.flush()
            if os.geteuid() == 0:
                os.fchown(out.fileno(), directory.st_uid, directory.st_gid)
            os.replace(out.name, destination)
        finally:
            Path(out.name).unlink(missing_ok=True)


if __name__ == "__main__":
    try:
        stage(Path(sys.argv[1]), Path(sys.argv[2]))
    except (OSError, ValueError, RuntimeError, zipfile.BadZipFile):
        sys.exit("Could not stage update. Use a release APK or a ZIP containing just that APK.")

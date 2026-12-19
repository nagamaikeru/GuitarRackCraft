# SPDX-License-Identifier: GPL-3.0-or-later
import io
import pathlib
import sys
import tarfile
import tempfile
import unittest
import zipfile

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[2] / "tools"))
from legacy_backup import HEADER, convert, verify, safe_link


class BackupTest(unittest.TestCase):
    def test_legacy_archive_whitelist_and_wine_links(self):
        raw = io.BytesIO()
        def entry(tar, name, contents):
            info = tarfile.TarInfo(name)
            info.size = len(contents)
            tar.addfile(info, io.BytesIO(contents))
        with tarfile.open(fileobj=raw, mode="w") as tar:
            entry(tar, "files/hrtf_sofa/Listening Test.sofa", b"sofa fixture")
            entry(tar, "files/vst_plugins/registry.json", b"[]")
            entry(tar, "shared_prefs/music.xml", b"<map />")
            entry(tar, "shared_prefs/tone3000_prefs.xml", b"not for migration")
            entry(tar, "files/wineprefix_vx/../../bad", b"outside")
            for drive, target in (("c:", "../drive_c"), ("z:", "/"), ("d:", "/storage/emulated/0")):
                link = tarfile.TarInfo("files/wineprefix_vx/dosdevices/" + drive)
                link.type = tarfile.SYMTYPE
                link.linkname = target
                tar.addfile(link)
        raw.seek(0)
        with tempfile.TemporaryDirectory() as tmp:
            out = pathlib.Path(tmp) / "migration.zip"
            self.assertEqual(convert(raw, out), 1)
            verify(out)
            with zipfile.ZipFile(out) as z:
                self.assertEqual(z.read("GRC-MIGRATION"), HEADER)
                self.assertEqual(z.read("files/hrtf_sofa/Listening Test.sofa"), b"sofa fixture")
                self.assertEqual(z.read("links/files/wineprefix_vx/dosdevices/c:"), b"../drive_c")
                self.assertEqual(z.read("links/files/wineprefix_vx/dosdevices/z:"), b"/")
                self.assertNotIn("shared_prefs/tone3000_prefs.xml", z.namelist())
                self.assertNotIn("files/wineprefix_vx/../../bad", z.namelist())
        self.assertIsNone(safe_link("files/wineprefix_vx/dosdevices/c:", "../../../../.."))


if __name__ == "__main__":
    unittest.main()

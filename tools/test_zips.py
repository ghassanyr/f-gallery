"""Run with: tools/.venv/Scripts/python tools/test_zips.py"""
import hashlib, pathlib, tempfile, unittest, zipfile

import zips
from index import File


def md5(data):
    return hashlib.md5(data).hexdigest()


class Zips(unittest.TestCase):
    def test_compare(self):
        with tempfile.TemporaryDirectory() as folder:
            with zipfile.ZipFile(pathlib.Path(folder) / "a.zip", "w") as z:
                for name, data in {"x/in.jpg": b"one", "renamed.jpg": b"two", "big.mp4": b"three", "new.mp4": b"four",
                                   "y/new again.mp4": b"four", "same.jpg": b"new!", "notes.txt": b"no"}.items():
                    z.writestr(name, data)
            entries = zips.read_zips(pathlib.Path(folder))
        files = [File("p/in.jpg", 3, "", md5(b"one")), File("p/other name.jpg", 3, "", md5(b"two")),
                 File("p/big.mp4", 5, "", ""), File("p/same.jpg", 4, "", md5(b"old!"))]
        present, repeats, missing = zips.compare(entries, files, {"p/big.mp4": md5(b"three")})
        self.assertEqual([e.name for e in present], ["x/in.jpg", "renamed.jpg", "big.mp4"])
        self.assertEqual([e.name for e in repeats], ["y/new again.mp4"])
        self.assertEqual([e.name for e in missing], ["new.mp4", "same.jpg"])
        # Without the checksum of the large file nothing is assumed.
        self.assertIn("big.mp4", [e.name for e in zips.compare(entries, files, {})[2]])

    def test_names_never_collide(self):
        some = [zips.Entry("a.zip", n, 1, str(i)) for i, n in enumerate(("a/v.mp4", "b/V.mp4", "v (2).mp4", "../../w.mp4"))]
        self.assertEqual(list(zips.targets(some, ["v.mp4"]).values()), ["v (2).mp4", "V (3).mp4", "v (2) (2).mp4", "w.mp4"])


if __name__ == "__main__":
    unittest.main()

"""Run with: tools/.venv/Scripts/python tools/test_index.py"""
import datetime as dt, gzip, io, json, pathlib, tempfile, unittest

from PIL import Image
import index
from index import File


class Dates(unittest.TestCase):
    def test_names(self):
        for name, want in {
            "DCIM/Camera/IMG_20240131_142233_123.jpg": "2024-01-31T14:22:33",
            "a/20240131_142233.mp4": "2024-01-31T14:22:33",
            "a/PXL_20240131_142233123.jpg": "2024-01-31T14:22:33",
            "a/Screenshot_20240131-142233.jpg": "2024-01-31T14:22:33",
            "a/Screenshot_2024-01-31-14-22-33-50_ab.jpg": "2024-01-31T14:22:33",
            "a/WhatsApp Image 2024-01-31 at 14.22.33.jpeg": "2024-01-31T14:22:33",
            "a/IMG-20240131-WA0012.jpg": "2024-01-31T12:00:12",
        }.items():
            self.assertEqual(index.date_from_name(name).isoformat(), want, name)

    def test_epoch(self):
        want = dt.datetime.fromtimestamp(1700000000).replace(microsecond=0)
        self.assertEqual(index.date_from_name("a/1700000000000.jpg").replace(microsecond=0), want)
        self.assertEqual(index.date_from_name("a/FB_IMG_1700000000000.jpg").replace(microsecond=0), want)

    def test_no_date(self):
        for name in ("a/BILD0001.JPG", "a/20241399_000000.jpg", "a/cat.png", "2024-01-31/cat.png", "a/99999999999999999.jpg", "a/20990101_000000.jpg"):
            self.assertIsNone(index.date_from_name(name), name)


class Photos(unittest.TestCase):
    def jpeg(self, size, **exif):
        image, tags = Image.new("RGB", size, (200, 30, 30)), Image.Exif()
        tags[0x0112] = exif.get("turn", 1)
        if "date" in exif:
            tags.get_ifd(0x8769)[0x9003] = exif["date"]
        out = io.BytesIO()
        image.save(out, "JPEG", exif=tags)
        return out.getvalue()

    def test_turned_photo(self):
        about, thumb = index.read_photo(self.jpeg((4000, 3000), turn=6, date="2020:05:06 07:08:09"))
        self.assertEqual((about["w"], about["h"]), (3000, 4000))
        self.assertEqual(Image.open(io.BytesIO(thumb)).size, (360, 480))
        self.assertEqual(about["taken"], dt.datetime(2020, 5, 6, 7, 8, 9))

    def test_sizes(self):
        for size, want in (((100, 50), (100, 50)), ((1000, 10000), (72, 720)), ((1, 3000), (1, 720))):
            _, thumb = index.read_photo(self.jpeg(size))
            self.assertEqual(Image.open(io.BytesIO(thumb)).size, want)

    def test_impossible_date_is_ignored(self):
        for date in ("0000:00:00 00:00:00", "1970:01:01 00:00:00", "nonsense"):
            self.assertIsNone(index.read_photo(self.jpeg((50, 50), date=date))[0]["taken"])

    def test_modes(self):
        for mode in ("P", "L", "LA", "RGBA", "CMYK", "I;16", "1"):
            out = io.BytesIO()
            Image.new(mode, (40, 40)).save(out, "TIFF" if mode == "CMYK" else "PNG")
            self.assertTrue(index.read_photo(out.getvalue())[1], mode)


class Packs(unittest.TestCase):
    def test_index_points_at_the_right_bytes(self):
        with tempfile.TemporaryDirectory() as folder:
            index.CACHE, index.PACK_BYTES = pathlib.Path(folder), 25
            db = index.open_cache()
            files = [File(f"a/{n}.jpg", 10, "2024-01-01T00:00:00", f"{n:032d}") for n in range(9)]
            files.append(files[3]._replace(path="b/copy.jpg"))
            def add(some):
                for f in some:
                    db.execute("insert into item values(?,null,1,1,null,'000000',?,null,null,null)", (index.content_id(f), b"thumb-" + f.md5[-1:].encode()))
            add(files[:5]); index.pack(db)
            before = set((index.CACHE / "packs").iterdir())
            add(files[5:9]); index.pack(db)
            self.assertLess(before, set((index.CACHE / "packs").iterdir()))
            index.build_index(db, files)
            head, *lines = gzip.decompress((index.CACHE / "index.json.gz").read_bytes()).decode().split("\n")
            self.assertEqual((json.loads(head)["files"], len(lines)), (10, 10))
            for e in map(json.loads, lines):
                data = (index.CACHE / "packs" / e["pack"]).read_bytes()[e["start"]:e["start"] + e["length"]]
                self.assertEqual(data, b"thumb-" + e["md5"][-1:].encode())
            db.close()


if __name__ == "__main__":
    unittest.main()

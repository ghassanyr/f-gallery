"""A made-up library on a local S3 server, for trying the app without touching the real bucket.

    tools/.venv/Scripts/python tools/testserver.py

Bucket "test", access key "key", secret "secret". The emulator reaches it at http://10.0.2.2:9321
"""
import base64, colorsys, datetime as dt, hashlib, http.client, http.server, io, os, pathlib, random, shutil, subprocess, sys, time

from PIL import Image, ImageDraw, ImageFilter

import index
from index import File

PORT = 9321
HOME = index.CACHE / "testbucket"
PHOTOS = 8000


def picture(n, size):
    rng = random.Random(n)
    small = Image.new("RGB", (8, 6))
    hue = rng.random()
    small.putdata([tuple(int(255 * c) for c in colorsys.hsv_to_rgb((hue + rng.random() * .15) % 1, .3 + rng.random() * .5, .3 + .7 * rng.random())) for _ in range(48)])
    image = small.resize(size, Image.Resampling.BICUBIC)
    draw = ImageDraw.Draw(image)
    for _ in range(25):
        x, y, r = rng.random() * size[0], rng.random() * size[1], rng.random() * size[0] / 8
        draw.ellipse((x - r, y - r, x + r, y + r), fill=tuple(rng.randrange(256) for _ in range(3)))
    draw.text((size[0] * .05, size[1] * .05), str(n), fill="white", font_size=size[1] // 5)
    return image


def jpeg(image):
    out = io.BytesIO()
    image.save(out, "JPEG", quality=80)
    return out.getvalue()


def build():
    bucket = HOME / "test"
    shutil.rmtree(HOME, ignore_errors=True)
    albums = ["DCIM/Camera"] * 5 + ["Pictures/WhatsApp"] * 2 + ["DCIM/Screenshots", "MyAlbums/skate", "Pictures/friends"]
    for name in set(albums) | {"Pictures/.thumbnails", "Documents"}:
        (bucket / name).mkdir(parents=True)
    bases = []
    for n in range(80):
        image = picture(n, [(800, 600), (600, 800), (800, 450), (360, 800)][n % 4])
        bases.append((jpeg(image), *index.shrink(image), image.size))
    (bucket / "Documents/notes.txt").write_text("not a picture")
    (bucket / "Pictures/.thumbnails/1.jpg").write_bytes(bases[0][0])

    index.CACHE = HOME / "cache"
    db, files, rng = index.open_cache(), [], random.Random(1)
    when = dt.datetime(2026, 12, 31, 20)

    def add(path, data, about, thumb, listed=True):
        (bucket / path).write_bytes(data)
        file = File(path, len(data), "2026-12-31T20:00:00", hashlib.md5(data).hexdigest())
        if listed:
            files.append(file)
            db.execute("insert or ignore into item values(?,?,?,?,?,?,?,null,null,null)",
                       (index.content_id(file), about["taken"], about["w"], about["h"], about["seconds"], about["color"], thumb))

    for n in range(PHOTOS):
        when -= dt.timedelta(seconds=rng.expovariate(1 / 13000))
        data, thumb, color, (w, h) = bases[rng.randrange(len(bases))]
        # Bytes after the end of a JPEG are ignored, and make each file different.
        add(f"{albums[rng.randrange(len(albums))]}/IMG_{when:%Y%m%d_%H%M%S}_{n}.jpg", data + str(n).encode(),
            dict(taken=when.isoformat(timespec="seconds"), w=w, h=h, seconds=None, color=color), thumb)
    newest = dt.datetime(2026, 12, 31, 21)
    for n in range(12):     # the size of a real camera photo
        image = picture(1000 + n, (4000, 3000) if n % 3 else (3000, 4000)).filter(ImageFilter.UnsharpMask())
        thumb, color = index.shrink(image)
        add(f"DCIM/Camera/big_{n}.jpg", jpeg(image), dict(taken=(newest + dt.timedelta(minutes=n)).isoformat(), w=image.width, h=image.height, seconds=None, color=color), thumb)
    same = (bucket / "DCIM/Camera/big_0.jpg").read_bytes()
    add("MyAlbums/skate/same as big_0.jpg", same, dict(taken=None, w=3000, h=4000, seconds=None, color="000000"), b"")
    add("Pictures/friends/IMG_20261231_220000 not in the index.jpg", jpeg(picture(7777, (1600, 1200))), {}, b"", listed=False)
    for n, (size, seconds, rate) in enumerate((("1280x720", 8, "2M"), ("720x1280", 20, "4M"), ("1920x1080", 90, "20M"))):
        target = HOME / "v.mp4"     # like a camera, the table of contents is at the end
        subprocess.run(["ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", f"testsrc2=size={size}:rate=30:duration={seconds}", "-f", "lavfi", "-i",
                        f"sine=frequency=330:duration={seconds}", "-c:v", "libx264", "-preset", "ultrafast", "-b:v", rate, "-minrate", rate, "-maxrate", rate,
                        "-bufsize", rate, "-pix_fmt", "yuv420p", "-c:a", "aac", str(target)], check=True)
        w, h = map(int, size.split("x"))
        thumb, color = index.shrink(picture(2000 + n, (w, h)))
        add(f"DCIM/Camera/clip_{n}.mp4", target.read_bytes(), dict(taken=(newest + dt.timedelta(minutes=30 + n)).isoformat(), w=w, h=h, seconds=seconds, color=color), thumb)
        target.unlink()
    db.commit()
    index.pack(db)
    index.build_index(db, files)
    db.close()
    shutil.move(index.CACHE / "packs", bucket / ".fgallery/packs")
    shutil.move(index.CACHE / "index.json.gz", bucket / ".fgallery/index.json.gz")
    shutil.rmtree(index.CACHE)


DELAY = float(os.environ.get("FGALLERY_TEST_DELAY", 0))    # seconds for each upload, to have time to interrupt it


class Corrector(http.server.BaseHTTPRequestHandler):
    """Passes everything on to rclone. Its answer to a request for part of a file has the status 200 instead of 206,
    which Android's video player refuses. Hetzner answers correctly."""
    protocol_version = "HTTP/1.1"
    rules = None    # rclone knows no cleanup rules

    def lifecycle(self, body):
        answer, status = b"", 200
        if self.command == "PUT":
            right = base64.b64encode(hashlib.md5(body).digest()).decode()
            if self.headers.get("Content-MD5") == right:
                Corrector.rules = body
            else:
                status, answer = 400, b"<Error><Code>InvalidDigest</Code></Error>"
        elif Corrector.rules is None:
            status, answer = 404, b"<Error><Code>NoSuchLifecycleConfiguration</Code></Error>"
        else:
            answer = Corrector.rules
        self.send_response_only(status)
        self.send_header("Content-Length", str(len(answer)))
        self.end_headers()
        self.wfile.write(answer)

    def handle_any(self):
        body = self.rfile.read(int(self.headers.get("Content-Length") or 0))
        if self.path.partition("?")[2].startswith("lifecycle"):
            return self.lifecycle(body)
        if self.command == "PUT":
            time.sleep(DELAY)
        there = http.client.HTTPConnection("127.0.0.1", PORT + 1, timeout=60)
        there.putrequest(self.command, self.path, skip_host=True, skip_accept_encoding=True)
        for k, v in self.headers.items():
            there.putheader(k, v)
        there.endheaders(body)
        answer = there.getresponse()
        self.send_response_only(206 if answer.status == 200 and answer.getheader("Content-Range") else answer.status)
        sized = answer.getheader("Content-Length") is not None
        for k, v in answer.getheaders():
            if k.lower() not in ("transfer-encoding", "connection"):
                self.send_header(k, v)
        if not sized:
            self.send_header("Connection", "close")
            self.close_connection = True
        self.end_headers()
        try:
            shutil.copyfileobj(answer, self.wfile, 1 << 18)
        except OSError:     # the player often stops in the middle
            self.close_connection = True
        there.close()

    do_GET = do_PUT = do_HEAD = do_DELETE = do_POST = handle_any

    def log_message(self, *_):
        pass


if __name__ == "__main__":
    if not (HOME / "test/.fgallery/index.json.gz").exists():
        build()
    server = subprocess.Popen(["rclone", "serve", "s3", str(HOME), "--addr", f"127.0.0.1:{PORT + 1}", "--auth-key", "key,secret", "--log-level", "ERROR"])
    try:
        print(f"ready on port {PORT}", flush=True)
        http.server.ThreadingHTTPServer(("127.0.0.1", PORT), Corrector).serve_forever()
    finally:
        server.kill()

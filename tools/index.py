"""Makes thumbnails and an index of every photo and video in the bucket, and stores them in .fgallery/.

    tools/.venv/Scripts/python tools/index.py               do everything that is new
    tools/.venv/Scripts/python tools/index.py --no-upload   only fill the local cache
    tools/.venv/Scripts/python tools/index.py --sample 60   try it on 60 files spread over the library

Nothing outside .fgallery/ is written. Finished work is kept in tools/cache, so it can be stopped and run again.
rclone does all the talking to the bucket, so the keys stay in its own configuration.
"""
import argparse, base64, collections, concurrent.futures as futures, datetime as dt, gzip, hashlib, io, json
import os, pathlib, re, secrets, shutil, socket, sqlite3, subprocess, sys, time, urllib.error, urllib.parse, urllib.request

from PIL import Image, ImageFile, ImageOps
import pillow_heif

pillow_heif.register_heif_opener()
Image.MAX_IMAGE_PIXELS = 300_000_000

REMOTE = "san-s3:san"
# The remote's own address has the bucket name in it, which hides the bucket from rclone.
ENDPOINT = "https://hel1.your-objectstorage.com"
HOME = ".fgallery"
CACHE = pathlib.Path(__file__).parent / "cache"
PHOTOS = "jpg jpeg png webp heic heif gif bmp avif".split()
VIDEOS = "mp4 mov mkv 3gp webm avi m4v".split()
SHORT, LONG = 360, 720      # thumbnail: length of the short side, and the most for the long side
PACK_BYTES = 8_000_000
ENV = {**os.environ, "RCLONE_S3_ENDPOINT": ENDPOINT, "RCLONE_USE_SERVER_MODTIME": "true",
       "RCLONE_S3_NO_CHECK_BUCKET": "true"}    # never try to create the bucket

File = collections.namedtuple("File", "path size modified md5")


class Unreachable(Exception):
    """The file could not be fetched. It is tried again on the next run."""


# ---------------------------------------------------------------- dates

def sane(when):
    return when if when and dt.datetime(1990, 1, 1) <= when <= dt.datetime.now() + dt.timedelta(days=2) else None


def local(when):
    """A moment with a time zone, as the clock on this PC would have shown it."""
    return when.astimezone().replace(tzinfo=None)


def date_from_name(path):
    name = path.rsplit("/", 1)[-1]
    m = re.search(r"(?<!\d)((?:19|20)\d\d)[-_.]?(\d\d)[-_.]?(\d\d)(?:[-_. T]*(?:at )?(\d\d)[-_.:]?(\d\d)[-_.:]?(\d\d)(?:\d{3})?(?!\d))?(?:-WA(\d+))?", name)
    if m:
        y, mo, d, h, mi, s, wa = m.groups()
        try:
            if h:
                when = dt.datetime(*map(int, (y, mo, d, h, mi, s)))
            else:   # WhatsApp gives only the day and a counter: noon, in the order of the counter
                when = dt.datetime(int(y), int(mo), int(d), 12) + dt.timedelta(seconds=min(int(wa or 0), 9999))
            if sane(when):
                return when
        except ValueError:
            pass
    m = re.search(r"(?<!\d)(1[0-9]{12})(?!\d)", name)
    return sane(local(dt.datetime.fromtimestamp(int(m[1]) / 1000, dt.timezone.utc))) if m else None


def exif_date(image):
    try:
        exif = image.getexif()
        inner = exif.get_ifd(0x8769)
        for text in (inner.get(0x9003), inner.get(0x9004), exif.get(0x0132)):
            m = re.match(r"(\d{4}):(\d\d):(\d\d) (\d\d):(\d\d):(\d\d)", str(text or ""))
            if m:
                try:
                    when = sane(dt.datetime(*map(int, m.groups())))
                except ValueError:
                    continue
                if when:
                    return when
    except Exception:   # broken EXIF must not cost us the picture
        pass
    return None


# ---------------------------------------------------------------- thumbnails

def shrink(image):
    """Returns the thumbnail as WebP, and the average colour."""
    image = image.convert("RGBA" if image.mode in ("P", "LA", "PA") or "transparency" in image.info else image.mode)
    if image.mode == "RGBA":
        flat = Image.new("RGB", image.size, "white")
        flat.paste(image, mask=image.getchannel("A"))
        image = flat
    image = image.convert("RGB")
    w, h = image.size
    scale = min(1, SHORT / min(w, h), LONG / max(w, h))
    image = image.resize((max(1, round(w * scale)), max(1, round(h * scale))), Image.Resampling.LANCZOS, reducing_gap=2)
    out = io.BytesIO()
    image.save(out, "WEBP", quality=72, method=4)
    return out.getvalue(), "%02x%02x%02x" % image.resize((1, 1), Image.Resampling.BOX).getpixel((0, 0))


def read_photo(data):
    image = Image.open(io.BytesIO(data))
    taken = exif_date(image)
    turned = image.getexif().get(0x0112, 1) in (5, 6, 7, 8)
    w, h = image.size
    image.draft("RGB", (LONG * 2, LONG * 2))    # lets the JPEG decoder skip detail we throw away
    thumb, color = shrink(ImageOps.exif_transpose(image))
    return dict(taken=taken, w=h if turned else w, h=w if turned else h, seconds=None, color=color), thumb


def run(command, seconds):
    try:
        done = subprocess.run(command, capture_output=True, timeout=seconds)
    except subprocess.TimeoutExpired:
        raise Unreachable("took too long")
    if done.returncode:
        message = done.stderr.decode(errors="replace").strip().splitlines()
        message = re.sub(r"http://\S+", "", message[-1]) if message else "failed"
        raise (Unreachable if re.search(r"HTTP error|Connection|timed out|I/O error|Server returned", message) else ValueError)(message)
    return done.stdout


def read_video(url):
    about = json.loads(run(["ffprobe", "-v", "error", "-rw_timeout", "60000000", "-of", "json", "-show_format", "-show_streams", url], 180))
    stream = next((s for s in about["streams"] if s["codec_type"] == "video"), None)
    if not stream:
        raise ValueError("no picture in this video")
    seconds = float(about["format"].get("duration") or stream.get("duration") or 0)
    frame = b""
    for start in (min(1, seconds / 3), 0):     # the first frame is often black
        frame = run(["ffmpeg", "-v", "error", "-threads", "2", "-rw_timeout", "60000000", "-ss", f"{start:.2f}", "-i", url,
                     "-map", "0:V:0", "-frames:v", "1", "-f", "image2pipe", "-c:v", "png", "-"], 300)
        if frame:
            break
    if not frame:
        raise ValueError("no readable frame")
    image = Image.open(io.BytesIO(frame))   # already turned the right way up
    w, h = stream["width"], stream["height"]
    if (w > h) != (image.width > image.height):
        w, h = h, w
    thumb, color = shrink(image)
    taken = None
    try:
        taken = sane(local(dt.datetime.fromisoformat(about["format"]["tags"]["creation_time"])))
    except (KeyError, ValueError, OSError, OverflowError):
        pass
    return dict(taken=taken, w=w, h=h, seconds=round(seconds, 1), color=color), thumb


# ---------------------------------------------------------------- bucket

def rclone(*args):
    done = subprocess.run(["rclone", *args], capture_output=True, env=ENV)
    if done.returncode:
        sys.exit("rclone failed:\n" + done.stderr.decode(errors="replace")[-1500:])
    return done.stdout.decode("utf-8")


def list_bucket():
    wanted = ["--ignore-case", "--filter", "- .*/**", "--filter", "+ *.{%s}" % ",".join(PHOTOS + VIDEOS), "--filter", "- *"]
    with futures.ThreadPoolExecutor(2) as pool:
        plain = pool.submit(rclone, "lsf", REMOTE, "-R", "--files-only", "--fast-list", "--format", "stp", "--separator", "|", *wanted)
        sums = pool.submit(rclone, "md5sum", REMOTE, "--fast-list", "--checkers", "32", *wanted)
    md5 = {line[34:]: line[:32].strip() for line in sums.result().split("\n") if line}
    files = []
    for line in plain.result().split("\n"):
        if line:
            size, modified, path = line.split("|", 2)
            files.append(File(path, int(size), modified.replace(" ", "T"), md5.get(path, "")))
    return files


class Reader:
    """Serves the bucket, read only, to this PC alone. That gives ffmpeg parts of a file without the keys."""

    def __enter__(self):
        with socket.socket() as s:
            s.bind(("127.0.0.1", 0))
            port = s.getsockname()[1]
        user, password = "index", secrets.token_hex(16)
        self.base = f"http://{user}:{password}@127.0.0.1:{port}/"
        self.plain = f"http://127.0.0.1:{port}/"
        self.auth = {"Authorization": "Basic " + base64.b64encode(f"{user}:{password}".encode()).decode()}
        self.process = subprocess.Popen(
            ["rclone", "serve", "http", REMOTE, "--addr", f"127.0.0.1:{port}", "--read-only", "--no-modtime", "--dir-cache-time", "24h",
             "--buffer-size", "0", "--vfs-read-chunk-size", "2M", "--vfs-read-chunk-size-limit", "32M", "--log-level", "ERROR"],
            env={**ENV, "RCLONE_USER": user, "RCLONE_PASS": password}, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        for _ in range(100):
            try:
                socket.create_connection(("127.0.0.1", port), 1).close()
                return self
            except OSError:
                time.sleep(0.1)
        self.process.kill()
        sys.exit("rclone did not start")

    def __exit__(self, *_):
        self.process.kill()
        self.process.wait()

    def url(self, path):
        return self.base + urllib.parse.quote(path)

    def fetch(self, file):
        for attempt in range(3):
            try:
                request = urllib.request.Request(self.plain + urllib.parse.quote(file.path), headers=self.auth)
                with urllib.request.urlopen(request, timeout=90) as answer:
                    data = answer.read()
                if len(data) == file.size:
                    return data
                problem = f"got {len(data)} of {file.size} bytes"
            except (OSError, urllib.error.URLError) as e:
                problem = str(e)
            time.sleep(1 + attempt * 2)
        raise Unreachable(problem)


# ---------------------------------------------------------------- local cache

def content_id(file):
    """Equal for equal content. Files without a checksum are known by their place and size."""
    return f"{file.md5}-{file.size}" if file.md5 else "path-" + hashlib.sha1(f"{file.size}|{file.path}".encode()).hexdigest()


def is_video(path):
    return path.rsplit(".", 1)[-1].lower() in VIDEOS


def open_cache():
    CACHE.mkdir(exist_ok=True)
    db = sqlite3.connect(CACHE / "index.db")
    db.execute("create table if not exists item(id text primary key, taken text, w int, h int, seconds real, color text, "
               "thumb blob, error text, pack text, start int)")
    return db


def work(reader, file):
    if is_video(file.path):
        return read_video(reader.url(file.path))
    data = reader.fetch(file)
    try:
        return read_photo(data)
    except Exception as e:
        raise ValueError(f"{type(e).__name__}: {e}")


def fill(db, files):
    known = {row[0] for row in db.execute("select id from item")}
    todo = {}
    for file in files:
        if content_id(file) not in known:
            todo.setdefault(content_id(file), file)
    print(f"{len(files)} photos and videos, {len(todo)} to do", flush=True)
    if not todo:
        return 0
    unreachable, done, shown, begun = [], 0, time.time(), time.time()
    with Reader() as reader, futures.ThreadPoolExecutor(24) as photos, futures.ThreadPoolExecutor(6) as videos:
        jobs = {(videos if is_video(f.path) else photos).submit(work, reader, f): (i, f) for i, f in todo.items()}
        try:
            for job in futures.as_completed(jobs):
                item, file = jobs[job]
                try:
                    about, thumb = job.result()
                    taken = about["taken"].isoformat(timespec="seconds") if about["taken"] else None
                    db.execute("insert into item values(?,?,?,?,?,?,?,null,null,null)",
                               (item, taken, about["w"], about["h"], about["seconds"], about["color"], thumb))
                except Unreachable as e:
                    unreachable.append((file.path, str(e)))
                except Exception as e:
                    db.execute("insert into item(id, error) values(?,?)", (item, str(e)[:300]))
                done += 1
                if done % 50 == 0:
                    db.commit()
                if time.time() - shown > 20:
                    shown = time.time()
                    print(f"  {done}/{len(todo)} after {shown - begun:.0f} s", flush=True)
        except BaseException:
            photos.shutdown(wait=False, cancel_futures=True)
            videos.shutdown(wait=False, cancel_futures=True)
            raise
        finally:
            db.commit()
    for path, why in unreachable[:20]:
        print(f"!! not fetched: {path}: {why}")
    return len(unreachable)


# ---------------------------------------------------------------- packs and index

def pack(db):
    """Joins new thumbnails into large files. A pack never changes once it is made."""
    folder = CACHE / "packs"
    folder.mkdir(exist_ok=True)
    rows = db.execute("select id, thumb from item where thumb is not null and pack is null order by taken, id").fetchall()
    while rows:
        body, places = bytearray(), []
        while rows and len(body) < PACK_BYTES:
            item, thumb = rows.pop(0)
            places.append((len(body), item))
            body += thumb
        name = hashlib.sha1(body).hexdigest()[:16] + ".bin"
        (folder / name).write_bytes(body)
        db.executemany("update item set pack=?, start=? where id=?", [(name, start, item) for start, item in places])
        db.commit()


def build_index(db, files):
    items = {r[0]: r[1:] for r in db.execute("select id, taken, w, h, seconds, color, length(thumb), error, pack, start from item")}
    lines, sources = [], collections.Counter()
    for f in sorted(files):
        if content_id(f) not in items:
            continue
        taken, w, h, seconds, color, length, error, name, start = items[content_id(f)]
        source = "file"
        if not taken:
            named = date_from_name(f.path)
            taken, source = (named.isoformat(timespec="seconds"), "name") if named else (f.modified, "upload")
        sources[source] += 1
        entry = dict(path=f.path, size=f.size, modified=f.modified, md5=f.md5, video=is_video(f.path), taken=taken, source=source,
                     w=w, h=h, seconds=seconds, color=color, pack=name, start=start, length=length, error=error)
        lines.append(json.dumps({k: v for k, v in entry.items() if v not in (None, "")}, ensure_ascii=False, separators=(",", ":")))
    head = json.dumps(dict(version=1, files=len(lines)))
    (CACHE / "index.json.gz").write_bytes(gzip.compress("\n".join([head, *lines]).encode("utf-8"), mtime=0))
    return sources


def upload():
    """Packs first, the index last: an index never points to a pack that is not there yet."""
    rclone("copy", str(CACHE / "packs"), f"{REMOTE}/{HOME}/packs", "--size-only", "--immutable", "--transfers", "4")
    rclone("check", str(CACHE / "packs"), f"{REMOTE}/{HOME}/packs", "--one-way")
    rclone("copyto", str(CACHE / "index.json.gz"), f"{REMOTE}/{HOME}/index.json.gz")


def main():
    options = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    options.add_argument("--no-upload", action="store_true")
    options.add_argument("--sample", type=int, default=0)
    options = options.parse_args()
    sys.stdout.reconfigure(encoding="utf-8")
    # A terminal opened before ffmpeg was installed does not know where it is.
    os.environ["PATH"] += os.pathsep + os.path.expandvars(r"%LOCALAPPDATA%\Microsoft\WinGet\Links")
    for tool in ("rclone", "ffmpeg", "ffprobe"):
        if not shutil.which(tool):
            sys.exit(f"{tool} is not installed")
    db = open_cache()
    files = list_bucket()
    if options.sample:
        files = sorted(files)[::max(1, len(files) // options.sample)][:options.sample]
    missed = fill(db, files)
    pack(db) if not options.sample else None
    sources = build_index(db, files)
    bad = [(f.path, e) for f in files for e in db.execute("select error from item where id=? and error is not null", (content_id(f),))]
    print(f"dates: {sources['file']} from the file, {sources['name']} from the name, {sources['upload']} guessed from the upload time")
    print(f"thumbnails: {db.execute('select count(thumb), coalesce(sum(length(thumb)),0) from item').fetchone()} (count, bytes)")
    for path, (why,) in bad:
        print(f"!! unreadable: {path}: {why}")
    if missed:
        print(f"!! {missed} files could not be fetched. Run this again to retry them.")
    if options.sample or options.no_upload:
        print("Nothing was uploaded.")
    else:
        upload()
        print(f"Uploaded to {HOME}/")


if __name__ == "__main__":
    main()

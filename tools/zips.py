"""Finds photos and videos inside zips that are not in the bucket yet.

    tools/.venv/Scripts/python tools/zips.py                    report only, nothing is written to the bucket
    tools/.venv/Scripts/python tools/zips.py --upload FOLDER    upload the missing ones into that folder

The zips are expected in tools/cache/zips. Contents are compared by checksum, not by name. Existing files are never
overwritten, and the zips themselves are left alone.
"""
import argparse, collections, concurrent.futures as futures, hashlib, json, os, pathlib, re, shutil, sys, zipfile

import index

Entry = collections.namedtuple("Entry", "zip name size md5")


def digest(stream):
    md5 = hashlib.md5()
    while block := stream.read(1 << 20):
        md5.update(block)
    return md5.hexdigest()


def read_zip_entry(path, name):
    with zipfile.ZipFile(path) as z, z.open(name) as stream:    # zipfile also checks the CRC
        return Entry(path.name, name, z.getinfo(name).file_size, digest(stream))


def read_zips(folder):
    wanted = []
    for path in sorted(folder.glob("*.zip")):
        with zipfile.ZipFile(path) as z:
            wanted += [(path, i.filename) for i in z.infolist()
                       if not i.is_dir() and i.filename.rsplit(".", 1)[-1].lower() in index.PHOTOS + index.VIDEOS]
    with futures.ThreadPoolExecutor(8) as pool:
        return list(pool.map(lambda w: read_zip_entry(*w), wanted))


def base(path):
    return re.split(r"[/\\]", path)[-1]


def hash_unknown(entries, files):
    """Bucket files without a checksum that could be one of the entries are read in full, to be sure."""
    sizes = {e.size for e in entries}
    store = index.CACHE / "checksums.json"      # by path, size and time, so that they are read only once
    known = json.loads(store.read_text(encoding="utf-8")) if store.exists() else {}
    name = lambda f: f"{f.size}|{f.modified}|{f.path}"
    wanted = [f for f in files if not f.md5 and f.size in sizes]
    unsure = [f for f in wanted if name(f) not in known]
    print(f"reading {len(unsure)} bucket files without a checksum, {sum(f.size for f in unsure) / 1e9:.1f} GB", flush=True)
    with index.Reader() as reader, futures.ThreadPoolExecutor(8) as pool:
        def read(f):
            request = index.urllib.request.Request(reader.plain + index.urllib.parse.quote(f.path), headers=reader.auth)
            with index.urllib.request.urlopen(request, timeout=90) as answer:
                known[name(f)] = digest(answer)
        try:
            list(pool.map(read, unsure))
        finally:
            store.write_text(json.dumps(dict(known), ensure_ascii=False), encoding="utf-8")
    return {f.path: known[name(f)] for f in wanted}


def compare(entries, files, extra):
    """Splits the entries into those in the bucket, repeats inside the zips, and missing ones."""
    there = {(f.md5 or extra.get(f.path), f.size) for f in files}
    present, repeats, missing, seen = [], [], [], set()
    for e in entries:
        key = (e.md5, e.size)
        (present if key in there else repeats if key in seen else missing).append(e)
        seen.add(key)
    return present, repeats, missing


def targets(missing, taken):
    """A free name for each file. Equal names with different contents get a number."""
    used, out = {t.lower() for t in taken}, {}
    for e in missing:
        stem, dot, ending = base(e.name).rpartition(".")
        name, n = base(e.name), 1
        while name.lower() in used:
            n += 1
            name = f"{stem} ({n}){dot}{ending}"
        used.add(name.lower())
        out[e] = name
    return out


def upload(missing, files, folder):
    names = targets(missing, [f.path[len(folder) + 1:] for f in files if f.path.startswith(folder + "/")])
    out = index.CACHE / "unpacked"
    shutil.rmtree(out, ignore_errors=True)
    out.mkdir()
    for e, name in names.items():
        if re.search(r'[<>:"|?*]', name):
            sys.exit(f"this name cannot be unpacked on Windows: {name}")
        with zipfile.ZipFile(index.CACHE / "zips" / e.zip) as z, z.open(e.name) as source, open(out / name, "wb") as target:
            shutil.copyfileobj(source, target, 1 << 20)
    index.rclone("copy", str(out), f"{index.REMOTE}/{folder}", "--immutable", "--transfers", "6", "--s3-upload-cutoff", "4G")
    index.rclone("check", str(out), f"{index.REMOTE}/{folder}", "--one-way")
    shutil.rmtree(out)
    print(f"Uploaded {len(names)} files to {folder}/ and checked them by checksum")


def main():
    options = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    options.add_argument("--upload", metavar="FOLDER")
    options = options.parse_args()
    sys.stdout.reconfigure(encoding="utf-8")
    with futures.ThreadPoolExecutor(2) as pool:
        listing, entries = pool.submit(index.list_bucket), pool.submit(read_zips, index.CACHE / "zips")
    files, entries = listing.result(), entries.result()
    present, repeats, missing = compare(entries, files, hash_unknown(entries, files))

    named = collections.defaultdict(list)
    for f in files:
        named[base(f.path).lower()].append(f)
    gb = lambda some: f"{len(some)} files, {sum(e.size for e in some) / 1e9:.2f} GB"
    print(f"in the zips:       {gb(entries)}\nalready in bucket: {gb(present)}\nrepeated in zips:  {gb(repeats)}\nmissing:           {gb(missing)}")
    for e in missing:
        other = [f.size for f in named[base(e.name).lower()]]
        note = f"bucket has this name with {max(other) / 1e6:.1f} MB" if other else ""
        print(f"  {e.size / 1e6:8.1f} MB  {e.zip}  {base(e.name)}  {note}")
    (index.CACHE / "missing.json").write_text(json.dumps([e._asdict() for e in missing], ensure_ascii=False, indent=0), encoding="utf-8")
    if options.upload and missing:
        upload(missing, files, options.upload.strip("/"))


if __name__ == "__main__":
    main()

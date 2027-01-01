# f-gallery

## Idea

A personal Android gallery, born out of hate for the phone's own gallery app and the need to keep photos
and videos somewhere other than the phone. The files are already in a Hetzner S3 bucket. What is missing
is the app to look at them, and the part that brings them from the bucket to the phone quickly.

It must fix what is wrong with the current gallery: slow and stuttering, badly organised, hard to find
things in, too many buttons. It must be light, and as smooth and good-looking as f-maps.

## Who is the source of truth?

Neither side alone, and not a symmetric two-way sync either. In such a sync, a missing file can mean
"deleted here" or "not copied yet", and a wrong guess loses photos. Instead, each photo changes owner once:

| State | Truth | Shown as |
|---|---|---|
| Only on the phone | Phone | Small "not backed up" mark |
| On both, same path and size | Bucket | Normal |
| Only in the bucket | Bucket | Normal, opened over the network and then cached |

Rules:

1. The gallery shows both sides merged. The full path (`DCIM/Camera/IMG_1.jpg`) identifies a file on both.
2. **A missing file never causes a delete.** Deletes happen only when asked for in the app.
3. A file deleted from the phone by another app stays in the bucket. A file deleted from the bucket with
   rclone but still on the phone is uploaded again. To delete for good, delete in the app.
4. The app never removes phone copies to free space.
5. The app's database is disposable: it can be rebuilt from the phone and the bucket. Only favourites are
   original data, so they are saved in the bucket.

## Decisions

| Topic | Decision |
|---|---|
| Platform | Samsung phone, Android 12 or newer (min SDK 31), installed by hand |
| Stack | Native Kotlin with Android's own views, like f-maps. No UI framework, no AWS SDK, as few libraries as possible |
| Server | None. The phone talks to the bucket directly; a script on the PC prepares thumbnails |
| Main screen | Three tabs: Photos, Albums, Favourites. Actions appear only after a long press |
| Trash | An icon in the top corner of the Albums tab. Not an album |
| Albums | The folders themselves. Each has a switch for "show in Photos" |
| Deleting | Removes from phone and bucket, through a trash that is emptied after 30 days |
| Uploading | Zimly keeps uploading at first. The app takes over in the last phase. rclone may always be used |
| Mobile data | Photos open normally. Videos show their size and wait for a tap. Sync and uploads wait for Wi-Fi, which counts even when Android calls it metered (a VPN does that) |
| Version 1 | Timeline, full screen with zoom, video, share, albums, favourites, move and copy, trash, crop and rotate |

## What is in the bucket (listed 1 January 2027)

| Finding | Consequence |
|---|---|
| 16,790 files, 71 GB. 8,521 are real photos and videos (44 GB) | Small enough to keep the whole index in memory |
| 7,883 files in `Pictures/.thumbnails`, left by another app | Hidden, like every folder starting with a dot |
| Photos average about 1.3 MB | No medium-size previews, the original is opened directly |
| About 1,760 videos, 35 GB, largest 2.2 GB | Videos are streamed, not downloaded first |
| Dates: 3,144 come from inside the file, 4,741 from the name, 636 are guessed from the upload time | Guessed ones are marked, and may sit in the wrong month |
| 28 `.mp4` files have no picture, mostly guitar recordings | Listed in the index with an error, not shown in the gallery |
| About 1,160 files have no plain checksum | Recognised by path and size instead |
| 461 groups of files with equal name and size in different folders | Shown once in Photos, and in each of their albums |
| Three photo zips at the top level, 17 GB | Unpacked by the PC script, see phase 2 |
| Documents, music and other files | Ignored by the app, never touched |

Facts about Hetzner that shape the design:

- Every object is billed as at least 64 KB, and the service is meant for files of about 1 MB and up.
  So thumbnails are packed together instead of stored one by one.
- Limits of 750 requests per second and 256 connections per address are far above what one phone needs.
- Requests are free. 1 TB of storage and about 1 TB of download per month are in the base price.
- An access key is valid for every bucket in its project, unless a bucket policy restricts it.

## Design

### Thumbnails and index

- Thumbnails are WebP, 360 pixels on the short side, 19 KB on average. All of them together are 151 MB, so they
  **stay on the phone permanently**. Scrolling never waits for the network.
- The PC script writes them in packs of about 8 MB (19 now) under `.fgallery/packs/` in the bucket, with an index
  (`.fgallery/index.json.gz`, 0.5 MB): path, size, MD5, date and where it came from, dimensions, video length, average colour, position in the pack.
- Thumbnails belong to the content (MD5, which is the ETag, and size), not the path, so moving a file does not
  invalidate them. Files without a plain checksum are the exception.
- Dates in the index are wall clock time without a time zone. Videos store UTC, which the script converts with
  the time zone of the PC.
- Only the PC script writes the index and packs; only the phone writes favourites. No file has two writers.
- The phone makes its own thumbnails for files it has. For files added with rclone it downloads the
  original once over Wi-Fi, or the script is run again.
- Date order of trust: inside the file, then the name, then upload time. The last is marked as a guess.

### Cache

| Level | Holds | Size |
|---|---|---|
| Memory | Decoded thumbnails around the visible part | About 1/8 of the app's memory |
| Permanent | All thumbnails and the index | About 150 MB |
| Temporary | Originals opened from the bucket, oldest removed first | 2 GB, adjustable |

In full screen, the next and previous photos are loaded ahead. The bucket is listed again when the app
opens (about 17 requests), in the background, while the last known state is already on screen.

### Smoothness

- The grid is one custom view that draws tiles itself, the way f-maps draws its map (`MapView.kt`:
  `OverScroller`, `LruCache`, small worker pool). No view per photo.
- No decoding or disk access on the drawing thread. Tiles waiting for a picture show its average colour, never grey.
- Pinch changes the number of columns. Dragging the right edge jumps to any month.
- A photo grows out of its tile when opened, and shrinks back when swiped down.
- Light and dark theme, following the phone. Dark is a neutral near-black that does not tint the photos, with violet as
  the only accent. Red is for deleting. `Ui.kt` came from f-maps, the colours are its own.

### Changing files safely

- Every delete, move and copy is first written to a journal on the phone, then carried out in steps that can
  be repeated. Losing the connection or the app half way loses nothing. Offline changes wait in the journal.
- A move in the bucket is: copy, check that the size matches, and only then delete the old one.
- Deleting moves the file to `.fgallery/trash/<time>/<old path>`, on the phone and in the bucket alike. This is not
  Android's own trash, because Zimly could upload from there. The app empties its trash itself after 30 days,
  because Hetzner does not document expiry for a single folder. Nothing outside that folder can be erased.
- The phone goes first, then the bucket. A file that is not as it was when the change was asked for is left alone.
- If a photo is in several albums: deleting inside an album removes that copy only. Deleting in Photos removes
  all copies, and says so first.
- An existing file is never overwritten. A name that is taken gets a number. A file changed on the phone sends
  the old bucket version to the trash before the new one is uploaded.

### Permissions and keys

- "All files access" is needed: Android's normal photo permission cannot move photos into folders outside
  `DCIM` and `Pictures`, such as the existing `MyAlbums`, and asks for confirmation on each change.
- The app gets its own Hetzner access key, so it can be revoked alone if the phone is lost. It is stored
  encrypted with the Android Keystore, entered once, and never put in the source code.

## Phases

### 1. Index and thumbnails (PC)

Status on 1 January 2027: done. The first full run took 19 minutes.

- `tools/index.py`, tests in `tools/test_index.py`. Needs rclone, ffmpeg and the packages in `tools/requirements.txt`,
  installed in `tools/.venv`.
- rclone does all the bucket access, so the script never sees the keys.
- To pick up new files: `tools\.venv\Scripts\python tools\index.py`
- Writes only under `.fgallery/`. Can be stopped and resumed, and later runs handle only new files. This relies on
  `tools/cache`; without that folder it starts over.
- **Done when:** every photo and video has a thumbnail or is listed as unreadable, and the number of guessed dates is known.

### 2. Photo zips (PC)

Status on 1 January 2027: done. Of 586 files in the zips, 290 were in the bucket already. The other 296 (9.1 GB) were
uploaded, checked by checksum, and all have a thumbnail. The dates of 14 of them are guessed.

- Compare the contents of the three zips with the bucket, first as a report only.
- After approval, upload the missing photos into `Pictures`. The zips are left alone.
- **Done when:** every photo in the zips is in the bucket, checked by checksum.

### 3. Viewer

Status on 1 January 2027: built and tested on an Android 16 emulator with a made-up library of 8,000 photos. The app
file is 0.2 MB and uses no libraries. On the real phone it read the real bucket: 7,937 different photos and videos there,
the same number that a count on the PC gives. Still open: smoothness and video on the real phone.

- Build with `.\build-apk.cmd`, install with `adb install -r f-gallery.apk` or by opening the file on the phone.
- Settings are a gear on the Photos tab and beside the album search, next to the trash icon.
- The month stays at the top while its photos scroll below it. A tap on it while selecting takes the whole month.
- `tools/testserver.py` runs the made-up library on a local S3 server, for the debug version of the app.
- Animated GIF and WebP files show their first frame only.

- S3 reader, merged index, the three tabs, grid, date jump, full screen with zoom, video, caches, sharing.
- Changes nothing on the phone or in the bucket, except the favourites file.
- Video uses Android's own player. If it handles the largest files badly, Media3 is the one library to add.
- **Done when:** the whole library scrolls in airplane mode without dropped frames on the real phone, a 2 GB video
  starts and seeks without a full download, and phone files match the copies Zimly uploaded.

### 4. Changing things

Status on 1 January 2027: built and tested on the emulator with the made-up library. Not yet used on real photos.
The engine is interrupted before and after every single step in the tests, 176 times in all, without losing a file.

- Journal, trash with restore, move and copy between albums, new albums, selecting many.
- Tried on a test album first, before it may touch real photos.
- New albums are made in `Pictures`. A tap on a month while selecting takes the whole month.
- "All files access" is asked for at the first change to a file on the phone. Files only in the bucket need none.
- Files on an SD card cannot be changed. They are left alone, with a message.
- **Done when:** tests that interrupt each step at every point never lose a file, and a restore brings back both copies.

### 5. Editing

Status on 1 January 2027: built and tested on the emulator with JPEG, sideways JPEG, PNG, HEIC and a 200 megapixel photo.

- Crop and rotate. The result is a new file next to the original, with the same date and location, named `..._edited`.
- A JPEG that is only rotated keeps its full quality, because just its orientation is changed. Cropped ones are saved
  again at quality 95. PNG stays PNG, everything else becomes JPEG.
- Photos above 100 megapixels come out a little smaller when cropped, and the app says so.
- Videos and GIFs cannot be edited. The new file is only on the phone until Zimly, later phase 6, uploads it.
- **Done when:** an edited photo appears beside its original, which is unchanged.

### 6. Uploading, replacing Zimly

Status on 1 January 2027: built and tested on the emulator with the local test server. The two weeks beside Zimly have
not begun.

- Background uploads on Wi-Fi with Android's `JobScheduler`, in parts of 16 MB for large videos, same paths as now.
- Off until it is switched on in the settings, which first show how much is only on the phone.
- A photo counts as backed up only after its size and checksum are confirmed.
- A photo whose exact content is in the bucket already, under any name or folder, is not uploaded again.
- If the phone has a newer version of a file, the old one in the bucket goes to the trash first.
- Moving or deleting a file waits while it is being uploaded.
- Samsung may stop background work, so the app asks to be left out of battery saving.
- Only photos and videos, as far as the gallery shows them. Zimly sent hardly anything else, but it did send
  `Pictures/.thumbnails`, which this app leaves out.
- `FGALLERY_TEST_DELAY=0.7` slows uploads to the test server down, to have time to interrupt them.
- **Done when:** it runs beside Zimly for two weeks and misses nothing. Then Zimly is switched off.

## Checking

- Plain Kotlin without Android code for the S3 signing, merging, dates and journal, so these are tested on the PC.
- S3 tests run against a local test server (rclone), never against the real bucket. Set
  `FGALLERY_TEST_S3=http://127.0.0.1:9321`, otherwise that test is skipped.
- Smoothness is measured on the phone with `adb shell dumpsys gfxinfo`, not judged by eye alone.

## Risks

- **The bucket holds the only copy of everything no longer on the phone.** Versioning is on since 1 January 2027, so a
  file that is erased by mistake can still be brought back in the bucket. Old versions take up space, also after
  a move or an emptied trash. A bucket rule that erases them after 14 days is set once from the app's settings,
  because rclone cannot set such rules. The app never replaces rules that are already there.
- ETags of large files change when they are copied, so a moved video may need its thumbnail made again.
- Some dates will be wrong, mostly for files received through other apps.
- The smoothness goals are untested until phase 3 measures them.

## Not included

iOS, Play Store, accounts, sharing links, face or object recognition, map of places, filters and drawing,
encryption of files in the bucket.

package app.fgallery.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.net.URL
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset

class CoreTest {
    private fun at(text: String) = LocalDateTime.parse(text).toEpochSecond(ZoneOffset.UTC)
    private val later = at("2026-06-01T00:00:00")
    private fun about(taken: String, guessed: Boolean = false, broken: Boolean = false) =
        About(at(taken), guessed, 400, 300, 0f, 0x112233, Thumb("packs/a.bin", 5, 9), broken)
    private fun remote(path: String, size: Long = 10, etag: String = path, about: About? = null) = Remote(path, size, etag, later, about)
    private fun local(path: String, size: Long = 10, taken: Long = 0, modified: Long = later) = Local(1, path, size, taken, modified, 1, 1, 0f)

    @Test fun samePathAndSizeIsOnePhoto() {
        val p = Library.merge(listOf(local("DCIM/a.jpg")), listOf(remote("DCIM/a.jpg"))).single()
        assertTrue(p.local != null && p.remote != null)
    }

    @Test fun oneSideOnlyIsKept() {
        val all = Library.merge(listOf(local("DCIM/a.jpg")), listOf(remote("DCIM/b.jpg")))
        assertEquals(setOf("DCIM/a.jpg", "DCIM/b.jpg"), all.map { it.first.path }.toSet())
        assertNull(all.single { it.first.path == "DCIM/a.jpg" }.remote)
    }

    @Test fun changedOnThePhoneCountsAsNotBackedUp() {
        val p = Library.merge(listOf(local("DCIM/a.jpg", size = 11)), listOf(remote("DCIM/a.jpg", size = 10))).single()
        assertEquals(11L, p.first.size)
        assertNull(p.remote)
    }

    @Test fun explainsWhatIsNotBackedUp() {
        val remotes = listOf(remote("DCIM/a.jpg"), remote("DCIM/b.jpg"), remote("Old/c.jpg"))
        val m = Library.missing(Library.merge(listOf(local("DCIM/a.jpg"), local("DCIM/b.jpg", size = 11), local("New/c.jpg"), local("DCIM/d.jpg")), remotes), remotes)
        fun names(some: List<Photo>) = some.map { it.first.path }
        assertEquals(listOf("DCIM/d.jpg"), names(m.fresh))
        assertEquals(listOf("DCIM/b.jpg"), names(m.changed))
        assertEquals(listOf("New/c.jpg"), names(m.moved))
    }

    @Test fun equalContentIsShownOnceWithAllAlbums() {
        val p = Library.merge(emptyList(), listOf(remote("A/1.jpg", etag = "x"), remote("B/2.jpg", etag = "x"), remote("B/3.jpg", size = 9, etag = "x")))
        assertEquals(2, p.size)
        assertEquals(listOf("A", "B"), p.first { it.copies.size == 2 }.copies.map { it.album })
    }

    @Test fun datesInOrderOfTrust() {
        fun taken(l: Local?, r: Remote?) = Library.merge(listOfNotNull(l), listOfNotNull(r)).single().taken
        val path = "a/IMG-20240131-WA0012.jpg"
        assertEquals(at("2020-01-01T00:00:00"), taken(local(path), remote(path, about = about("2020-01-01T00:00:00"))))
        assertEquals(at("2024-01-31T12:00:12"), taken(local(path), null))
        assertEquals(at("2024-01-31T18:30:00"), taken(local(path, taken = at("2024-01-31T18:30:00")), null))
        // A guess from the upload gives way to an older time on the phone.
        assertEquals(at("2023-05-05T00:00:00"), taken(local("a/x.jpg", modified = at("2023-05-05T00:00:00")), remote("a/x.jpg", about = about("2026-01-01T00:00:00", guessed = true))))
        assertEquals(later, taken(null, remote("a/x.jpg")))
    }

    @Test fun filesWithoutAPictureAreLeftOut() {
        assertEquals(0, Library.merge(emptyList(), listOf(remote("a/sound.mp4", about = about("2024-01-01T00:00:00", broken = true)))).size)
        assertTrue(isShown("DCIM/Camera/a.JPG"))
        listOf("Pictures/.thumbnails/1.jpg", ".fgallery/x.jpg", "a/.trashed-1-x.jpg", "a/b.zip", "noending").forEach { assertFalse(it, isShown(it)) }
    }

    @Test fun namesGiveTheSameDatesAsThePcScript() {
        mapOf(
            "IMG_20240131_142233_123.jpg" to "2024-01-31T14:22:33", "PXL_20240131_142233123.jpg" to "2024-01-31T14:22:33",
            "Screenshot_2024-01-31-14-22-33-50_ab.jpg" to "2024-01-31T14:22:33", "WhatsApp Image 2024-01-31 at 14.22.33.jpeg" to "2024-01-31T14:22:33",
            "IMG-20240131-WA0012.jpg" to "2024-01-31T12:00:12",
        ).forEach { (name, want) -> assertEquals(name, at(want), Dates.fromName(name)) }
        assertEquals(wall(Instant.ofEpochSecond(1_700_000_000)), Dates.fromName("FB_IMG_1700000000000.jpg"))
        listOf("BILD0001.JPG", "20241399_000000.jpg", "99999999999999999.jpg", "20990101_000000.jpg").forEach { assertNull(it, Dates.fromName(it)) }
    }

    @Test fun bucketFileSurvivesSaving() {
        val out = ByteArrayOutputStream()
        Library.save(listOf(remote("ş/a.jpg", about = about("2024-01-01T00:00:00")), remote("b.jpg")), DataOutputStream(out))
        val (a, b) = Library.load(DataInputStream(ByteArrayInputStream(out.toByteArray())))
        assertEquals("ş/a.jpg", a.path)
        assertEquals(9, a.about!!.thumb!!.length)
        assertNull(b.about)
    }

    @Test fun indexFindsMovedFilesByContent() {
        val md5 = "0".repeat(32)
        val index = Library.Index.read(sequenceOf("""{"version":1,"files":2}""",
            """{"path":"a/1.jpg","size":10,"md5":"$md5","video":false,"taken":"2024-01-01T00:00:00","source":"file","w":4,"h":3,"color":"0a0b0c","pack":"p.bin","start":1,"length":2}""",
            """{"path":"a/2.mp4","size":11,"video":true,"taken":"2024-01-01T00:00:00","source":"upload","error":"no picture"}"""))
        assertEquals(0x0a0b0c, index.find("moved/1.jpg", 10, md5)!!.color)
        assertNull(index.find("moved/1.jpg", 12, md5))
        assertTrue(index.find("a/2.mp4", 11, "multi-3")!!.broken)
    }

    @Test fun favouritesSurviveUploadAndMove() {
        val before = Library.merge(listOf(local("a/1.jpg")), emptyList()).single()
        val marks = Favourites().apply { set(before, true) }
        val uploaded = Library.merge(listOf(local("a/1.jpg")), listOf(remote("a/1.jpg", etag = "x"))).single()
        assertTrue(uploaded in marks)
        marks.set(uploaded, true)
        val again = Favourites.fromJson(marks.toJson())
        val moved = Library.merge(emptyList(), listOf(remote("b/1.jpg", etag = "x"))).single()
        assertTrue(moved in again)
        again.set(moved, false)
        assertFalse(uploaded in again)
        assertEquals(0, again.size)
    }

    @Test fun planPlacesAndFindsEveryTile() {
        for (columns in listOf(2, 3, 4, 6, 9)) {
            val plan = Plan(intArrayOf(1, 7, 3, 250), columns, 1080, 4, 100, 50)
            for (i in 0 until plan.count) {
                val x = plan.left(i) + plan.tile / 2
                val y = plan.top(i) + plan.tile / 2
                assertEquals(i, plan.indexAt(x, y))
                assertEquals(i, plan.nearest(x, y))
                assertTrue(plan.firstFrom(y) <= i && i < plan.firstFrom(y) + columns)
            }
            assertEquals(-1, plan.indexAt(10f, 60f))
        }
        assertEquals(-1, Plan(intArrayOf(), 3, 1080, 4, 100, 50).indexAt(5f, 5f))
    }

    @Test fun encodesNames() {
        assertEquals("a%20b%2B%C5%9F%281%29.jpg", S3.encode("a b+ş(1).jpg"))
    }

    /** Needs a test server: see tools/testserver.py. Never point this at the real bucket. */
    @Test fun talksToAServer() {
        val url = System.getenv("FGALLERY_TEST_S3")
        assumeTrue("no test server", url != null && "127.0.0.1" in url)
        val s3 = S3(url!!, "test", "key", "secret")
        val data = ByteArray(300_000) { (it * 7).toByte() }
        val names = listOf("x/a b+ş(1).jpg", "x/y/#1 & 100%.jpg", "x/.hidden/c.jpg", "top.jpg")
        names.forEach { s3.write(it, data, "image/jpeg") }
        val listed = s3.listAll()
        assertEquals(names.toSet() - "x/.hidden/c.jpg", listed.map { it.key }.filter { it.startsWith("x/") || it == "top.jpg" }.toSet())
        for (name in names) {
            assertArrayEquals(data, s3.read(name))
            assertArrayEquals(data, URL(s3.link(name)).readBytes())
        }
        assertNull(s3.read("x/none.jpg"))
        val file = File.createTempFile("fgallery", null)
        s3.download(names[0], data.size.toLong(), file)
        assertArrayEquals(data, file.readBytes())
        val failure = runCatching { s3.download(names[0], 5, file) }.exceptionOrNull()
        assertTrue("$failure", failure is java.io.IOException)
        assertArrayEquals("a failed download must not replace the file", data, file.readBytes())
        file.delete()
        assertEquals(403, (runCatching { S3(url, "test", "key", "wrong").listAll() }.exceptionOrNull() as S3.Failed).status)
        if (s3.rules() == null) s3.eraseOldVersions(14)     // the server keeps it until it stops
        assertEquals(14, S3.oldVersionDays(s3.rules()))
        assertTrue("rules must not be replaced", runCatching { s3.eraseOldVersions(3) }.exceptionOrNull() is java.io.IOException)
        assertEquals(14, S3.oldVersionDays(s3.rules()))
        println("S3 round trip passed")
    }

    @Test fun readsCleanupRules() {
        fun rule(status: String, prefix: String) = "<LifecycleConfiguration><Rule><Status>$status</Status>$prefix<NoncurrentVersionExpiration><NoncurrentDays>14</NoncurrentDays></NoncurrentVersionExpiration></Rule></LifecycleConfiguration>"
        assertEquals(14, S3.oldVersionDays(rule("Enabled", "<Filter><Prefix/></Filter>")))
        assertEquals(14, S3.oldVersionDays(rule("Enabled", "<Prefix></Prefix>")))
        assertNull(S3.oldVersionDays(rule("Disabled", "")))
        assertNull(S3.oldVersionDays(rule("Enabled", "<Filter><Prefix>logs/</Prefix></Filter>")))
        assertNull(S3.oldVersionDays("<Rule><Status>Enabled</Status><Expiration><Days>3</Days></Expiration></Rule>"))
        assertNull(S3.oldVersionDays(null))
    }
}

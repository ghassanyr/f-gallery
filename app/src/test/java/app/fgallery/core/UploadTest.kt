package app.fgallery.core

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.io.IOException

class UploadTest {
    private val folder = java.nio.file.Files.createTempDirectory("upload").toFile()
    private val state = File(folder, "state")
    private val path = "DCIM/Camera/v.mp4"
    @After fun clean() { folder.deleteRecursively() }

    private fun file(size: Int, name: String = "v.mp4") = File(folder, name).apply { writeBytes(ByteArray(size) { (it * 31 + it / 251).toByte() }) }

    /** A bucket in memory that checks checksums as the real one does. Stops at action [stopAt], before or after it happened. */
    private class Fake(var stopAt: Int = -1, var after: Boolean = false) : Target {
        val files = HashMap<String, Pair<ByteArray, String>>()
        val open = HashMap<String, java.util.TreeMap<Int, ByteArray>>()
        var actions = 0
        var partsSent = 0
        var spoil = false
        private var ids = 0
        private fun <T> act(block: () -> T): T {
            val n = actions++
            if (n == stopAt && !after) throw IOException("interrupted")
            return block().also { if (n == stopAt) throw IOException("interrupted") }
        }
        private fun md5(d: ByteArray) = java.security.MessageDigest.getInstance("MD5").digest(d)
        private fun cut(f: File, start: Long, length: Long, md5: ByteArray) = f.readBytes().copyOfRange(start.toInt(), (start + length).toInt())
            .also { if (!md5(it).contentEquals(md5)) throw S3.Failed(400, "BadDigest"); if (spoil) it[0]++ }
        override fun head(key: String) = act { files[key]?.let { Bucket.Head(it.first.size.toLong(), it.second) } }
        override fun copy(from: String, to: String) = act { files[to] = files[from]!! }
        override fun delete(key: String) = act { files.remove(key); Unit }
        override fun put(key: String, file: File, md5: ByteArray, type: String, modified: Long) = act {
            val d = cut(file, 0, file.length(), md5); files[key] = d to S3.hex(md5(d)); S3.hex(md5(d))
        }
        override fun begin(key: String, type: String, modified: Long) = act { "u${++ids}".also { open[it] = java.util.TreeMap() } }
        override fun part(key: String, upload: String, number: Int, file: File, start: Long, length: Long, md5: ByteArray) = act {
            partsSent++
            val d = cut(file, start, length, md5); (open[upload] ?: throw S3.Failed(404, "NoSuchUpload"))[number] = d; S3.hex(md5(d))
        }
        override fun finish(key: String, upload: String, etags: List<String>) = act {
            val p = open.remove(upload) ?: throw S3.Failed(404, "NoSuchUpload")
            check(p.keys.toList() == (1..etags.size).toList())
            val e = Sums.joined(p.values.map(::md5))
            files[key] = p.values.reduce { a, b -> a + b } to e
            e
        }
        override fun abort(key: String, upload: String) = act { open.remove(upload) ?: throw S3.Failed(404, "NoSuchUpload"); Unit }
    }

    private fun everyStop(size: Int) {
        val f = file(size)
        val calm = Fake().also { Uploader(it, state, 100).send(path, f, "video/mp4") }
        for (stop in 0 until calm.actions) for (after in listOf(false, true)) {
            val fake = Fake(stop, after)
            state.delete()
            assertTrue(runCatching { Uploader(fake, state, 100).send(path, f, "video/mp4") }.exceptionOrNull() is IOException)
            fake.files[path]?.let { assertArrayEquals("never half a file", f.readBytes(), it.first) }
            fake.stopAt = -1
            // Like the app: a failed file is tried again in the next run.
            val etag = runCatching { Uploader(fake, state, 100).send(path, f, "video/mp4") }.getOrElse { Uploader(fake, state, 100).send(path, f, "video/mp4") }
            assertEquals("stop $stop $after", fake.files[path]!!.second, etag)
            assertArrayEquals(f.readBytes(), fake.files[path]!!.first)
            assertTrue("parts are sent again at most once", fake.partsSent <= calm.partsSent + 1)
            assertTrue("state left behind", !state.exists())
            assertTrue("parts left behind", fake.open.size <= if (after && stop == 0 && size > 100) 1 else 0)    // the answer with its number was lost
        }
        println("${calm.actions * 2} upload interruptions passed")
    }

    @Test fun smallFilesSurviveEveryStop() = everyStop(100)
    @Test fun largeFilesSurviveEveryStop() = everyStop(730)

    @Test fun damageOnTheWayIsNoticed() {
        for (size in listOf(50, 350)) {
            val fake = Fake().apply { spoil = true }
            assertTrue(runCatching { Uploader(fake, state, 100).send(path, file(size), "") }.exceptionOrNull() is IOException)
        }
    }

    @Test fun aFileThatChangesIsGivenUp() {
        val fake = Fake()
        val f = file(350)
        var n = 0
        assertNull(Uploader(fake, state, 100).send(path, f, "", stop = { if (++n == 3) f.appendText("more"); false }))
        assertEquals(0, fake.files.size + fake.open.size)
        assertTrue(!state.exists())
        // Stopped in the middle and then deleted on the phone.
        n = 0
        val g = file(350)
        assertTrue(runCatching { Uploader(fake, state, 100).send(path, g, "", stop = { ++n == 3 }) }.exceptionOrNull() is Uploader.Stopped)
        assertEquals(path, Uploader(fake, state, 100).begun())
        Uploader(fake, state, 100).abandon()
        assertEquals(0, fake.open.size)
        g.delete()
        assertNull(Uploader(fake, state, 100).send(path, g, ""))
    }

    @Test fun aNewLargeFileReplacesAnUnfinishedOne() {
        val fake = Fake()
        var n = 0
        runCatching { Uploader(fake, state, 100).send(path, file(350), "", stop = { ++n == 2 }) }
        val other = file(450, "w.mp4")
        Uploader(fake, state, 100).send("DCIM/w.mp4", other, "")
        assertEquals(setOf("DCIM/w.mp4"), fake.files.keys)
        assertEquals(0, fake.open.size)
    }

    @Test fun recognisesContent() {
        val f = file(12_000_000)
        assertEquals(true, Sums.matches(f, S3.hex(Sums.md5(f))))
        assertEquals(false, Sums.matches(f, "0".repeat(32)))
        val p = 5L shl 20
        assertEquals(true, Sums.matches(f, Sums.joined((0 until 3).map { Sums.md5(f, it * p, minOf(p, 12_000_000 - it * p)) })))
        assertNull(Sums.matches(f, "0".repeat(32) + "-3"))
        // The same content under two names is one photo, and counts as backed up.
        val there = Remote("Old/a.jpg", 10, "e".repeat(32), 0, null)
        val here = Local(1, "New/b.jpg", 10, 0, 0, 1, 1, 0f, "e".repeat(32))
        val one = Library.merge(listOf(here), listOf(there)).single()
        assertEquals(2, one.copies.size)
        assertEquals(0, Library.missing(listOf(one), listOf(there)).all.size)
        assertEquals(2, Library.merge(listOf(Local(1, "New/b.jpg", 10, 0, 0, 1, 1, 0f)), listOf(there)).size)
    }

    @Test fun changesWaitForAnUpload() {
        fun op(from: String, to: String?) = Op(0, from, to, false, null, 1, "")
        val ops = listOf(op("a", "b"), op("c", "d"), op("b", "e"), op("e", "f"), op("g", null))
        assertEquals(listOf("c", "g"), Engine.free(ops, setOf("a")).map { it.from })
        assertEquals(ops, Engine.free(ops, emptySet()))
        assertEquals(listOf("a", "b", "e", "g"), Engine.free(ops, setOf("d")).map { it.from })
    }

    @Test fun worksWithAServer() {
        val url = System.getenv("FGALLERY_TEST_S3")
        assumeTrue("no test server", url != null && "127.0.0.1" in url)
        val s3 = S3(url!!, "test", "key", "secret")
        val small = file(70_000, "s")
        val large = file(12_000_000, "l")
        val loader = Uploader(s3, state, 5L shl 20)
        for ((key, f) in listOf("zz/up ş & 1.jpg" to small, "zz/up (2)+.mp4" to large)) {
            loader.send(key, f, Uploader.type(key))
            assertArrayEquals(f.readBytes(), s3.read(key))
        }
        // Stopped, and continued by another instance.
        var n = 0
        assertTrue(runCatching { loader.send("zz/c.mp4", large, "video/mp4", stop = { ++n == 3 }) }.exceptionOrNull() is Uploader.Stopped)
        var again = 0L
        Uploader(s3, state, 5L shl 20).send("zz/c.mp4", large, "video/mp4", sent = { again += it })
        assertArrayEquals(large.readBytes(), s3.read("zz/c.mp4"))
        assertEquals("counts the parts that were there", 12_000_000L, again)
        assertEquals(400, (runCatching { s3.put("zz/bad.jpg", small, ByteArray(16), "image/jpeg", 0) }.exceptionOrNull() as S3.Failed).status)
        s3.listDeep("zz/").forEach { s3.delete(it.key) }
        println("server uploads passed")
    }
}

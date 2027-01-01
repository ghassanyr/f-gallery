package app.fgallery.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/** Changes are interrupted at every point, before and after each action, and must never lose a file. */
class ChangesTest {
    private class Stop : IOException("interrupted")

    /** Both sides in memory. Stops at action number [stopAt], before or after it has happened. */
    private class World(val phoneFiles: MutableMap<String, String>, val bucketFiles: MutableMap<String, String>, var stopAt: Int = -1, var after: Boolean = false, val parts: Boolean = false) {
        var actions = 0
        private fun <T> act(block: () -> T): T {
            val n = actions++
            if (n == stopAt && !after) throw Stop()
            val r = block()
            if (n == stopAt) throw Stop()
            return r
        }
        val phone = object : Phone {
            override fun size(path: String) = act { phoneFiles[path]?.length?.toLong() }
            override fun move(from: String, to: String) = act { check(to !in phoneFiles) { "overwritten $to" }; phoneFiles[to] = phoneFiles.remove(from)!! }
            override fun copy(from: String, to: String) = act { check(to !in phoneFiles) { "overwritten $to" }; phoneFiles[to] = phoneFiles[from]!! }
            override fun delete(path: String) = act { check(path.startsWith(TRASH)); phoneFiles.remove(path); Unit }
        }
        private var copies = 0
        fun etag(text: String) = S3.hex(MessageDigest.getInstance("MD5").digest(text.toByteArray())) + if (parts) "-${copies}" else ""
        val bucket = object : Bucket {
            override fun head(key: String) = act { bucketFiles[key]?.let { Bucket.Head(it.length.toLong(), etag(it)) } }
            override fun copy(from: String, to: String) = act { copies++; bucketFiles[to] = bucketFiles[from]!! }
            override fun delete(key: String) = act { bucketFiles.remove(key); Unit }
        }
        fun remotes() = bucketFiles.map { (p, t) -> Remote(p, t.length.toLong(), etag(t), 0, null) }
        fun planner(now: Long = NOW) = Planner(phoneFiles.mapValues { it.value.length.toLong() }, remotes(), now)
    }

    private fun run(journal: Journal, w: World): List<Engine.Problem> {
        val engine = Engine(journal)
        val problems = ArrayList<Engine.Problem>()
        for (op in journal.pending()) engine.local(op, w.phone)?.let { problems += it }
        for (batch in Engine.batches(journal.pending())) for (op in batch) engine.remote(op, w.bucket)?.let { problems += it }
        return problems
    }

    private val a = "DCIM/Camera/a.jpg"
    private val b = "DCIM/Camera/b.jpg"
    private val d = "phone/d.jpg"

    /** Runs the change without a stop, then once for every possible stop, and compares the results. */
    private fun everyStop(plan: (Planner) -> List<Op>, parts: Boolean = false) {
        fun world(stop: Int, after: Boolean) = World(mutableMapOf(a to "apple", b to "banana", d to "date", "Pictures/x/a.jpg" to "other"),
            mutableMapOf(a to "apple", b to "banana", "Pictures/x/b.jpg" to "another", "only/c.jpg" to "cherry"), stop, after, parts)
        val calm = world(-1, false)
        val file = File.createTempFile("journal", null)
        fun start(w: World): Journal { file.delete(); return Journal(file).also { it.add(plan(w.planner())) } }
        start(calm).use { assertEquals(emptyList<Any>(), run(it, calm)); assertEquals(0, it.pending().size) }
        assertTrue("nothing was tested", calm.actions > 3)
        val before = world(-1, false)
        for (stop in 0 until calm.actions) for (after in listOf(false, true)) {
            val w = world(stop, after)
            val journal = start(w)
            val name = "stop $stop ${if (after) "after" else "before"}"
            try { run(journal, w); throw AssertionError("$name did not stop") } catch (_: Stop) { }
            journal.close()
            // No content may be gone from a side that had it.
            assertTrue("$name lost a file on the phone", w.phoneFiles.values.containsAll(before.phoneFiles.values))
            assertTrue("$name lost a file in the bucket", w.bucketFiles.values.containsAll(before.bucketFiles.values))
            w.stopAt = -1
            Journal(file).use { assertEquals(name, emptyList<Any>(), run(it, w)); assertEquals(name, 0, it.pending().size) }
            assertEquals(name, calm.phoneFiles, w.phoneFiles)
            assertEquals(name, calm.bucketFiles, w.bucketFiles)
        }
        file.delete()
        println("${calm.actions * 2} interruptions passed")
    }

    @Test fun trashSurvivesEveryStop() = everyStop({ it.trash(listOf(a, b, "only/c.jpg", d)) })
    @Test fun moveSurvivesEveryStop() = everyStop({ it.put(listOf(a, b, "only/c.jpg", d), "Pictures/x", keep = false) })
    @Test fun copySurvivesEveryStop() = everyStop({ it.put(listOf(a, b, "only/c.jpg", d), "Pictures/x", keep = true) })
    @Test fun filesUploadedInPartsSurviveEveryStop() = everyStop({ it.put(listOf(a, b), "Pictures/x", keep = false) }, parts = true)

    private fun temp(block: (Journal) -> Unit) {
        val file = File.createTempFile("journal", null).also { it.delete() }
        Journal(file).use(block)
        file.delete()
    }

    @Test fun trashAndRestoreBringBothCopiesBack() = temp { j ->
        val w = World(mutableMapOf(a to "apple"), mutableMapOf(a to "apple", "only/c.jpg" to "cherry"))
        val phone = w.phoneFiles.toMap()
        val bucket = w.bucketFiles.toMap()
        j.add(w.planner().trash(listOf(a, "only/c.jpg"))); run(j, w)
        assertEquals(setOf("$TRASH$NOW/$a"), w.phoneFiles.keys)
        assertEquals(setOf("$TRASH$NOW/$a", "$TRASH$NOW/only/c.jpg"), w.bucketFiles.keys)
        j.add(w.planner().restore(w.bucketFiles.keys.toList())); run(j, w)
        assertEquals(phone, w.phoneFiles)
        assertEquals(bucket, w.bucketFiles)
    }

    @Test fun namesAreNeverOverwritten() {
        val w = World(mutableMapOf("A/v.jpg" to "1", "B/V.jpg" to "2"), mutableMapOf("C/v.jpg" to "3", "B/v (2).jpg" to "4"))
        assertEquals(listOf("B/v (3).jpg", "B/v (4).jpg"), w.planner().put(listOf("A/v.jpg", "C/v.jpg"), "B", false).map { it.to })
        assertEquals(listOf("v.jpg"), w.planner().put(listOf("A/v.jpg"), "", false).map { it.to })
        assertEquals(0, w.planner().put(listOf("A/v.jpg"), "A", false).size)
        assertEquals(listOf("A/v (2).jpg"), w.planner().put(listOf("A/v.jpg"), "A", true).map { it.to })
    }

    @Test fun editedCopiesGetTheirOwnName() {
        val w = World(mutableMapOf("A/v.heic" to "1", "A/v_edited.jpg" to "2"), mutableMapOf("A/20240102_030405.jpg" to "3"))
        assertEquals("A/v_edited (2).jpg", w.planner().edited("A/v.heic", "jpg"))
        assertEquals("A/20240102_030405_edited.jpg", w.planner().edited("A/20240102_030405.jpg", "jpg"))
        assertEquals("x.y/v_edited.png", w.planner().edited("x.y/v", "png"))
        assertEquals("A/v_edited (2).jpg", w.planner().edited("A/v_edited.jpg", "jpg"))
        assertEquals("A/w_edited.jpg", w.planner().edited("A/w_edited (3).jpg", "jpg"))
        // The date in the name still counts.
        assertEquals(Dates.fromName("20240102_030405.jpg"), Dates.fromName("20240102_030405_edited.jpg"))
        assertEquals(Dates.fromName("IMG-20240102-WA0007.jpg"), Dates.fromName("IMG-20240102-WA0007_edited (2).jpg"))
    }

    @Test fun aFileThatChangedMeanwhileIsLeftAlone() = temp { j ->
        val w = World(mutableMapOf(a to "apple"), mutableMapOf(a to "apple", b to "banana"))
        j.add(w.planner().trash(listOf(a, b)))
        w.phoneFiles[a] = "apple pie"
        w.bucketFiles[b] = "BANANA"     // the same size
        assertEquals(listOf(Engine.Problem.CHANGED, Engine.Problem.CHANGED), run(j, w))
        assertEquals(mapOf(a to "apple pie"), w.phoneFiles)
        assertEquals(mapOf(a to "apple", b to "BANANA"), w.bucketFiles)
        assertEquals(0, j.pending().size)
    }

    @Test fun aNameThatWasTakenMeanwhileIsLeftAlone() = temp { j ->
        val w = World(mutableMapOf(), mutableMapOf(a to "apple"))
        j.add(w.planner().put(listOf(a), "X", false))
        w.bucketFiles["X/a.jpg"] = "grape"
        assertEquals(listOf(Engine.Problem.TAKEN), run(j, w))
        assertEquals(mapOf(a to "apple", "X/a.jpg" to "grape"), w.bucketFiles)
    }

    @Test fun zimlyMayUploadTheNewPlaceFirst() = temp { j ->
        val w = World(mutableMapOf(a to "apple"), mutableMapOf(a to "apple"))
        j.add(w.planner().put(listOf(a), "X", false))
        w.bucketFiles["X/a.jpg"] = "apple"
        assertEquals(emptyList<Any>(), run(j, w))
        assertEquals(mapOf("X/a.jpg" to "apple"), w.bucketFiles)
    }

    @Test fun aPhotoThatZimlyUploadedJustBeforeIsDeletedToo() = temp { j ->
        val w = World(mutableMapOf(a to "apple", b to "banana"), mutableMapOf())
        j.add(w.planner().trash(listOf(a, b)))
        w.bucketFiles[a] = "apple"
        w.bucketFiles[b] = "something else"
        assertEquals(emptyList<Any>(), run(j, w))
        assertEquals(mapOf("$TRASH$NOW/$a" to "apple", b to "something else"), w.bucketFiles)
        assertEquals(mapOf("$TRASH$NOW/$a" to "apple", "$TRASH$NOW/$b" to "banana"), w.phoneFiles)
    }

    @Test fun onlyTheTrashCanBeErased() = temp { j ->
        val w = World(mutableMapOf(a to "apple"), mutableMapOf(a to "apple"))
        for (op in listOf(Op(0, a, null, false, 5, null, ""), Op(0, a, null, false, null, 5, ""))) {
            j.add(listOf(op))
            assertNotNull(runCatching { run(j, w) }.exceptionOrNull() as? IllegalStateException)
            j.pending().forEach { j.drop(it.id) }
        }
        assertEquals(1, w.phoneFiles.size + w.bucketFiles.size - 1)
        val old = NOW - 31 * 86_400_000L
        val trash = World(mutableMapOf("$TRASH$old/a.jpg" to "1", "$TRASH$NOW/b.jpg" to "2"), mutableMapOf("$TRASH$old/a.jpg" to "1", "${TRASH}12/c.jpg" to "3", a to "4"))
        assertEquals(listOf("$TRASH$old/a.jpg"), trash.planner().expired())
        j.add(trash.planner().run { erase(expired()) }); run(j, trash)
        assertEquals(setOf("$TRASH$NOW/b.jpg"), trash.phoneFiles.keys)
        assertEquals(setOf("${TRASH}12/c.jpg", a), trash.bucketFiles.keys)
    }

    @Test fun theListShowsPendingChangesOnceAndOnlyOnce() {
        val w = World(mutableMapOf(), mutableMapOf(a to "apple", b to "banana"))
        val ops = w.planner().trash(listOf(a))
        val once = Engine.after(w.remotes(), ops)
        assertEquals(setOf("$TRASH$NOW/$a", b), once.map { it.path }.toSet())
        assertEquals(once.map { it.path }, Engine.after(once, ops).map { it.path })
        assertEquals(listOf(b), Library.merge(emptyList(), once).map { it.first.path })
        assertEquals(1, Library.trash(emptyList(), once).size)
    }

    @Test fun aTornLastLineIsIgnored() {
        val file = File.createTempFile("journal", null).also { it.delete() }
        Journal(file).use { it.add(listOf(Op(0, a, "X/a.jpg", false, 5, 5, "e"), Op(0, b, "X/b.jpg", false, 5, 5, "e"))) }
        file.writeText(file.readText().dropLast(20))
        Journal(file).use { assertEquals(listOf(a), it.pending().map { op -> op.from }); assertTrue(it.add(listOf(Op(0, b, null, false, 1, 1, "")))[0].id > 1) }
        file.delete()
    }

    @Test fun dependentChangesWaitForEachOther() {
        fun op(from: String, to: String) = Op(0, from, to, false, null, 1, "")
        assertEquals(listOf(2, 1), Engine.batches(listOf(op("a", "b"), op("c", "d"), op("b", "e"))).map { it.size })
    }

    @Test fun favouritesFollowAMove() {
        val marks = Favourites(listOf(Favourites.Entry("a/1.jpg", 3, "")))
        marks.carry("a/1.jpg", "b/1.jpg")
        assertTrue(Library.merge(listOf(Local(1, "b/1.jpg", 3, 0, 0, 1, 1, 0f)), emptyList()).single() in marks)
    }

    /** The same against a server, see CoreTest.talksToAServer. */
    @Test fun worksWithAServer() {
        val url = System.getenv("FGALLERY_TEST_S3")
        assumeTrue("no test server", url != null && "127.0.0.1" in url)
        val s3 = S3(url!!, "test", "key", "secret")
        val from = "zz/a b+ş & #1.jpg"
        s3.write(from, ByteArray(70_000) { it.toByte() }, "image/jpeg")
        val h = s3.head(from)!!
        assertEquals(70_000L, h.size)
        temp { j ->
            val none = object : Phone {
                override fun size(path: String): Long? = null
                override fun move(from: String, to: String) = Unit
                override fun copy(from: String, to: String) = Unit
                override fun delete(path: String) = Unit
            }
            fun go(plan: Planner.() -> List<Op>) {
                val all = s3.listDeep("zz/") + s3.listDeep(TRASH)
                j.add(Planner(emptyMap(), all.map { Remote(it.key, it.size, it.etag, 0, null) }, NOW).plan())
                for (op in j.pending()) { assertNull(Engine(j).local(op, none)); assertNull(Engine(j).remote(op, s3)) }
            }
            go { trash(listOf(from)) }
            assertNull(s3.head(from))
            assertEquals(h.etag, s3.head("$TRASH$NOW/$from")!!.etag)
            go { restore(listOf("$TRASH$NOW/$from")) }
            assertEquals(70_000L, s3.head(from)!!.size)
            go { trash(listOf(from)) }
            go { erase(listOf("$TRASH$NOW/$from")) }
            assertEquals(0, s3.listDeep("zz/").size + s3.listDeep("$TRASH$NOW/").size)
        }
        println("server changes passed")
    }

    private companion object { const val NOW = 1_800_000_000_000L }
}

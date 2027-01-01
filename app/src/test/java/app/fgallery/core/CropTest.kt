package app.fgallery.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CropTest {
    /** A small picture of numbers is turned for real, and must show the same part. */
    @Test fun turningKeepsTheSamePart() {
        val w = 8
        val h = 4
        var seen = List(h) { y -> List(w) { x -> y * w + x } }
        var crop = Crop(.25f, 0f, .75f, .5f)
        val part = setOf(2, 3, 4, 5, 10, 11, 12, 13)
        repeat(5) {
            val l = (crop.left * seen[0].size).toInt(); val r = (crop.right * seen[0].size).toInt()
            val t = (crop.top * seen.size).toInt(); val b = (crop.bottom * seen.size).toInt()
            assertEquals(part, seen.subList(t, b).flatMap { it.subList(l, r) }.toSet())
            assertEquals(listOf(2, 0, 6, 2), crop.pixels(w, h).toList())
            crop = crop.turn()
            seen = List(seen[0].size) { y -> List(seen.size) { x -> seen[seen.size - 1 - x][y] } }
        }
        assertEquals(1, crop.turns)
    }

    @Test fun edgesStayInsideAndApart() {
        val all = Crop.LEFT or Crop.TOP
        assertEquals(Crop(.9f, .8f, 1f, 1f), Crop().drag(all, 5f, 5f, .1f, .2f))
        assertEquals(Crop(), Crop().drag(all, -5f, -5f, .1f, .1f))
        assertEquals(Crop(0f, .5f, .5f, 1f), Crop(.25f, .25f, .75f, .75f).drag(0, -9f, 9f, .1f, .1f))
        assertEquals(Crop(0f, 0f, .1f, 1f), Crop().drag(Crop.RIGHT, -9f, 3f, .1f, .1f))
        assertFalse(Crop().changed)
        assertTrue(Crop().turn().changed && Crop().turn().whole)
        assertEquals(1, Crop(.5f, .5f, .5001f, .5001f).pixels(10, 10).let { it[2] - it[0] })
    }

    /** Every orientation as the corner that is seen at the top left, and the one at the top right. */
    @Test fun orientationsAddUp() {
        val corners = mapOf(1 to "AB", 2 to "BA", 3 to "CD", 4 to "DC", 5 to "AD", 6 to "DA", 7 to "CB", 8 to "BC")   // A B / D C
        fun full(o: Int): String = corners[o]!!.let { s -> val ring = if ("ABCDA".contains(s)) "ABCD" else "DCBA"; val i = ring.indexOf(s[0]); ring.substring(i) + ring.substring(0, i) }
        for (o in 1..8) {
            val now = full(o)
            val turned = "${now[3]}${now[0]}"    // clockwise: what was at the bottom left is now at the top left
            assertEquals("$o", turned, corners[Crop.orientation(o, 1)])
            assertEquals(o, Crop.orientation(Crop.orientation(o, 1), 3))
        }
        assertEquals(6, Crop.orientation(0, 1))
    }
}

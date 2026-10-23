package dev.chuckest.internal.export

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Full API coverage for [MinimalJsonWriter] ( branch coverage): nesting,
 * comma placement in arrays/objects, nulls, escapes, empty containers and
 * misuse guards.
 */
class MinimalJsonWriterTest {

    @Test
    fun simpleObjectRoundTrips() {
        val w = MinimalJsonWriter()
        w.beginObject()
        w.name("a").value("1")
        w.name("b").value(2)
        w.name("c").value(true)
        w.name("d").value(null)
        w.name("e").nullValue()
        w.endObject()
        assertEquals("""{"a":"1","b":2,"c":true,"d":null,"e":null}""", w.toString())
    }

    @Test
    fun nestedArrayInsideObjectHandlesCommas() {
        val w = MinimalJsonWriter()
        w.beginObject()
        w.name("list")
        w.beginArray()
        w.value(1)
        w.value("two")
        w.value(null)
        w.endArray()
        w.name("after")
        w.value(3)
        w.endObject()
        assertEquals("""{"list":[1,"two",null],"after":3}""", w.toString())
    }

    @Test
    fun emptyContainersAreSerialized() {
        val w = MinimalJsonWriter()
        w.beginArray().endArray()
        assertEquals("[]", w.toString())

        val w2 = MinimalJsonWriter()
        w2.beginObject().endObject()
        assertEquals("{}", w2.toString())
    }

    @Test
    fun arrayOfObjectsHandlesCommas() {
        val w = MinimalJsonWriter()
        w.beginArray()
        w.beginObject().name("x").value(1).endObject()
        w.beginObject().name("y").value(2).endObject()
        w.endArray()
        assertEquals("""[{"x":1},{"y":2}]""", w.toString())
    }

    @Test
    fun stringsAreEscapedPerRfc8259() {
        val w = MinimalJsonWriter()
        w.beginObject()
        w.name("s").value("a\"b\\c\u000A\u000D\u0009\u0008\u000C\u0001")
        w.endObject()
        // Expected: the backslash escapes are literal characters in the JSON text.
        assertEquals(
            "{\"s\":\"a\\\"b\\\\c\\n\\r\\t\\b\\f\\u0001\"}",
            w.toString(),
        )
    }

    @Test
    fun numbersAndBooleansArePlain() {
        val w = MinimalJsonWriter()
        w.beginObject()
        w.name("i").value(42)
        w.name("l").value(9_223_372_036_854_775_807L)
        w.name("f").value(false)
        w.endObject()
        assertEquals("""{"i":42,"l":9223372036854775807,"f":false}""", w.toString())
    }

    @Test
    fun rootValueIsAllowed() {
        val w = MinimalJsonWriter()
        w.value("root")
        assertEquals("\"root\"", w.toString())
    }

    @Test(expected = IllegalStateException::class)
    fun nameOutsideObjectThrows() {
        val w = MinimalJsonWriter()
        w.beginArray()
        w.name("bad")
    }

    @Test(expected = IllegalStateException::class)
    fun endArrayWithoutBeginThrows() {
        MinimalJsonWriter().endArray()
    }

    @Test(expected = IllegalStateException::class)
    fun endObjectWithoutBeginThrows() {
        MinimalJsonWriter().endObject()
    }

    @Test(expected = IllegalStateException::class)
    fun valueWithoutNameThrows() {
        val w = MinimalJsonWriter()
        w.beginObject()
        w.value(1)
    }
}

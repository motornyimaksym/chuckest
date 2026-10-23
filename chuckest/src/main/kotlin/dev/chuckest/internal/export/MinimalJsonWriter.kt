package dev.chuckest.internal.export

/**
 * Minimal JSON writer for HAR export.
 *
 * Replaces the pinned upstream Gson serializer (`JsonConverter.nonNullSerializerInstance`)
 * with a dependency-free, JVM-testable writer that follows the same emitted
 * rules used by that serializer for this model:
 * - `null` values are omitted by the caller (NON_NULL semantics), except
 * where a field is always set;
 * - empty lists are still emitted as `[]`;
 * - strings are escaped per RFC 8259 (control chars, `"`, `\`).
 */
internal class MinimalJsonWriter {

    private val sb = StringBuilder()

    /** Container kinds: true = array, false = object. */
    private val kinds = ArrayList<Boolean>()

    /** For arrays: has at least one element been written? */
    private val arrayHasItem = ArrayList<Boolean>()

    /** For objects: has a name been written whose value is still pending? */
    private val objectPendingValue = ArrayList<Boolean>()

    /** For objects: has any completed name/value pair been written? */
    private val objectHasPair = ArrayList<Boolean>()

    fun beginArray(): MinimalJsonWriter {
        if (kinds.isNotEmpty()) {
            if (kinds.last()) {
                if (arrayHasItem.last()) sb.append(',')
                arrayHasItem[arrayHasItem.size - 1] = true
            } else {
                check(objectPendingValue.last()) { "expected a value after name" }
                objectPendingValue[objectPendingValue.size - 1] = false
                objectHasPair[objectHasPair.size - 1] = true
            }
        }
        sb.append('[')
        kinds.add(true)
        arrayHasItem.add(false)
        objectPendingValue.add(false)
        objectHasPair.add(false)
        return this
    }

    fun endArray(): MinimalJsonWriter {
        check(kinds.isNotEmpty() && kinds.last()) { "endArray without beginArray" }
        sb.append(']')
        popContainer()
        return this
    }

    fun beginObject(): MinimalJsonWriter {
        if (kinds.isNotEmpty()) {
            if (kinds.last()) {
                if (arrayHasItem.last()) sb.append(',')
                arrayHasItem[arrayHasItem.size - 1] = true
            } else {
                check(objectPendingValue.last()) { "expected a value after name" }
                objectPendingValue[objectPendingValue.size - 1] = false
                objectHasPair[objectHasPair.size - 1] = true
            }
        }
        sb.append('{')
        kinds.add(false)
        arrayHasItem.add(false)
        objectPendingValue.add(false)
        objectHasPair.add(false)
        return this
    }

    fun endObject(): MinimalJsonWriter {
        check(kinds.isNotEmpty() && !kinds.last()) { "endObject without beginObject" }
        sb.append('}')
        popContainer()
        return this
    }

    fun name(name: String): MinimalJsonWriter {
        check(kinds.isNotEmpty() && !kinds.last()) { "name() only valid inside an object" }
        check(!objectPendingValue.last()) { "previous name has no value yet" }
        if (objectHasPair.last()) sb.append(',')
        writeString(name)
        sb.append(':')
        objectPendingValue[objectPendingValue.size - 1] = true
        return this
    }

    fun value(value: String?): MinimalJsonWriter {
        if (value == null) return nullValue()
        beforeValue()
        writeString(value)
        return this
    }

    fun value(value: Long): MinimalJsonWriter {
        beforeValue()
        sb.append(value)
        return this
    }

    fun value(value: Int): MinimalJsonWriter {
        beforeValue()
        sb.append(value)
        return this
    }

    fun value(value: Boolean): MinimalJsonWriter {
        beforeValue()
        sb.append(if (value) "true" else "false")
        return this
    }

    fun nullValue(): MinimalJsonWriter {
        beforeValue()
        sb.append("null")
        return this
    }

    override fun toString(): String = sb.toString()

    private fun beforeValue() {
        if (kinds.isEmpty()) return
        if (kinds.last()) {
            if (arrayHasItem.last()) sb.append(',')
            arrayHasItem[arrayHasItem.size - 1] = true
        } else {
            check(objectPendingValue.last()) { "value without a preceding name()" }
            objectPendingValue[objectPendingValue.size - 1] = false
            objectHasPair[objectHasPair.size - 1] = true
        }
    }

    private fun popContainer() {
        kinds.removeAt(kinds.size - 1)
        arrayHasItem.removeAt(arrayHasItem.size - 1)
        objectPendingValue.removeAt(objectPendingValue.size - 1)
        objectHasPair.removeAt(objectHasPair.size - 1)
    }

    private fun writeString(value: String) {
        sb.append('"')
        for (c in value) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                else -> {
                    if (c < ' ') {
                        sb.append(String.format("\\u%04x", c.code))
                    } else {
                        sb.append(c)
                    }
                }
            }
        }
        sb.append('"')
    }
}

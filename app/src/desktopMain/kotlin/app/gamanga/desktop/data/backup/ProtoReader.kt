package app.gamanga.desktop.data.backup

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 零依赖 protobuf wire format 读取器，用于解析 Mihon / Tachiyomi（含 SY / Komikku）备份。
 *
 * CONSTRAINT: 严格限制最大字段数与最大递归深度，拒绝非正字段号与长度移位溢出，
 * 避免恶意或损坏的 `.tachibk` / `.proto` 触发 OOM 或栈溢出。
 */
internal sealed class ProtoValue {
    data class VarInt(val value: Long) : ProtoValue()
    data class Fixed64(val value: Long) : ProtoValue()
    data class Fixed32(val value: Int) : ProtoValue()
    data class Bytes(val value: ByteArray) : ProtoValue() {
        override fun equals(other: Any?) = other is Bytes && value.contentEquals(other.value)
        override fun hashCode() = value.contentHashCode()
    }
}

internal data class ProtoField(val number: Int, val value: ProtoValue)

internal const val DEFAULT_PROTO_MAX_FIELDS: Int = 500_000
internal const val DEFAULT_PROTO_MAX_DEPTH: Int = 16

internal fun parseProtobuf(
    bytes: ByteArray,
    depth: Int = 0,
    maxFields: Int = DEFAULT_PROTO_MAX_FIELDS,
    maxDepth: Int = DEFAULT_PROTO_MAX_DEPTH,
): List<ProtoField> {
    if (depth > maxDepth) {
        throw IllegalArgumentException("protobuf nesting depth exceeded $maxDepth")
    }
    val out = ArrayList<ProtoField>()
    var i = 0
    while (i < bytes.size) {
        if (out.size >= maxFields) {
            throw IllegalArgumentException("protobuf field count exceeded $maxFields")
        }
        val (tag, nextAfterTag) = readVarInt(bytes, i, "tag")
        i = nextAfterTag
        val numberLong = tag ushr 3
        if (numberLong <= 0L || numberLong > Int.MAX_VALUE) {
            throw IllegalArgumentException("invalid field number $numberLong")
        }
        val number = numberLong.toInt()
        when (val wireType = (tag and 0x7).toInt()) {
            0 -> {
                val (v, next) = readVarInt(bytes, i, "varint")
                i = next
                out += ProtoField(number, ProtoValue.VarInt(v))
            }
            1 -> {
                if (i > bytes.size - 8) throw IllegalArgumentException("truncated fixed64")
                val v = ByteBuffer.wrap(bytes, i, 8).order(ByteOrder.LITTLE_ENDIAN).long
                i += 8
                out += ProtoField(number, ProtoValue.Fixed64(v))
            }
            2 -> {
                val (lenLong, next) = readVarInt(bytes, i, "length")
                i = next
                if (lenLong < 0L || lenLong > Int.MAX_VALUE || lenLong > (bytes.size - i).toLong()) {
                    throw IllegalArgumentException("truncated bytes")
                }
                val len = lenLong.toInt()
                out += ProtoField(number, ProtoValue.Bytes(bytes.copyOfRange(i, i + len)))
                i += len
            }
            3 -> {
                i = skipGroup(bytes, i, number, depth + 1, maxDepth)
            }
            4 -> {
                throw IllegalArgumentException("unexpected end-group tag (field $number)")
            }
            5 -> {
                if (i > bytes.size - 4) throw IllegalArgumentException("truncated fixed32")
                val v = ByteBuffer.wrap(bytes, i, 4).order(ByteOrder.LITTLE_ENDIAN).int
                i += 4
                out += ProtoField(number, ProtoValue.Fixed32(v))
            }
            else -> throw IllegalArgumentException("unsupported wire type $wireType (field $number)")
        }
    }
    return out
}

private fun readVarInt(bytes: ByteArray, start: Int, label: String): Pair<Long, Int> {
    var i = start
    var v = 0L
    var shift = 0
    while (true) {
        if (i >= bytes.size) throw IllegalArgumentException("truncated $label")
        val b = bytes[i++].toInt() and 0xFF
        if (shift == 63 && (b and 0xFE) != 0) {
            throw IllegalArgumentException("$label overflow")
        }
        v = v or ((b and 0x7F).toLong() shl shift)
        if ((b and 0x80) == 0) return v to i
        shift += 7
        if (shift > 63) throw IllegalArgumentException("$label too long")
    }
}

private fun skipGroup(
    bytes: ByteArray,
    start: Int,
    groupNumber: Int,
    depth: Int,
    maxDepth: Int,
): Int {
    if (depth > maxDepth) {
        throw IllegalArgumentException("protobuf group nesting depth exceeded $maxDepth")
    }
    var i = start
    while (i < bytes.size) {
        val (tag, afterTag) = readVarInt(bytes, i, "group tag")
        i = afterTag
        val numLong = tag ushr 3
        if (numLong <= 0L || numLong > Int.MAX_VALUE) {
            throw IllegalArgumentException("invalid field number in group: $numLong")
        }
        val num = numLong.toInt()
        when (val wireType = (tag and 0x7).toInt()) {
            0 -> i = readVarInt(bytes, i, "group varint").second
            1 -> {
                if (i > bytes.size - 8) throw IllegalArgumentException("truncated group fixed64")
                i += 8
            }
            2 -> {
                val (lenLong, afterLen) = readVarInt(bytes, i, "group length")
                i = afterLen
                if (lenLong < 0L || lenLong > (bytes.size - i).toLong()) {
                    throw IllegalArgumentException("truncated group bytes")
                }
                i += lenLong.toInt()
            }
            3 -> i = skipGroup(bytes, i, num, depth + 1, maxDepth)
            4 -> {
                if (num != groupNumber) {
                    throw IllegalArgumentException("mismatched end-group $num (expected $groupNumber)")
                }
                return i
            }
            5 -> {
                if (i > bytes.size - 4) throw IllegalArgumentException("truncated group fixed32")
                i += 4
            }
            else -> throw IllegalArgumentException("unsupported wire type $wireType in group")
        }
    }
    throw IllegalArgumentException("unterminated group (field $groupNumber)")
}

internal fun List<ProtoField>.strings(number: Int): List<String> =
    filter { it.number == number }.mapNotNull { (it.value as? ProtoValue.Bytes)?.value?.decodeToString() }

internal fun List<ProtoField>.string(number: Int): String? = strings(number).firstOrNull()

internal fun List<ProtoField>.long(number: Int): Long? =
    filter { it.number == number }.firstNotNullOfOrNull { (it.value as? ProtoValue.VarInt)?.value }

/** ZigZag 解码后的有符号 64 位整数（protobuf sint64）。 */
internal fun List<ProtoField>.sint64(number: Int): Long? =
    long(number)?.let { (it ushr 1) xor -(it and 1L) }

/** 同时兼容 unpacked repeated varint 与 packed length-delimited varint。 */
internal fun List<ProtoField>.longs(number: Int): List<Long> {
    val out = ArrayList<Long>()
    for (field in this) {
        if (field.number != number) continue
        when (val v = field.value) {
            is ProtoValue.VarInt -> out += v.value
            is ProtoValue.Bytes -> out += decodePackedVarInts(v.value)
            else -> Unit
        }
    }
    return out
}

internal fun List<ProtoField>.packedLongs(number: Int): List<Long> =
    filter { it.number == number }
        .mapNotNull { (it.value as? ProtoValue.Bytes)?.value }
        .flatMap(::decodePackedVarInts)

private fun decodePackedVarInts(bytes: ByteArray): List<Long> {
    val out = ArrayList<Long>()
    var i = 0
    while (i < bytes.size) {
        val (v, next) = readVarInt(bytes, i, "packed varint")
        out += v
        i = next
    }
    return out
}

internal fun List<ProtoField>.bool(number: Int): Boolean? =
    long(number)?.let { it != 0L }

internal fun List<ProtoField>.float(number: Int): Float? =
    filter { it.number == number }.firstNotNullOfOrNull { field ->
        val raw = when (val v = field.value) {
            is ProtoValue.Fixed32 -> Float.fromBits(v.value)
            is ProtoValue.Fixed64 -> Double.fromBits(v.value).toFloat()
            else -> null
        }
        raw?.takeIf { it.isFinite() }
    }

internal fun List<ProtoField>.stringAny(vararg numbers: Int): String? {
    for (n in numbers) string(n)?.let { return it }
    return null
}

internal fun List<ProtoField>.longAny(vararg numbers: Int): Long? {
    for (n in numbers) long(n)?.let { return it }
    return null
}

internal fun List<ProtoField>.byteBlobs(): List<ByteArray> =
    mapNotNull { (it.value as? ProtoValue.Bytes)?.value }

/** 文件头判图：JPEG / PNG / GIF / WEBP，且至少 512 字节。 */
internal fun looksLikeImage(bytes: ByteArray): Boolean {
    if (bytes.size < 512) return false
    fun at(i: Int): Int = bytes[i].toInt() and 0xFF
    return when {
        bytes.size > 3 && at(0) == 0xFF && at(1) == 0xD8 && at(2) == 0xFF -> true
        bytes.size > 8 && at(0) == 0x89 && at(1) == 0x50 && at(2) == 0x4E && at(3) == 0x47 -> true
        bytes.size > 6 && at(0) == 0x47 && at(1) == 0x49 && at(2) == 0x46 -> true
        bytes.size > 12 && at(0) == 0x52 && at(1) == 0x49 && at(2) == 0x46 && at(3) == 0x46 &&
            at(8) == 0x57 && at(9) == 0x45 && at(10) == 0x42 && at(11) == 0x50 -> true
        else -> false
    }
}

internal fun List<ProtoField>.messagesAny(vararg numbers: Int, depth: Int = 1): List<List<ProtoField>> {
    for (n in numbers) {
        val hit = messages(n, depth = depth)
        if (hit.isNotEmpty()) return hit
    }
    return emptyList()
}

internal fun List<ProtoField>.messages(number: Int, depth: Int = 1): List<List<ProtoField>> =
    filter { it.number == number }
        .mapNotNull { (it.value as? ProtoValue.Bytes)?.value?.let { raw -> parseProtobuf(raw, depth = depth) } }

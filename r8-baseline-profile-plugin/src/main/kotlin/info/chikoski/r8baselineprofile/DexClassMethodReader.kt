package info.chikoski.r8baselineprofile

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal data class DexMethodInfo(
    val name: String,
    val proto: String,
    val hasCode: Boolean,
    val accessFlags: Int,
)

internal data class DexClassInfo(
    val classDescriptor: String,
    val methods: List<DexMethodInfo>,
)

/**
 * Minimal pure-Kotlin binary DEX reader supporting standard single-DEX files (versions 035–041,
 * excluding multi-section DEX 041 container layouts).
 *
 * Extracts class definitions and their declared direct and virtual methods, including whether each
 * method carries Dalvik bytecode (`codeOff != 0`).
 */
internal object DexClassMethodReader {
    private const val MIN_HEADER_SIZE = 112
    private const val ENDIAN_CONSTANT = 0x12345678

    private const val OFF_ENDIAN_TAG = 0x28
    private const val OFF_STRING_IDS_SIZE = 0x38
    private const val OFF_STRING_IDS_OFF = 0x3C
    private const val OFF_TYPE_IDS_SIZE = 0x40
    private const val OFF_TYPE_IDS_OFF = 0x44
    private const val OFF_PROTO_IDS_SIZE = 0x48
    private const val OFF_PROTO_IDS_OFF = 0x4C
    private const val OFF_METHOD_IDS_SIZE = 0x58
    private const val OFF_METHOD_IDS_OFF = 0x5C
    private const val OFF_CLASS_DEFS_SIZE = 0x60
    private const val OFF_CLASS_DEFS_OFF = 0x64

    fun readDexDirectories(directories: Collection<File>): List<DexClassInfo> {
        val dexFiles = directories
            .asSequence()
            .filter { it.exists() }
            .flatMap { dir ->
                if (dir.isFile && dir.name.endsWith(".dex", ignoreCase = true)) {
                    sequenceOf(dir to dir.name)
                } else if (dir.isDirectory) {
                    dir.walkTopDown()
                        .filter { it.isFile && it.name.endsWith(".dex", ignoreCase = true) }
                        .map { it to it.relativeTo(dir).invariantSeparatorsPath }
                } else {
                    emptySequence()
                }
            }
            .sortedWith(compareBy({ it.second }, { it.first.absolutePath }))
            .map { it.first }
            .distinctBy { it.canonicalPath }
            .toList()

        val result = ArrayList<DexClassInfo>()
        for (dexFile in dexFiles) {
            result.addAll(readDexBytes(dexFile.readBytes(), dexFile.absolutePath))
        }
        return result
    }

    internal fun readDexBytes(bytes: ByteArray, sourceName: String = "<memory>"): List<DexClassInfo> {
        require(bytes.size >= MIN_HEADER_SIZE) {
            "DEX file '$sourceName' is too small (${bytes.size} bytes)"
        }
        validateMagic(bytes, sourceName)

        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val endianTag = buf.getInt(OFF_ENDIAN_TAG)
        require(endianTag == ENDIAN_CONSTANT) {
            "Unsupported DEX endian tag 0x${endianTag.toUInt().toString(16)} in '$sourceName'"
        }

        val stringIdsSize = readUnsignedInt(buf, OFF_STRING_IDS_SIZE)
        val stringIdsOff = readUnsignedInt(buf, OFF_STRING_IDS_OFF)
        val typeIdsSize = readUnsignedInt(buf, OFF_TYPE_IDS_SIZE)
        val typeIdsOff = readUnsignedInt(buf, OFF_TYPE_IDS_OFF)
        val protoIdsSize = readUnsignedInt(buf, OFF_PROTO_IDS_SIZE)
        val protoIdsOff = readUnsignedInt(buf, OFF_PROTO_IDS_OFF)
        val methodIdsSize = readUnsignedInt(buf, OFF_METHOD_IDS_SIZE)
        val methodIdsOff = readUnsignedInt(buf, OFF_METHOD_IDS_OFF)
        val classDefsSize = readUnsignedInt(buf, OFF_CLASS_DEFS_SIZE)
        val classDefsOff = readUnsignedInt(buf, OFF_CLASS_DEFS_OFF)

        val strings = readStrings(bytes, buf, stringIdsSize, stringIdsOff)
        val types = readTypes(buf, typeIdsSize, typeIdsOff, strings)
        val protos = readProtos(buf, protoIdsSize, protoIdsOff, types)
        val methods = readMethodIds(buf, methodIdsSize, methodIdsOff, strings, protos)

        val classInfos = ArrayList<DexClassInfo>(classDefsSize)
        for (i in 0 until classDefsSize) {
            val base = classDefsOff + i * 32
            val classIdx = readUnsignedInt(buf, base)
            val classDataOff = readUnsignedInt(buf, base + 24)
            val classDesc = types[classIdx]
            if (classDataOff == 0) {
                classInfos.add(DexClassInfo(classDesc, emptyList()))
                continue
            }
            val declaredMethods = readClassDataMethods(bytes, classDataOff, methods)
            classInfos.add(DexClassInfo(classDesc, declaredMethods))
        }
        return classInfos
    }

    private fun validateMagic(bytes: ByteArray, sourceName: String) {
        val validPrefix = bytes[0] == 'd'.code.toByte() &&
            bytes[1] == 'e'.code.toByte() &&
            bytes[2] == 'x'.code.toByte() &&
            bytes[3] == '\n'.code.toByte() &&
            bytes[7] == 0.toByte()
        val versionOk = bytes[4] in '0'.code.toByte()..'9'.code.toByte() &&
            bytes[5] in '0'.code.toByte()..'9'.code.toByte() &&
            bytes[6] in '0'.code.toByte()..'9'.code.toByte()
        require(validPrefix && versionOk) {
            "Invalid DEX magic header in '$sourceName'"
        }
    }

    private fun readStrings(bytes: ByteArray, buf: ByteBuffer, count: Int, offset: Int): Array<String> {
        return Array(count) { i ->
            val stringDataOff = readUnsignedInt(buf, offset + i * 4)
            readMutf8String(bytes, stringDataOff)
        }
    }

    private fun readTypes(buf: ByteBuffer, count: Int, offset: Int, strings: Array<String>): Array<String> {
        return Array(count) { i ->
            val descriptorIdx = readUnsignedInt(buf, offset + i * 4)
            strings[descriptorIdx]
        }
    }

    private fun readProtos(buf: ByteBuffer, count: Int, offset: Int, types: Array<String>): Array<String> {
        return Array(count) { i ->
            val base = offset + i * 12
            val returnTypeIdx = readUnsignedInt(buf, base + 4)
            val parametersOff = readUnsignedInt(buf, base + 8)
            buildString {
                append('(')
                if (parametersOff != 0) {
                    val paramCount = readUnsignedInt(buf, parametersOff)
                    for (p in 0 until paramCount) {
                        val typeIdx = buf.getShort(parametersOff + 4 + p * 2).toInt() and 0xFFFF
                        append(types[typeIdx])
                    }
                }
                append(')')
                append(types[returnTypeIdx])
            }
        }
    }

    private data class MethodIdEntry(
        val name: String,
        val proto: String,
    )

    private fun readMethodIds(
        buf: ByteBuffer,
        count: Int,
        offset: Int,
        strings: Array<String>,
        protos: Array<String>,
    ): Array<MethodIdEntry> {
        return Array(count) { i ->
            val base = offset + i * 8
            val protoIdx = buf.getShort(base + 2).toInt() and 0xFFFF
            val nameIdx = readUnsignedInt(buf, base + 4)
            MethodIdEntry(
                name = strings[nameIdx],
                proto = protos[protoIdx],
            )
        }
    }

    private fun readClassDataMethods(
        bytes: ByteArray,
        classDataOff: Int,
        methodIds: Array<MethodIdEntry>,
    ): List<DexMethodInfo> {
        val cursor = Cursor(bytes, classDataOff)
        val staticFieldsSize = cursor.readUleb128()
        val instanceFieldsSize = cursor.readUleb128()
        val directMethodsSize = cursor.readUleb128()
        val virtualMethodsSize = cursor.readUleb128()

        val fieldCount = staticFieldsSize + instanceFieldsSize
        for (i in 0 until fieldCount) {
            cursor.readUleb128() // field_idx_diff
            cursor.readUleb128() // access_flags
        }

        val result = ArrayList<DexMethodInfo>(directMethodsSize + virtualMethodsSize)
        readEncodedMethods(cursor, directMethodsSize, methodIds, result)
        readEncodedMethods(cursor, virtualMethodsSize, methodIds, result)
        return result
    }

    private fun readEncodedMethods(
        cursor: Cursor,
        count: Int,
        methodIds: Array<MethodIdEntry>,
        out: MutableList<DexMethodInfo>,
    ) {
        var methodIdx = 0
        for (i in 0 until count) {
            methodIdx += cursor.readUleb128()
            val accessFlags = cursor.readUleb128()
            val codeOff = cursor.readUleb128()
            val entry = methodIds[methodIdx]
            out.add(
                DexMethodInfo(
                    name = entry.name,
                    proto = entry.proto,
                    hasCode = codeOff != 0,
                    accessFlags = accessFlags,
                ),
            )
        }
    }

    private fun readUnsignedInt(buf: ByteBuffer, offset: Int): Int {
        val value = buf.getInt(offset)
        require(value >= 0) { "DEX offset/size overflow at 0x${offset.toString(16)}" }
        return value
    }

    private fun readMutf8String(bytes: ByteArray, startOffset: Int): String {
        val cursor = Cursor(bytes, startOffset)
        val utf16Len = cursor.readUleb128()
        var out = CharArray(utf16Len.coerceAtLeast(16))
        var outIdx = 0
        var pos = cursor.pos

        while (true) {
            val b0 = bytes[pos++].toInt() and 0xFF
            if (b0 == 0) break
            val ch = when {
                (b0 and 0x80) == 0 -> b0.toChar()
                (b0 and 0xE0) == 0xC0 -> {
                    val b1 = bytes[pos++].toInt() and 0xFF
                    (((b0 and 0x1F) shl 6) or (b1 and 0x3F)).toChar()
                }
                (b0 and 0xF0) == 0xE0 -> {
                    val b1 = bytes[pos++].toInt() and 0xFF
                    val b2 = bytes[pos++].toInt() and 0xFF
                    (((b0 and 0x0F) shl 12) or ((b1 and 0x3F) shl 6) or (b2 and 0x3F)).toChar()
                }
                else -> throw IllegalArgumentException("Invalid MUTF-8 byte 0x${b0.toString(16)} at $pos")
            }
            if (outIdx == out.size) {
                out = out.copyOf(out.size * 2)
            }
            out[outIdx++] = ch
        }
        return String(out, 0, outIdx)
    }

    private class Cursor(private val bytes: ByteArray, var pos: Int) {
        fun readUleb128(): Int {
            var result = 0
            var shift = 0
            while (true) {
                val b = bytes[pos++].toInt() and 0xFF
                result = result or ((b and 0x7F) shl shift)
                if ((b and 0x80) == 0) return result
                shift += 7
                require(shift < 35) { "Invalid ULEB128 sequence near offset $pos" }
            }
        }
    }
}

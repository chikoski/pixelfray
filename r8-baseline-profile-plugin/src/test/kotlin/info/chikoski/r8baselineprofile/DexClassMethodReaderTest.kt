package info.chikoski.r8baselineprofile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class DexClassMethodReaderTest {
    @get:Rule
    val tempFolder = TemporaryFolder()
    @Test
    fun `parses classes, concrete methods, abstract methods, and classes without class_data_off`() {
        val dexBytes = buildMinimalDex(
            classes = listOf(
                TestDexClass(
                    descriptor = "La/B;",
                    directMethods = listOf(
                        TestDexMethod("<init>", listOf(), "V", codeOff = 0x200),
                    ),
                    virtualMethods = listOf(
                        TestDexMethod("run", listOf("I", "Ljava/lang/String;"), "Z", codeOff = 0x220),
                        TestDexMethod("abstractCall", listOf(), "V", codeOff = 0),
                    ),
                ),
                TestDexClass(
                    descriptor = "La/MarkerInterface;",
                    directMethods = emptyList(),
                    virtualMethods = emptyList(),
                    omitClassData = true,
                ),
            ),
        )

        val parsed = DexClassMethodReader.readDexBytes(dexBytes)
        assertEquals(2, parsed.size)

        val clsB = parsed[0]
        assertEquals("La/B;", clsB.classDescriptor)
        assertEquals(3, clsB.methods.size)
        assertEquals("<init>", clsB.methods[0].name)
        assertEquals("()V", clsB.methods[0].proto)
        assertTrue(clsB.methods[0].hasCode)

        assertEquals("run", clsB.methods[1].name)
        assertEquals("(ILjava/lang/String;)Z", clsB.methods[1].proto)
        assertTrue(clsB.methods[1].hasCode)

        assertEquals("abstractCall", clsB.methods[2].name)
        assertEquals("()V", clsB.methods[2].proto)
        assertFalse(clsB.methods[2].hasCode)

        val marker = parsed[1]
        assertEquals("La/MarkerInterface;", marker.classDescriptor)
        assertTrue(marker.methods.isEmpty())
    }

    @Test
    fun `rejects invalid DEX magic header`() {
        val badBytes = ByteArray(128)
        assertThrows(IllegalArgumentException::class.java) {
            DexClassMethodReader.readDexBytes(badBytes, "bad.dex")
        }
    }

    @Test
    fun `skips static and instance fields, decodes multibyte MUTF-8, and reads deduplicated dex directories`() {
        val dex1 = buildMinimalDex(
            classes = listOf(
                TestDexClass(
                    descriptor = "La/WithFields;",
                    staticFieldCount = 2,
                    instanceFieldCount = 3,
                    directMethods = listOf(
                        TestDexMethod("greet\u00e9\u3042", listOf(), "V", codeOff = 0x300),
                    ),
                    virtualMethods = emptyList(),
                ),
            ),
        )
        val dex2 = buildMinimalDex(
            classes = listOf(
                TestDexClass(
                    descriptor = "La/SecondDex;",
                    directMethods = emptyList(),
                    virtualMethods = listOf(
                        TestDexMethod("run", listOf(), "V", codeOff = 0x310),
                    ),
                ),
            ),
        )

        val dir1 = tempFolder.newFolder("dex1")
        val sub = dir1.resolve("sub").apply { mkdirs() }
        val file1 = dir1.resolve("classes.dex").apply { writeBytes(dex1) }
        sub.resolve("classes2.dex").writeBytes(dex2)

        val parsed = DexClassMethodReader.readDexDirectories(listOf(dir1, file1))
        assertEquals(2, parsed.size)
        assertEquals("La/WithFields;", parsed[0].classDescriptor)
        assertEquals("greet\u00e9\u3042", parsed[0].methods.single().name)
        assertEquals("La/SecondDex;", parsed[1].classDescriptor)
        assertEquals("run", parsed[1].methods.single().name)
    }

    private data class TestDexMethod(
        val name: String,
        val paramTypes: List<String>,
        val returnType: String,
        val codeOff: Int,
    )

    private data class TestDexClass(
        val descriptor: String,
        val directMethods: List<TestDexMethod>,
        val virtualMethods: List<TestDexMethod>,
        val omitClassData: Boolean = false,
        val staticFieldCount: Int = 0,
        val instanceFieldCount: Int = 0,
    )

    private fun buildMinimalDex(classes: List<TestDexClass>): ByteArray {
        val strings = LinkedHashSet<String>()
        val types = LinkedHashSet<String>()
        val protos = LinkedHashSet<Pair<List<String>, String>>()
        data class MethodKey(val cls: String, val name: String, val params: List<String>, val ret: String)
        val methodKeys = LinkedHashSet<MethodKey>()

        for (c in classes) {
            types.add(c.descriptor)
            strings.add(c.descriptor)
            for (m in c.directMethods + c.virtualMethods) {
                strings.add(m.name)
                types.add(m.returnType)
                strings.add(m.returnType)
                for (p in m.paramTypes) {
                    types.add(p)
                    strings.add(p)
                }
                protos.add(m.paramTypes to m.returnType)
                methodKeys.add(MethodKey(c.descriptor, m.name, m.paramTypes, m.returnType))
            }
        }
        strings.add("V") // shorty placeholder

        val stringList = strings.toList()
        val stringIdx = stringList.withIndex().associate { it.value to it.index }
        val typeList = types.toList()
        val typeIdx = typeList.withIndex().associate { it.value to it.index }
        val protoList = protos.toList()
        val protoIdx = protoList.withIndex().associate { it.value to it.index }
        val methodList = methodKeys.toList()
        val methodIdx = methodList.withIndex().associate { it.value to it.index }

        val headerSize = 112
        val stringIdsOff = headerSize
        val typeIdsOff = stringIdsOff + stringList.size * 4
        val protoIdsOff = typeIdsOff + typeList.size * 4
        val methodIdsOff = protoIdsOff + protoList.size * 12
        val classDefsOff = methodIdsOff + methodList.size * 8
        val dataStart = classDefsOff + classes.size * 32

        val dataOut = ByteArrayOutputStream()
        fun currentDataOff(): Int = dataStart + dataOut.size()
        fun align4() {
            while (currentDataOff() % 4 != 0) dataOut.write(0)
        }

        // Write string_data items (MUTF-8)
        val stringDataOffs = IntArray(stringList.size)
        for ((i, s) in stringList.withIndex()) {
            stringDataOffs[i] = currentDataOff()
            writeUleb128(dataOut, s.length)
            writeMutf8Bytes(dataOut, s)
            dataOut.write(0)
        }

        // Write type_list for protos with parameters
        val protoParamsOffs = IntArray(protoList.size)
        for ((i, proto) in protoList.withIndex()) {
            if (proto.first.isEmpty()) {
                protoParamsOffs[i] = 0
            } else {
                align4()
                protoParamsOffs[i] = currentDataOff()
                val tlBuf = ByteBuffer.allocate(4 + proto.first.size * 2).order(ByteOrder.LITTLE_ENDIAN)
                tlBuf.putInt(proto.first.size)
                for (p in proto.first) {
                    tlBuf.putShort(typeIdx.getValue(p).toShort())
                }
                dataOut.write(tlBuf.array())
            }
        }

        // Write class_data_item payloads
        val classDataOffs = IntArray(classes.size)
        for ((i, c) in classes.withIndex()) {
            if (c.omitClassData) {
                classDataOffs[i] = 0
                continue
            }
            classDataOffs[i] = currentDataOff()
            writeUleb128(dataOut, c.staticFieldCount)
            writeUleb128(dataOut, c.instanceFieldCount)
            writeUleb128(dataOut, c.directMethods.size)
            writeUleb128(dataOut, c.virtualMethods.size)
            for (f in 0 until (c.staticFieldCount + c.instanceFieldCount)) {
                writeUleb128(dataOut, if (f == 0) 0 else 1)
                writeUleb128(dataOut, 1)
            }

            fun writeMethods(list: List<TestDexMethod>) {
                val sorted = list.sortedBy { methodIdx.getValue(MethodKey(c.descriptor, it.name, it.paramTypes, it.returnType)) }
                var prev = 0
                for (m in sorted) {
                    val idx = methodIdx.getValue(MethodKey(c.descriptor, m.name, m.paramTypes, m.returnType))
                    writeUleb128(dataOut, idx - prev)
                    writeUleb128(dataOut, 1) // ACC_PUBLIC
                    writeUleb128(dataOut, m.codeOff)
                    prev = idx
                }
            }
            writeMethods(c.directMethods)
            writeMethods(c.virtualMethods)
        }

        val dataBytes = dataOut.toByteArray()
        val totalSize = dataStart + dataBytes.size
        val buf = ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN)

        // Header
        buf.put("dex\n039\u0000".toByteArray(Charsets.US_ASCII))
        buf.putInt(0x20, totalSize)
        buf.putInt(0x24, headerSize)
        buf.putInt(0x28, 0x12345678)
        buf.putInt(0x38, stringList.size)
        buf.putInt(0x3C, stringIdsOff)
        buf.putInt(0x40, typeList.size)
        buf.putInt(0x44, typeIdsOff)
        buf.putInt(0x48, protoList.size)
        buf.putInt(0x4C, protoIdsOff)
        buf.putInt(0x58, methodList.size)
        buf.putInt(0x5C, methodIdsOff)
        buf.putInt(0x60, classes.size)
        buf.putInt(0x64, classDefsOff)

        // string_ids
        for ((i, off) in stringDataOffs.withIndex()) {
            buf.putInt(stringIdsOff + i * 4, off)
        }
        // type_ids
        for ((i, t) in typeList.withIndex()) {
            buf.putInt(typeIdsOff + i * 4, stringIdx.getValue(t))
        }
        // proto_ids
        for ((i, proto) in protoList.withIndex()) {
            val base = protoIdsOff + i * 12
            buf.putInt(base, stringIdx.getValue("V"))
            buf.putInt(base + 4, typeIdx.getValue(proto.second))
            buf.putInt(base + 8, protoParamsOffs[i])
        }
        // method_ids
        for ((i, m) in methodList.withIndex()) {
            val base = methodIdsOff + i * 8
            buf.putShort(base, typeIdx.getValue(m.cls).toShort())
            buf.putShort(base + 2, protoIdx.getValue(m.params to m.ret).toShort())
            buf.putInt(base + 4, stringIdx.getValue(m.name))
        }
        // class_defs
        for ((i, c) in classes.withIndex()) {
            val base = classDefsOff + i * 32
            buf.putInt(base, typeIdx.getValue(c.descriptor))
            buf.putInt(base + 24, classDataOffs[i])
        }
        // data
        buf.position(dataStart)
        buf.put(dataBytes)
        return buf.array()
    }

    private fun writeMutf8Bytes(out: ByteArrayOutputStream, s: String) {
        for (ch in s) {
            val code = ch.code
            when {
                code in 1..0x7F -> out.write(code)
                code <= 0x7FF -> {
                    out.write(0xC0 or (code ushr 6))
                    out.write(0x80 or (code and 0x3F))
                }
                else -> {
                    out.write(0xE0 or (code ushr 12))
                    out.write(0x80 or ((code ushr 6) and 0x3F))
                    out.write(0x80 or (code and 0x3F))
                }
            }
        }
    }

    private fun writeUleb128(out: ByteArrayOutputStream, value: Int) {
        var v = value
        while (true) {
            val b = v and 0x7F
            v = v ushr 7
            if (v == 0) {
                out.write(b)
                return
            } else {
                out.write(b or 0x80)
            }
        }
    }
}

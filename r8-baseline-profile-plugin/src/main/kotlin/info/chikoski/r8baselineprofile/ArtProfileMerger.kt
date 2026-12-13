package info.chikoski.r8baselineprofile

import java.io.File

internal data class MethodRef(
    val classDesc: String,
    val name: String,
    val proto: String,
) : Comparable<MethodRef> {
    override fun compareTo(other: MethodRef): Int {
        val c = classDesc.compareTo(other.classDesc)
        if (c != 0) return c
        val n = name.compareTo(other.name)
        if (n != 0) return n
        return proto.compareTo(other.proto)
    }
}

internal data class MergeResult(
    val obfuscatedHrf: String,
    val readableHrf: String,
    val stats: MergeStats,
)

internal data class MergeStats(
    val libraryClassCount: Int,
    val libraryMethodCount: Int,
    val generatedClassCount: Int,
    val generatedMethodCount: Int,
    val startupMethodCount: Int,
    val totalClassCount: Int,
    val totalMethodCount: Int,
)

/**
 * Merges R8-derived profile entries with upstream library ART profile entries and emits both
 * obfuscated HRF (for `profgen`) and human-readable deobfuscated HRF (for inspection).
 */
internal object ArtProfileMerger {
    fun merge(
        upstreamProfileFile: File?,
        mappingIndex: R8MappingIndex,
        dexClasses: List<DexClassInfo>,
        defaultFlagsMask: Int,
        startupFlagsMask: Int,
        includeLibraryProfiles: Boolean,
        includeAbstractOrNativeMethods: Boolean,
    ): MergeResult {
        val classes = LinkedHashSet<String>()
        val methods = LinkedHashMap<MethodRef, Int>()

        var libraryClassCount = 0
        var libraryMethodCount = 0

        if (includeLibraryProfiles && upstreamProfileFile != null && upstreamProfileFile.isFile) {
            parseExistingHrf(upstreamProfileFile).let { parsed ->
                for (cls in parsed.classes) {
                    if (classes.add(cls)) libraryClassCount++
                }
                for ((ref, mask) in parsed.methods) {
                    val prev = methods[ref]
                    if (prev == null) libraryMethodCount++
                    methods[ref] = if (prev == null) mask else (prev or mask)
                }
            }
        }

        val generatedClasses = LinkedHashSet<String>()
        val generatedMethods = LinkedHashMap<MethodRef, GeneratedMethodMeta>()
        val startupMethods = LinkedHashSet<MethodRef>()
        val readableClassLines = LinkedHashSet<String>()

        for (dexClass in dexClasses) {
            val obfDesc = dexClass.classDescriptor
            val headerMatch = mappingIndex.matchedHeaderClasses[obfDesc]
            if (headerMatch != null) {
                classes.add(obfDesc)
                generatedClasses.add(obfDesc)
                readableClassLines.add(ProfileRulesFilter.classNameToDescriptor(headerMatch.primaryOriginalClassName))
            }

            for (dexMethod in dexClass.methods) {
                if (!dexMethod.hasCode && !includeAbstractOrNativeMethods) {
                    continue
                }
                val resolved = mappingIndex.resolveMethod(obfDesc, dexMethod.name, dexMethod.proto) ?: continue
                val flagMask = when (resolved.decision) {
                    MatchDecision.INCLUDED_STARTUP -> startupFlagsMask
                    MatchDecision.INCLUDED_DEFAULT -> defaultFlagsMask
                    MatchDecision.EXCLUDED -> continue
                }
                val ref = MethodRef(obfDesc, dexMethod.name, dexMethod.proto)
                val prev = methods[ref]
                methods[ref] = if (prev == null) flagMask else (prev or flagMask)
                generatedMethods[ref] = GeneratedMethodMeta(
                    originalClassDesc = ProfileRulesFilter.classNameToDescriptor(resolved.originalClassName),
                    originalMethodName = resolved.originalMethodName,
                    obfProto = dexMethod.proto,
                    flagMask = flagMask,
                )
                if (resolved.decision == MatchDecision.INCLUDED_STARTUP) {
                    startupMethods.add(ref)
                }
            }
        }

        val obfuscatedHrf = serializeObfuscatedHrf(classes, methods)
        val stats = MergeStats(
            libraryClassCount = libraryClassCount,
            libraryMethodCount = libraryMethodCount,
            generatedClassCount = generatedClasses.size,
            generatedMethodCount = generatedMethods.size,
            startupMethodCount = startupMethods.size,
            totalClassCount = classes.size,
            totalMethodCount = methods.size,
        )
        val readableHrf = serializeReadableHrf(readableClassLines, generatedMethods.values, stats)

        return MergeResult(
            obfuscatedHrf = obfuscatedHrf,
            readableHrf = readableHrf,
            stats = stats,
        )
    }

    internal data class ParsedHrf(
        val classes: Set<String>,
        val methods: Map<MethodRef, Int>,
    )

    internal fun parseExistingHrf(file: File): ParsedHrf {
        val classes = LinkedHashSet<String>()
        val methods = LinkedHashMap<MethodRef, Int>()

        file.bufferedReader(Charsets.UTF_8).useLines { lines ->
            for (rawLine in lines) {
                val line = rawLine.trim()
                if (line.isEmpty() || line.startsWith('#')) continue

                val arrowIdx = line.indexOf("->")
                if (arrowIdx < 0) {
                    if ((line.startsWith('L') || line.startsWith('[')) && line.endsWith(';')) {
                        classes.add(line)
                    }
                    continue
                }

                var flagEnd = 0
                while (flagEnd < arrowIdx && (line[flagEnd] == 'H' || line[flagEnd] == 'S' || line[flagEnd] == 'P')) {
                    flagEnd++
                }
                if (flagEnd == 0 || flagEnd >= arrowIdx) continue
                val descriptorStart = line[flagEnd]
                if (descriptorStart != 'L' && descriptorStart != '[') continue
                val flagsPrefix = line.substring(0, flagEnd)
                val mask = runCatching { ProfileFlags.parseMethodFlags(flagsPrefix) }.getOrNull() ?: continue

                val classDesc = line.substring(flagEnd, arrowIdx)
                val memberPart = line.substring(arrowIdx + 2)
                val parenIdx = memberPart.indexOf('(')
                if (parenIdx <= 0) continue

                val methodName = memberPart.substring(0, parenIdx)
                val proto = memberPart.substring(parenIdx)
                val ref = MethodRef(classDesc, methodName, proto)
                val prev = methods[ref]
                methods[ref] = if (prev == null) mask else (prev or mask)
            }
        }

        return ParsedHrf(classes = classes, methods = methods)
    }

    private fun serializeObfuscatedHrf(
        classes: Set<String>,
        methods: Map<MethodRef, Int>,
    ): String {
        val methodsByClass = HashMap<String, MutableList<Pair<MethodRef, Int>>>()
        for ((ref, mask) in methods) {
            methodsByClass.getOrPut(ref.classDesc) { ArrayList() }.add(ref to mask)
        }

        val allClasses = TreeSetCompat(classes)
        allClasses.addAll(methodsByClass.keys)

        return buildString {
            for (classDesc in allClasses.sorted()) {
                if (classDesc in classes) {
                    append(classDesc)
                    append('\n')
                }
                val classMethods = methodsByClass[classDesc] ?: continue
                classMethods.sortWith(compareBy({ it.first.name }, { it.first.proto }))
                for ((ref, mask) in classMethods) {
                    append(ProfileFlags.formatMethodFlags(mask))
                    append(ref.classDesc)
                    append("->")
                    append(ref.name)
                    append(ref.proto)
                    append('\n')
                }
            }
        }
    }

    private fun serializeReadableHrf(
        readableClasses: Set<String>,
        generatedMethods: Collection<GeneratedMethodMeta>,
        stats: MergeStats,
    ): String {
        val methodsByClass = HashMap<String, MutableList<GeneratedMethodMeta>>()
        for (meta in generatedMethods) {
            methodsByClass.getOrPut(meta.originalClassDesc) { ArrayList() }.add(meta)
        }

        val allClasses = LinkedHashSet<String>(readableClasses.size + methodsByClass.size)
        allClasses.addAll(readableClasses)
        allClasses.addAll(methodsByClass.keys)

        return buildString {
            append("# R8-derived baseline profile (human-readable)\n")
            append("# generatedClasses=${stats.generatedClassCount}, generatedMethods=${stats.generatedMethodCount}, startupMethods=${stats.startupMethodCount}\n")
            append("# libraryClasses=${stats.libraryClassCount}, libraryMethods=${stats.libraryMethodCount}\n")
            append("# totalClasses=${stats.totalClassCount}, totalMethods=${stats.totalMethodCount}\n")
            for (origDesc in allClasses.sorted()) {
                if (origDesc in readableClasses) {
                    append(origDesc)
                    append('\n')
                }
                val list = methodsByClass[origDesc] ?: continue
                list.sortWith(compareBy({ it.originalMethodName }, { it.obfProto }))
                for (meta in list) {
                    append(ProfileFlags.formatMethodFlags(meta.flagMask))
                    append(meta.originalClassDesc)
                    append("->")
                    append(meta.originalMethodName)
                    append(meta.obfProto)
                    append('\n')
                }
            }
        }
    }

    private data class GeneratedMethodMeta(
        val originalClassDesc: String,
        val originalMethodName: String,
        val obfProto: String,
        val flagMask: Int,
    )

    private fun TreeSetCompat(initial: Collection<String>): MutableSet<String> =
        LinkedHashSet(initial)
}

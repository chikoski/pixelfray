package info.chikoski.r8baselineprofile

import java.io.BufferedReader
import java.io.File

internal data class MethodSignatureKey(
    val obfClassDesc: String,
    val obfMethodName: String,
    val proto: String,
)

internal data class MethodNameKey(
    val obfClassDesc: String,
    val obfMethodName: String,
)

internal data class ResolvedMethodMapping(
    val originalClassName: String,
    val originalMethodName: String,
    val decision: MatchDecision,
)

internal data class MatchedHeaderClass(
    val primaryOriginalClassName: String,
    val decision: MatchDecision,
)

internal data class R8MappingIndex(
    val matchedHeaderClasses: Map<String, MatchedHeaderClass>,
    val exactMatchedMethods: Map<MethodSignatureKey, ResolvedMethodMapping>,
    val fallbackMatchedMethods: Map<MethodNameKey, ResolvedMethodMapping>,
    val excludedExactMethods: Set<MethodSignatureKey>,
    val excludedFallbackMethods: Set<MethodNameKey>,
) {
    fun resolveMethod(obfClassDesc: String, obfMethodName: String, proto: String): ResolvedMethodMapping? {
        val exactKey = MethodSignatureKey(obfClassDesc, obfMethodName, proto)
        exactMatchedMethods[exactKey]?.let { return it }
        if (exactKey in excludedExactMethods) return null

        val nameKey = MethodNameKey(obfClassDesc, obfMethodName)
        if (nameKey in excludedFallbackMethods) return null

        fallbackMatchedMethods[nameKey]?.let { return it }

        val header = matchedHeaderClasses[obfClassDesc] ?: return null
        return ResolvedMethodMapping(
            originalClassName = header.primaryOriginalClassName,
            originalMethodName = obfMethodName,
            decision = header.decision,
        )
    }
}

/**
 * Streaming parser for R8 `mapping.txt` files.
 *
 * Tracks both obfuscated class headers and method-level ownership so methods moved by R8
 * optimization or class merging are attributed to their true outermost non-synthesized original
 * class, while resolving unqualified simple class names emitted inside the active class block.
 */
internal object R8MappingParser {
    private const val REMOVED_CLASS_PREFIX = "R8\$\$REMOVED\$\$CLASS\$\$"
    private const val RESIDUAL_SIG_MARKER = "\"com.android.tools.r8.residualsignature\""
    private const val SYNTHESIZED_MARKER = "\"com.android.tools.r8.synthesized\""
    private const val SIGNATURE_FIELD = "\"signature\":\""

    fun parse(mappingFile: File, filter: ProfileRulesFilter): R8MappingIndex {
        require(mappingFile.isFile) { "R8 mapping file does not exist: ${mappingFile.absolutePath}" }

        val matchedHeaderClasses = LinkedHashMap<String, MatchedHeaderClass>()
        val exactMatchedMethods = HashMap<MethodSignatureKey, ResolvedMethodMapping>()
        val fallbackMatchedMethods = HashMap<MethodNameKey, ResolvedMethodMapping?>()
        val excludedExactMethods = HashSet<MethodSignatureKey>()
        val excludedFallbackMethods = HashSet<MethodNameKey>()

        var currentHeaderOrig: String? = null
        var currentObfDesc: String? = null
        var currentHeaderDecision = MatchDecision.EXCLUDED

        var pendingGroupKey: GroupKey? = null
        val pendingGroupFrames = ArrayList<ParsedFrame>(4)
        var pendingResidualProto: String? = null
        var currentOverloadIdentity: OverloadIdentity? = null
        var currentOverloadProto: String? = null
        val seenExcludedMethodNames = HashSet<String>()
        val synthesizedWrapperKeys = HashSet<WrapperFrameKey>()

        fun flushPendingGroup() {
            if (pendingGroupFrames.isEmpty()) return
            val effectiveFrame = selectEffectiveFrame(pendingGroupFrames, synthesizedWrapperKeys)
            pendingGroupFrames.clear()
            val obfDesc = currentObfDesc ?: return
            val frameIdentity = OverloadIdentity(
                obfMethodName = effectiveFrame.obfMethodName,
                owningClassName = effectiveFrame.owningClassName,
                origMethodName = effectiveFrame.origMethodName,
                fallbackProto = effectiveFrame.fallbackProto,
            )
            val proto = if (pendingResidualProto != null) {
                currentOverloadIdentity = frameIdentity
                currentOverloadProto = pendingResidualProto
                pendingResidualProto!!
            } else if (frameIdentity == currentOverloadIdentity && currentOverloadProto != null) {
                currentOverloadProto!!
            } else {
                currentOverloadIdentity = frameIdentity
                currentOverloadProto = null
                effectiveFrame.fallbackProto
            }
            val decision = filter.evaluate(effectiveFrame.owningClassName)
            val exactKey = MethodSignatureKey(obfDesc, effectiveFrame.obfMethodName, proto)
            val nameKey = MethodNameKey(obfDesc, effectiveFrame.obfMethodName)

            if (decision == MatchDecision.EXCLUDED) {
                seenExcludedMethodNames.add(effectiveFrame.obfMethodName)
                if (currentHeaderDecision != MatchDecision.EXCLUDED || nameKey in fallbackMatchedMethods) {
                    excludedExactMethods.add(exactKey)
                    excludedFallbackMethods.add(nameKey)
                }
                return
            }

            if (effectiveFrame.obfMethodName in seenExcludedMethodNames) {
                excludedFallbackMethods.add(nameKey)
            }

            val resolved = ResolvedMethodMapping(
                originalClassName = effectiveFrame.owningClassName,
                originalMethodName = effectiveFrame.origMethodName,
                decision = decision,
            )
            exactMatchedMethods[exactKey] = mergeResolved(exactMatchedMethods[exactKey], resolved)

            if (nameKey !in excludedFallbackMethods) {
                val existingFallback = fallbackMatchedMethods[nameKey]
                fallbackMatchedMethods[nameKey] = if (existingFallback == null) {
                    resolved
                } else {
                    mergeResolved(existingFallback, resolved)
                }
            }
        }

        mappingFile.bufferedReader(Charsets.UTF_8).use { reader: BufferedReader ->
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) continue

                val firstChar = line[0]
                if (firstChar == '#') continue

                if (firstChar != ' ' && firstChar != '\t') {
                    flushPendingGroup()
                    pendingGroupKey = null
                    pendingResidualProto = null
                    currentOverloadIdentity = null
                    currentOverloadProto = null
                    seenExcludedMethodNames.clear()
                    synthesizedWrapperKeys.clear()

                    val arrowIdx = line.lastIndexOf(" -> ")
                    if (arrowIdx <= 0 || !line.endsWith(':')) {
                        currentHeaderOrig = null
                        currentObfDesc = null
                        currentHeaderDecision = MatchDecision.EXCLUDED
                        continue
                    }

                    val origClass = line.substring(0, arrowIdx).trim()
                    val obfClass = line.substring(arrowIdx + 4, line.length - 1).trim()
                    if (obfClass.startsWith(REMOVED_CLASS_PREFIX) || obfClass.isEmpty()) {
                        currentHeaderOrig = null
                        currentObfDesc = null
                        currentHeaderDecision = MatchDecision.EXCLUDED
                        continue
                    }

                    val obfDesc = ProfileRulesFilter.classNameToDescriptor(obfClass)
                    currentHeaderOrig = origClass
                    currentObfDesc = obfDesc
                    currentHeaderDecision = filter.evaluate(origClass)

                    if (currentHeaderDecision != MatchDecision.EXCLUDED) {
                        val existing = matchedHeaderClasses[obfDesc]
                        matchedHeaderClasses[obfDesc] = if (existing == null) {
                            MatchedHeaderClass(origClass, currentHeaderDecision)
                        } else {
                            val mergedDecision = maxDecision(existing.decision, currentHeaderDecision)
                            val primaryName = if (mergedDecision == currentHeaderDecision && existing.decision != mergedDecision) {
                                origClass
                            } else {
                                existing.primaryOriginalClassName
                            }
                            MatchedHeaderClass(primaryName, mergedDecision)
                        }
                    }
                    continue
                }

                if (currentObfDesc == null) continue

                val trimmed = line.trimStart()
                if (trimmed.startsWith('#')) {
                    if (pendingGroupFrames.isNotEmpty()) {
                        if (trimmed.contains(RESIDUAL_SIG_MARKER)) {
                            val sig = extractResidualSignature(trimmed)
                            if (sig != null && sig.startsWith('(')) {
                                pendingResidualProto = sig
                            }
                        } else if (trimmed.contains(SYNTHESIZED_MARKER)) {
                            val lastFrame = pendingGroupFrames.last()
                            lastFrame.isSynthesized = true
                            synthesizedWrapperKeys.add(
                                WrapperFrameKey(
                                    obfMethodName = lastFrame.obfMethodName,
                                    rawQualifiedName = lastFrame.rawQualifiedName,
                                    paramsCsv = lastFrame.paramsCsv,
                                ),
                            )
                        }
                    }
                    continue
                }

                val headerOrig = currentHeaderOrig ?: continue
                val frame = parseMethodLine(trimmed, headerOrig) ?: continue
                val groupKey = GroupKey(frame.obfMethodName, frame.rangePrefix)

                if (pendingGroupKey != groupKey || frame.rangePrefix == null || frame.hasTwoOrigLines) {
                    flushPendingGroup()
                    pendingGroupKey = groupKey
                    pendingResidualProto = null
                }
                pendingGroupFrames.add(frame)
            }
            flushPendingGroup()
        }

        val cleanFallback = HashMap<MethodNameKey, ResolvedMethodMapping>(fallbackMatchedMethods.size)
        for ((key, value) in fallbackMatchedMethods) {
            if (value != null && key !in excludedFallbackMethods) {
                cleanFallback[key] = value
            }
        }

        return R8MappingIndex(
            matchedHeaderClasses = matchedHeaderClasses,
            exactMatchedMethods = exactMatchedMethods,
            fallbackMatchedMethods = cleanFallback,
            excludedExactMethods = excludedExactMethods,
            excludedFallbackMethods = excludedFallbackMethods,
        )
    }

    private fun selectEffectiveFrame(
        frames: List<ParsedFrame>,
        synthesizedWrapperKeys: Set<WrapperFrameKey>,
    ): ParsedFrame {
        for (i in frames.indices.reversed()) {
            val frame = frames[i]
            val key = WrapperFrameKey(frame.obfMethodName, frame.rawQualifiedName, frame.paramsCsv)
            if (!frame.isSynthesized && key !in synthesizedWrapperKeys) {
                return frame
            }
        }
        return frames.last()
    }

    private fun mergeResolved(
        existing: ResolvedMethodMapping?,
        incoming: ResolvedMethodMapping,
    ): ResolvedMethodMapping {
        if (existing == null) return incoming
        val bestDecision = maxDecision(existing.decision, incoming.decision)
        return if (bestDecision == incoming.decision && existing.decision != bestDecision) {
            incoming
        } else {
            existing
        }
    }

    private fun maxDecision(a: MatchDecision, b: MatchDecision): MatchDecision = when {
        a == MatchDecision.INCLUDED_STARTUP || b == MatchDecision.INCLUDED_STARTUP -> MatchDecision.INCLUDED_STARTUP
        a == MatchDecision.INCLUDED_DEFAULT || b == MatchDecision.INCLUDED_DEFAULT -> MatchDecision.INCLUDED_DEFAULT
        else -> MatchDecision.EXCLUDED
    }

    internal fun extractResidualSignature(commentLine: String): String? {
        val sigIdx = commentLine.indexOf(SIGNATURE_FIELD)
        if (sigIdx < 0) return null
        val start = sigIdx + SIGNATURE_FIELD.length
        var i = start
        while (i < commentLine.length) {
            val ch = commentLine[i]
            if (ch == '\\') {
                i += 2
                continue
            }
            if (ch == '"') {
                return if (i > start) commentLine.substring(start, i) else null
            }
            i++
        }
        return null
    }

    internal fun parseMethodLine(trimmedLine: String, headerOrigClass: String): ParsedFrame? {
        val arrowIdx = trimmedLine.lastIndexOf(" -> ")
        if (arrowIdx <= 0) return null
        val obfMethodName = trimmedLine.substring(arrowIdx + 4).trim()
        if (obfMethodName.isEmpty()) return null

        val lhs = trimmedLine.substring(0, arrowIdx)
        val openParenIdx = lhs.indexOf('(')
        if (openParenIdx <= 0) return null
        val closeParenIdx = lhs.indexOf(')', openParenIdx + 1)
        if (closeParenIdx <= openParenIdx) return null

        var sigStart = 0
        var rangePrefix: String? = null
        val firstColon = lhs.indexOf(':')
        if (firstColon > 0 && firstColon < openParenIdx) {
            val secondColon = lhs.indexOf(':', firstColon + 1)
            if (secondColon > firstColon && secondColon < openParenIdx &&
                isDigitsOnly(lhs, 0, firstColon) && isDigitsOnly(lhs, firstColon + 1, secondColon)
            ) {
                rangePrefix = lhs.substring(0, secondColon)
                sigStart = secondColon + 1
            }
        }

        val spaceIdx = lhs.indexOf(' ', sigStart)
        if (spaceIdx <= sigStart || spaceIdx >= openParenIdx) return null

        val returnType = lhs.substring(sigStart, spaceIdx).trim()
        val qualifiedName = lhs.substring(spaceIdx + 1, openParenIdx).trim()
        if (qualifiedName.isEmpty()) return null

        val lastDotIdx = qualifiedName.lastIndexOf('.')
        val owningClass: String
        val origMethodName: String
        if (lastDotIdx > 0) {
            val rawOwner = qualifiedName.substring(0, lastDotIdx)
            owningClass = resolveOwnerClassName(rawOwner, headerOrigClass)
            origMethodName = qualifiedName.substring(lastDotIdx + 1)
        } else {
            owningClass = headerOrigClass
            origMethodName = qualifiedName
        }

        val paramsStr = lhs.substring(openParenIdx + 1, closeParenIdx)
        val fallbackProto = buildDexProto(paramsStr, returnType)
        var origColonCount = 0
        for (i in (closeParenIdx + 1) until lhs.length) {
            if (lhs[i] == ':') origColonCount++
        }

        return ParsedFrame(
            rangePrefix = rangePrefix,
            owningClassName = owningClass,
            origMethodName = origMethodName,
            obfMethodName = obfMethodName,
            fallbackProto = fallbackProto,
            hasTwoOrigLines = origColonCount >= 2,
            rawQualifiedName = qualifiedName,
            paramsCsv = paramsStr,
        )
    }

    private fun resolveOwnerClassName(rawOwner: String, headerOrigClass: String): String {
        if (rawOwner.indexOf('.') >= 0) return rawOwner
        val headerSimpleName = headerOrigClass.substringAfterLast('.')
        return if (rawOwner == headerSimpleName) headerOrigClass else rawOwner
    }

    private fun isDigitsOnly(s: String, start: Int, endExclusive: Int): Boolean {
        if (start >= endExclusive) return false
        for (i in start until endExclusive) {
            val c = s[i]
            if (c < '0' || c > '9') return false
        }
        return true
    }

    internal fun buildDexProto(paramsCsv: String, returnType: String): String = buildString {
        append('(')
        if (paramsCsv.isNotBlank()) {
            var start = 0
            val len = paramsCsv.length
            while (start <= len) {
                val comma = paramsCsv.indexOf(',', start)
                val end = if (comma < 0) len else comma
                val param = paramsCsv.substring(start, end).trim()
                if (param.isNotEmpty()) {
                    append(javaTypeToDescriptor(param))
                }
                if (comma < 0) break
                start = comma + 1
            }
        }
        append(')')
        append(javaTypeToDescriptor(returnType))
    }

    internal fun javaTypeToDescriptor(typeName: String): String {
        var dims = 0
        var base = typeName.trim()
        while (base.endsWith("[]")) {
            dims++
            base = base.substring(0, base.length - 2).trim()
        }
        val elem = when (base) {
            "void" -> "V"
            "boolean" -> "Z"
            "byte" -> "B"
            "short" -> "S"
            "char" -> "C"
            "int" -> "I"
            "long" -> "J"
            "float" -> "F"
            "double" -> "D"
            else -> "L${base.replace('.', '/')};"
        }
        return if (dims == 0) elem else "[".repeat(dims) + elem
    }

    private data class GroupKey(
        val obfMethodName: String,
        val rangePrefix: String?,
    )

    private data class OverloadIdentity(
        val obfMethodName: String,
        val owningClassName: String,
        val origMethodName: String,
        val fallbackProto: String,
    )

    private data class WrapperFrameKey(
        val obfMethodName: String,
        val rawQualifiedName: String,
        val paramsCsv: String,
    )

    internal data class ParsedFrame(
        val rangePrefix: String?,
        val owningClassName: String,
        val origMethodName: String,
        val obfMethodName: String,
        val fallbackProto: String,
        val hasTwoOrigLines: Boolean,
        val rawQualifiedName: String,
        val paramsCsv: String,
        var isSynthesized: Boolean = false,
    )
}

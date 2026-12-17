package io.github.darleywey.honoendpoints.analysis

import com.google.gson.JsonArray
import com.google.gson.JsonPrimitive
import com.intellij.lang.ecmascript6.psi.ES6ExportDefaultAssignment
import com.intellij.lang.ecmascript6.psi.ES6ExportSpecifier
import com.intellij.lang.javascript.psi.JSVariable
import com.intellij.lang.javascript.psi.ecma6.TypeScriptTypeAlias
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.util.Key
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.util.CachedValue
import io.github.darleywey.honoendpoints.analysis.HonoPackageResolver.MAX_SOURCE_MAP_BYTES
import io.github.darleywey.honoendpoints.analysis.HonoPackageResolver.isBackendSourceFile
import io.github.darleywey.honoendpoints.analysis.HonoPackageResolver.parseJsonObject
import io.github.darleywey.honoendpoints.analysis.HonoPackageResolver.readBoundedText
import io.github.darleywey.honoendpoints.analysis.HonoPackageResolver.resolveRelativeWithin
import io.github.darleywey.honoendpoints.analysis.HonoPackageResolver.stringField
import io.github.darleywey.honoendpoints.project.HonoProjectModel
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap

internal data class SourceMapPosition(val sourcePath: String, val line: Int, val column: Int)

/** Compact decoded Source Map v3 storing 4-int tuples `[genCol, sourceIdx, origLine, origCol]` per line (`sourceIdx = -1` = unmapped). */
internal class ParsedSourceMap(
    private val sources: List<String>,
    private val prefix: String,
    private val lines: List<IntArray?>,
) {
    fun resolve(targetLine: Int, targetColumn: Int): SourceMapPosition? {
        if (targetLine !in lines.indices || targetColumn < 0) return null
        val row = lines[targetLine] ?: return null
        var bestGenCol = -1
        var bestIdx = -1
        var firstGenCol = Int.MAX_VALUE
        var firstIdx = -1
        var i = 0
        while (i + 3 < row.size) {
            val genCol = row[i]
            val srcIdx = row[i + 1]
            if (srcIdx >= 0 && (firstIdx < 0 || genCol < firstGenCol)) {
                firstGenCol = genCol
                firstIdx = i
            }
            if (genCol <= targetColumn && genCol >= bestGenCol) {
                bestGenCol = genCol
                bestIdx = if (srcIdx >= 0) i else -1
            }
            i += 4
        }
        val chosen = if (bestGenCol >= 0) bestIdx else firstIdx
        if (chosen < 0) return null
        val src = sources.getOrNull(row[chosen + 1])?.takeIf { it.isNotEmpty() } ?: return null
        return SourceMapPosition("$prefix$src", row[chosen + 2], row[chosen + 3])
    }
}

/** Pure-JVM Source Map v3 VLQ decoder and offset/line helpers for declaration source maps (`.d.ts.map`). */
internal object SourceMapLookup {
    private const val TUPLE_SIZE = 4
    private const val MAX_DECODED_LINES = 500_000
    private const val MAX_DECODED_SEGMENTS = 1_000_000
    private val BASE64 = IntArray(128) { -1 }.apply {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
        for ((index, char) in alphabet.withIndex()) this[char.code] = index
    }

    fun offsetToLineColumn(text: CharSequence, offset: Int): Pair<Int, Int> {
        val limit = offset.coerceIn(0, text.length)
        var line = 0
        var lineStart = 0
        var i = 0
        while (i < limit) {
            if (text[i] == '\n') {
                line++
                lineStart = i + 1
            }
            i++
        }
        return line to (limit - lineStart)
    }

    fun lineBounds(text: CharSequence, targetLine: Int): IntRange? {
        if (targetLine < 0) return null
        var line = 0
        var i = 0
        val length = text.length
        while (i < length && line < targetLine) {
            if (text[i] == '\n') line++
            i++
        }
        if (line < targetLine) return null
        var lineEnd = i
        while (lineEnd < length && text[lineEnd] != '\n') lineEnd++
        return i..lineEnd
    }

    fun lineColumnToOffset(text: CharSequence, targetLine: Int, targetColumn: Int): Int {
        val bounds = lineBounds(text, targetLine) ?: return -1
        return offsetWithinBounds(bounds, targetColumn)
    }

    internal fun offsetWithinBounds(bounds: IntRange, targetColumn: Int): Int {
        val col = targetColumn.coerceAtLeast(0)
        val maxOffset = (bounds.last - bounds.first).coerceAtLeast(0)
        return bounds.first + col.coerceAtMost(maxOffset)
    }

    fun parse(mapJson: String): ParsedSourceMap? {
        ProgressManager.checkCanceled()
        val root = parseJsonObject(mapJson) ?: return null
        val mappings = root.stringField("mappings") ?: return null
        val sourcesArray = root.get("sources") as? JsonArray ?: return null
        val sources = sourcesArray.map { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.asString.orEmpty() }
        val sourceRoot = root.stringField("sourceRoot").orEmpty()
        val prefix = if (sourceRoot.isNotEmpty() && !sourceRoot.endsWith("/")) "$sourceRoot/" else sourceRoot

        val lines = mutableListOf<IntArray?>()
        var rowBuf = IntArray(16)
        var rowLen = 0
        val fields = IntArray(5)
        val cursor = IntArray(1)

        var sourceIdx = 0L
        var origLine = 0L
        var origCol = 0L
        var genCol = 0L
        var totalSegments = 0
        var steps = 0
        var i = 0
        val length = mappings.length

        while (i < length) {
            if ((steps++ and 0xFFF) == 0) ProgressManager.checkCanceled()
            when (mappings[i]) {
                ';' -> {
                    if (lines.size >= MAX_DECODED_LINES) return null
                    lines += if (rowLen == 0) null else rowBuf.copyOf(rowLen)
                    rowLen = 0
                    genCol = 0L
                    i++
                }
                ',' -> i++
                else -> {
                    if (++totalSegments > MAX_DECODED_SEGMENTS) return null
                    val count = readSegmentFields(mappings, i, fields, cursor)
                    if (count < 0) return null
                    i = cursor[0]
                    genCol += fields[0]
                    if (!genCol.isNonNegativeInt()) return null
                    val srcOut: Int
                    val lineOut: Int
                    val colOut: Int
                    if (count == 1) {
                        srcOut = -1
                        lineOut = 0
                        colOut = 0
                    } else {
                        sourceIdx += fields[1]
                        origLine += fields[2]
                        origCol += fields[3]
                        if (!sourceIdx.isNonNegativeInt() || !origLine.isNonNegativeInt() || !origCol.isNonNegativeInt()) {
                            return null
                        }
                        srcOut = sourceIdx.toInt()
                        lineOut = origLine.toInt()
                        colOut = origCol.toInt()
                    }
                    if (rowLen + TUPLE_SIZE > rowBuf.size) {
                        rowBuf = rowBuf.copyOf(rowBuf.size * 2)
                    }
                    rowBuf[rowLen++] = genCol.toInt()
                    rowBuf[rowLen++] = srcOut
                    rowBuf[rowLen++] = lineOut
                    rowBuf[rowLen++] = colOut
                }
            }
        }
        if (rowLen > 0) lines += rowBuf.copyOf(rowLen)
        return ParsedSourceMap(sources, prefix, lines)
    }

    fun resolve(mapJson: String, targetLine: Int, targetColumn: Int): SourceMapPosition? =
        parse(mapJson)?.resolve(targetLine, targetColumn)

    private fun Long.isNonNegativeInt(): Boolean = this in 0L..Int.MAX_VALUE

    private fun readSegmentFields(mappings: String, start: Int, fields: IntArray, cursor: IntArray): Int {
        var count = 0
        var i = start
        val length = mappings.length
        while (i < length && mappings[i] != ',' && mappings[i] != ';') {
            if (count == fields.size) return -1
            cursor[0] = i
            fields[count++] = decodeVlq(mappings, cursor) ?: return -1
            i = cursor[0]
        }
        cursor[0] = i
        return if (count == 1 || count == 4 || count == 5) count else -1
    }

    private fun decodeVlq(input: String, cursor: IntArray): Int? {
        var result = 0
        var shift = 0
        var i = cursor[0]
        val length = input.length
        while (i < length) {
            val code = input[i].code
            if (code >= BASE64.size) return null
            val digit = BASE64[code]
            if (digit < 0) return null
            val payload = digit and 31
            if (shift > 30 || (shift == 30 && payload > 3)) return null
            i++
            result = result or (payload shl shift)
            shift += 5
            if ((digit and 32) == 0) {
                cursor[0] = i
                val negative = (result and 1) == 1
                val value = result ushr 1
                return if (negative) -value else value
            }
        }
        return null
    }
}

/** Cached Layer-1 `.d.ts.map` resolution confined strictly within the owning content root or package directory. */
internal object HonoDeclarationSourceMap {
    private const val MAX_TAIL_SCAN_CHARS = 65_536
    private const val MAX_TRAILING_COMMENT_LINES = 16
    private const val MAX_CACHED_SOURCE_MAPS = 64
    private const val SOURCE_MAP_DIRECTIVE = "sourceMappingURL="
    private val INLINE_SOURCE_MAP_LINE = Regex("""//[#@]\s*sourceMappingURL=([^\s]+)\s*$""")
    private val SOURCE_MAP_CACHE_KEY =
        Key.create<CachedValue<ConcurrentHashMap<String, Optional<ParsedSourceMap>>>>("hono.dts.sourceMaps")

    fun resolveViaSourceMap(
        project: Project,
        dtsFile: PsiFile,
        rawVf: VirtualFile,
        anchorOffset: Int,
        exportedName: String?,
        allowVariable: Boolean,
    ): PsiElement? {
        val text = dtsFile.viewProvider.contents
        val rawUrl = extractSourceMappingUrl(text) ?: return null
        val decodedUrl = decodeUriPathPreservingPlus(rawUrl) ?: return null
        val (mapBase, boundary) = resolveBaseAndBoundary(project, rawVf) ?: return null
        val mapVf = resolveRelativeWithin(mapBase, boundary, decodedUrl)?.takeIf { !it.isDirectory } ?: return null
        if (!mapVf.name.lowercase(Locale.ROOT).endsWith(".map")) return null

        val parsed = cachedSourceMap(project, mapVf) ?: return null
        val (line, col) = lineColumnForPsi(dtsFile, text, anchorOffset)
        val mapped = parsed.resolve(line, col) ?: return null
        val decodedSource = decodeUriPathPreservingPlus(mapped.sourcePath) ?: return null
        val mapParent = mapVf.parent ?: return null
        val rawSource = resolveRelativeWithin(mapParent, boundary, decodedSource)?.takeIf { !it.isDirectory } ?: return null
        val fileIndex = ProjectRootManager.getInstance(project).fileIndex
        val sourceVf = rawSource.takeIf { isBackendSourceFile(project, it, fileIndex) }
            ?: rawSource.canonicalFile?.takeIf { isBackendSourceFile(project, it, fileIndex) }
            ?: return null

        val sourceFile = PsiManager.getInstance(project).findFile(sourceVf) ?: return null
        return findDeclarationAtMappedPosition(sourceFile, mapped, exportedName, allowVariable)
    }

    private fun findDeclarationAtMappedPosition(
        sourceFile: PsiFile,
        mapped: SourceMapPosition,
        exportedName: String?,
        allowVariable: Boolean,
    ): PsiElement? {
        val sourceText = sourceFile.viewProvider.contents
        if (sourceText.isEmpty()) return null
        val bounds = lineBoundsForPsi(sourceFile, sourceText, mapped.line) ?: return null
        val targetOffset = SourceMapLookup.offsetWithinBounds(bounds, mapped.column)
            .coerceAtMost(sourceText.length - 1)
        val leaf = sourceFile.findElementAt(targetOffset)
        val matched = leaf?.let { findEnclosingDeclaration(it, exportedName, allowVariable, requireMatchingName = true) }
            ?: leaf?.let { findEnclosingDeclaration(it, exportedName, allowVariable, requireMatchingName = false) }
                ?.takeIf { it.textOffset in bounds }
        if (matched != null) return matched
        val kind = if (allowVariable) SymbolKind.TYPE_OR_VARIABLE else SymbolKind.TYPE
        val byName = HonoModuleSymbolResolver.findExportedInFile(sourceFile, exportedName, kind)
        if (byName.size == 1) return byName.single()
        return byName.firstOrNull { it.textOffset in bounds }
    }

    private fun resolveBaseAndBoundary(project: Project, rawVf: VirtualFile): Pair<VirtualFile, VirtualFile>? {
        val fileIndex = ProjectRootManager.getInstance(project).fileIndex
        val canonicalVf = rawVf.canonicalFile
        if ("/node_modules/" in rawVf.path) {
            if (canonicalVf != null && "/node_modules/" !in canonicalVf.path) {
                val base = canonicalVf.parent ?: return null
                val boundary = fileIndex.getContentRootForFile(canonicalVf, false) ?: return null
                return base to boundary
            }
            // For non-symlinked node_modules declarations, stay inside the enclosing node_modules package directory.
            val base = rawVf.parent ?: return null
            val boundary = HonoPackageResolver.enclosingPackage(base)?.first ?: return null
            return base to boundary
        }
        val rawBoundary = fileIndex.getContentRootForFile(rawVf, false)
        if (rawBoundary != null) {
            val base = rawVf.parent ?: return null
            return base to rawBoundary
        }
        if (canonicalVf != null) {
            val canonicalBoundary = fileIndex.getContentRootForFile(canonicalVf, false) ?: return null
            val base = canonicalVf.parent ?: return null
            return base to canonicalBoundary
        }
        return null
    }

    private fun cachedSourceMap(project: Project, mapVf: VirtualFile): ParsedSourceMap? {
        val cache = HonoProjectModel.cachedMetadataMap(project, SOURCE_MAP_CACHE_KEY)
        cache[mapVf.url]?.let { return it.orElse(null) }
        val text = readBoundedText(mapVf, MAX_SOURCE_MAP_BYTES)
        val parsed = text?.let(SourceMapLookup::parse)
        if (cache.size < MAX_CACHED_SOURCE_MAPS) {
            cache[mapVf.url] = Optional.ofNullable(parsed)
        }
        return parsed
    }

    private fun lineColumnForPsi(file: PsiFile, text: CharSequence, offset: Int): Pair<Int, Int> {
        val docManager = PsiDocumentManager.getInstance(file.project)
        val doc = docManager.getCachedDocument(file)
            ?.takeIf { docManager.isCommitted(it) && it.textLength == text.length }
        if (doc != null) {
            val clamped = offset.coerceIn(0, doc.textLength)
            val line = doc.getLineNumber(clamped)
            return line to (clamped - doc.getLineStartOffset(line))
        }
        return SourceMapLookup.offsetToLineColumn(text, offset)
    }

    private fun lineBoundsForPsi(file: PsiFile, text: CharSequence, targetLine: Int): IntRange? {
        val docManager = PsiDocumentManager.getInstance(file.project)
        val doc = docManager.getCachedDocument(file)
            ?.takeIf { docManager.isCommitted(it) && it.textLength == text.length }
        if (doc != null) {
            if (targetLine !in 0 until doc.lineCount) return null
            return doc.getLineStartOffset(targetLine)..doc.getLineEndOffset(targetLine)
        }
        return SourceMapLookup.lineBounds(text, targetLine)
    }

    private fun findEnclosingDeclaration(
        leaf: PsiElement,
        exportedName: String?,
        allowVariable: Boolean,
        requireMatchingName: Boolean,
    ): PsiElement? {
        fun matchesName(name: String?): Boolean = !requireMatchingName || exportedName == null || name == exportedName
        return generateSequence(leaf) { it.parent }
            .takeWhile { it !is PsiFile }
            .firstOrNull { candidate ->
                when (candidate) {
                    is TypeScriptTypeAlias -> matchesName(candidate.name)
                    is ES6ExportSpecifier -> exportedName != null && (!requireMatchingName || candidate.declaredName == exportedName)
                    is ES6ExportDefaultAssignment -> !requireMatchingName || exportedName == null
                    is JSVariable -> allowVariable && matchesName(candidate.name)
                    else -> false
                }
            }
    }

    /** Scans backwards from the end of [text] without splitting the whole file, skipping trailing blank lines and comments. */
    internal fun extractSourceMappingUrl(text: CharSequence): String? {
        val minIndex = (text.length - MAX_TAIL_SCAN_CHARS).coerceAtLeast(0)
        var end = text.length
        var commentLines = 0
        var inBlockComment = false
        while (end > minIndex && commentLines < MAX_TRAILING_COMMENT_LINES) {
            var lineStart = end - 1
            while (lineStart >= minIndex && text[lineStart] != '\n') lineStart--
            val start = lineStart + 1
            val trimmed = text.subSequence(start, end).toString().trim()
            end = lineStart
            if (trimmed.isEmpty()) continue
            if (inBlockComment) {
                commentLines++
                val openIdx = trimmed.lastIndexOf("/*")
                if (openIdx >= 0) {
                    inBlockComment = false
                    if (openIdx > 0) break
                }
                continue
            }
            parseLineSourceMapUrl(trimmed)?.let { return it }
            parseBlockSourceMapUrl(trimmed)?.let { return it }
            if (trimmed.startsWith("//")) {
                commentLines++
                continue
            }
            if (trimmed.endsWith("*/")) {
                val openIdx = trimmed.lastIndexOf("/*")
                if (commentLines == 0 && openIdx >= 0) {
                    parseBlockSourceMapUrl(trimmed.substring(openIdx))
                        ?.takeIf { !it.any(Char::isWhitespace) }
                        ?.let { return it }
                }
                commentLines++
                if (openIdx < 0) inBlockComment = true else if (openIdx > 0) break
                continue
            }
            if (commentLines == 0) {
                INLINE_SOURCE_MAP_LINE.find(trimmed)?.let { return it.groupValues[1] }
            }
            break
        }
        return null
    }

    private fun parseLineSourceMapUrl(trimmed: String): String? {
        if (trimmed.length < 3 || trimmed[0] != '/' || trimmed[1] != '/' || (trimmed[2] != '#' && trimmed[2] != '@')) {
            return null
        }
        return extractDirectiveValue(trimmed, start = 3, end = trimmed.length)
    }

    private fun parseBlockSourceMapUrl(trimmed: String): String? {
        if (trimmed.length < 5 || !trimmed.endsWith("*/")) return null
        if (trimmed[0] != '/' || trimmed[1] != '*' || (trimmed[2] != '#' && trimmed[2] != '@')) return null
        if (trimmed.indexOf("*/", startIndex = 3) != trimmed.length - 2) return null
        return extractDirectiveValue(trimmed, start = 3, end = trimmed.length - 2)
    }

    private fun extractDirectiveValue(text: String, start: Int, end: Int): String? {
        var i = start
        while (i < end && text[i].isWhitespace() && !isLineTerminator(text[i])) i++
        if (i + SOURCE_MAP_DIRECTIVE.length > end || !text.startsWith(SOURCE_MAP_DIRECTIVE, startIndex = i)) return null
        val valueStart = i + SOURCE_MAP_DIRECTIVE.length
        for (k in valueStart until end) {
            if (isLineTerminator(text[k])) return null
        }
        return text.substring(valueStart, end).trim().takeIf { it.isNotEmpty() }
    }

    private fun isLineTerminator(c: Char): Boolean =
        c == '\r' || c == '\n' || c == '\u0085' || c == '\u2028' || c == '\u2029'

    /** RFC 3986 percent-decoder that strips `?query`/`#fragment`, preserves `+`, and returns `null` on invalid `%XX` or UTF-8. */
    internal fun decodeUriPathPreservingPlus(raw: String): String? {
        val pathOnly = raw.trim().substringBefore('?').substringBefore('#')
        if (pathOnly.isEmpty() || '\u0000' in pathOnly) return null
        if ('%' !in pathOnly) return pathOnly
        val bytes = ByteArrayOutputStream(pathOnly.length)
        var i = 0
        while (i < pathOnly.length) {
            if (pathOnly[i] == '%') {
                if (i + 2 >= pathOnly.length) return null
                val hi = asciiHexDigit(pathOnly[i + 1])
                val lo = asciiHexDigit(pathOnly[i + 2])
                if (hi < 0 || lo < 0) return null
                val decodedByte = (hi shl 4) or lo
                if (decodedByte == 0) return null
                bytes.write(decodedByte)
                i += 3
            } else {
                val runStart = i
                while (i < pathOnly.length && pathOnly[i] != '%') i++
                bytes.write(pathOnly.substring(runStart, i).toByteArray(StandardCharsets.UTF_8))
            }
        }
        return try {
            StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes.toByteArray()))
                .toString()
        } catch (_: CharacterCodingException) {
            null
        }
    }

    private fun asciiHexDigit(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }
}

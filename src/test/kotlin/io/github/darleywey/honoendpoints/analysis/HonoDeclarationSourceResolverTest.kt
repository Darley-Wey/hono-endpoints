package io.github.darleywey.honoendpoints.analysis

import junit.framework.TestCase

class HonoDeclarationSourceResolverTest : TestCase() {
    fun testExtractsSourceMappingUrlFromTrailingCommentsAndBlankLines() {
        assertEquals(
            "index.d.ts.map",
            HonoDeclarationSourceMap.extractSourceMappingUrl(
                "export type AppType = typeof app;\n//# sourceMappingURL=index.d.ts.map\n",
            ),
        )
        assertEquals(
            "../maps/app.d.ts.map",
            HonoDeclarationSourceMap.extractSourceMappingUrl(
                "/*# sourceMappingURL=../maps/app.d.ts.map */\n",
            ),
        )
        assertEquals(
            "after-comment.d.ts.map",
            HonoDeclarationSourceMap.extractSourceMappingUrl(
                "export {};\n//# sourceMappingURL=after-comment.d.ts.map\n// trailing banner\n/* another */\n\n\n\n\n\n\n",
            ),
        )
        assertEquals(
            "multiline-block.d.ts.map",
            HonoDeclarationSourceMap.extractSourceMappingUrl(
                "export {};\n//# sourceMappingURL=multiline-block.d.ts.map\n/*\n * license line\n */\n",
            ),
        )
        assertEquals(
            "inline.d.ts.map",
            HonoDeclarationSourceMap.extractSourceMappingUrl("export {};//# sourceMappingURL=inline.d.ts.map"),
        )
        assertEquals(
            "inline-block.d.ts.map",
            HonoDeclarationSourceMap.extractSourceMappingUrl("export {};/*# sourceMappingURL=inline-block.d.ts.map */"),
        )
        assertNull(
            HonoDeclarationSourceMap.extractSourceMappingUrl(
                "//# sourceMappingURL=ignored.map\nexport const x = 1\n",
            ),
        )
        // Directive nested inside a trailing block comment, or before a code line ending in a closed block comment, is ignored.
        assertNull(
            HonoDeclarationSourceMap.extractSourceMappingUrl(
                "export {};\n/*\n//# sourceMappingURL=fake.d.ts.map\n*/\n",
            ),
        )
        assertNull(
            HonoDeclarationSourceMap.extractSourceMappingUrl(
                "//# sourceMappingURL=old.d.ts.map\nexport const x = 1; /* note */\n",
            ),
        )
        assertNull(
            HonoDeclarationSourceMap.extractSourceMappingUrl(
                "//# sourceMappingURL=old.d.ts.map\n/* a */ export const x = 1; /*\n * tail\n */\n",
            ),
        )
        assertNull(
            HonoDeclarationSourceMap.extractSourceMappingUrl(
                "/*# sourceMappingURL=a.map */ export const x = 1 /* b */",
            ),
        )
        // Guard against quadratic regex backtracking on 65k-space non-matching lines.
        val spaces = " ".repeat(65_000)
        val startNanos = System.nanoTime()
        assertNull(HonoDeclarationSourceMap.extractSourceMappingUrl("/*# sourceMappingURL=${spaces}x"))
        assertNull(HonoDeclarationSourceMap.extractSourceMappingUrl("//# sourceMappingURL=${spaces}\rx"))
        val elapsedMs = (System.nanoTime() - startNanos) / 1_000_000
        assertTrue("extractSourceMappingUrl took ${elapsedMs}ms on long non-matching lines", elapsedMs < 2_000)
    }

    fun testDecodesUriPathsPreservingPlusAndStrippingQueryOrFragment() {
        assertEquals("foo+bar/a b.d.ts.map", HonoDeclarationSourceMap.decodeUriPathPreservingPlus("foo+bar/a%20b.d.ts.map?v=1#top"))
        assertEquals("café.d.ts.map", HonoDeclarationSourceMap.decodeUriPathPreservingPlus("caf%C3%A9.d.ts.map"))
        assertEquals("\uD83D\uDE80/a b.d.ts.map", HonoDeclarationSourceMap.decodeUriPathPreservingPlus("\uD83D\uDE80/a%20b.d.ts.map"))
        assertNull(HonoDeclarationSourceMap.decodeUriPathPreservingPlus("bad%ZZ.map"))
        assertNull(HonoDeclarationSourceMap.decodeUriPathPreservingPlus("bad%2"))
        assertNull(HonoDeclarationSourceMap.decodeUriPathPreservingPlus("bad%\uFF12\uFF10.map"))
        assertNull(HonoDeclarationSourceMap.decodeUriPathPreservingPlus("bad%FF.map"))
        assertNull(HonoDeclarationSourceMap.decodeUriPathPreservingPlus("%C0%AFa.map"))
        assertNull(HonoDeclarationSourceMap.decodeUriPathPreservingPlus("nul%00.map"))
        assertNull(HonoDeclarationSourceMap.decodeUriPathPreservingPlus("?only-query"))
    }

    fun testDecodesVlqDeclarationSourceMapAcrossLines() {
        // Line 0: col 0 -> src 0, line 0, col 0; col 12 -> src 0, line 4, col 12.
        // Line 1: col 0 -> src 1, line 2, col 0 (ACFZ: src +1, line -2, col -12).
        val map = """{"version":3,"sources":["index.ts","other.ts"],"sourceRoot":"../src","mappings":"AAAA,YAIY;ACFZ"}"""
        assertEquals(SourceMapPosition("../src/index.ts", 0, 0), SourceMapLookup.resolve(map, 0, 0))
        assertEquals(SourceMapPosition("../src/index.ts", 4, 12), SourceMapLookup.resolve(map, 0, 12))
        assertEquals(SourceMapPosition("../src/index.ts", 4, 12), SourceMapLookup.resolve(map, 0, 20))
        assertEquals(SourceMapPosition("../src/other.ts", 2, 0), SourceMapLookup.resolve(map, 1, 0))
        assertNull(SourceMapLookup.resolve(map, 2, 0))
        assertNull(SourceMapLookup.resolve("not-json", 0, 0))
    }

    fun testSourceMapHandlesUnmappedSegmentsUnsortedColumnsNullFieldsAndOverflow() {
        // Null sourceRoot must not throw ClassCastException.
        val nullRoot = """{"version":3,"sources":["a.ts"],"sourceRoot":null,"mappings":"AAAA"}"""
        assertEquals(SourceMapPosition("a.ts", 0, 0), SourceMapLookup.resolve(nullRoot, 0, 0))
        assertNull(SourceMapLookup.resolve("""{"sources":null,"mappings":"AAAA"}""", 0, 0))
        assertNull(SourceMapLookup.resolve("""{"sources":["a.ts"],"mappings":[]}""", 0, 0))

        // 1-field unmapped segment at col 5 (K) clears prior mapping at col 0.
        val unmapped = """{"version":3,"sources":["a.ts"],"mappings":"AAAA,K"}"""
        assertEquals(SourceMapPosition("a.ts", 0, 0), SourceMapLookup.resolve(unmapped, 0, 4))
        assertNull(SourceMapLookup.resolve(unmapped, 0, 5))

        // 5-field segment (with name index) is accepted.
        val fiveField = """{"version":3,"sources":["a.ts"],"names":["App"],"mappings":"AAAAA"}"""
        assertEquals(SourceMapPosition("a.ts", 0, 0), SourceMapLookup.resolve(fiveField, 0, 0))

        // Invalid field counts (2, 3, 6) and 7+ continuation-char VLQ overflow return null.
        assertNull(SourceMapLookup.resolve("""{"version":3,"sources":["a.ts"],"mappings":"AA"}""", 0, 0))
        assertNull(SourceMapLookup.resolve("""{"version":3,"sources":["a.ts"],"mappings":"AAA"}""", 0, 0))
        assertNull(SourceMapLookup.resolve("""{"version":3,"sources":["a.ts"],"mappings":"AAAAAA"}""", 0, 0))
        assertNull(SourceMapLookup.resolve("""{"version":3,"sources":["a.ts"],"mappings":"ggggggggA"}""", 0, 0))

        // Negative resulting original line/column is rejected.
        assertNull(SourceMapLookup.resolve("""{"version":3,"sources":["a.ts"],"mappings":"AADA"}""", 0, 0))

        // Unsorted generated columns: col 10 -> line 2 (UAEA), col 2 -> line 0 (RAFA).
        val unsorted = """{"version":3,"sources":["a.ts"],"mappings":"UAEA,RAFA"}"""
        assertEquals(SourceMapPosition("a.ts", 0, 0), SourceMapLookup.resolve(unsorted, 0, 0))
        assertEquals(SourceMapPosition("a.ts", 0, 0), SourceMapLookup.resolve(unsorted, 0, 5))
        assertEquals(SourceMapPosition("a.ts", 2, 0), SourceMapLookup.resolve(unsorted, 0, 12))

        // lineColumnToOffset clamps to EOL (without Int overflow on line >= 1) and returns -1 past EOF.
        val text = "abc\ndef"
        assertEquals(3, SourceMapLookup.lineColumnToOffset(text, 0, 99))
        assertEquals(5, SourceMapLookup.lineColumnToOffset(text, 1, 1))
        assertEquals(7, SourceMapLookup.lineColumnToOffset(text, 1, Int.MAX_VALUE))
        assertEquals(-1, SourceMapLookup.lineColumnToOffset(text, 2, 0))
        assertEquals(-1, SourceMapLookup.lineColumnToOffset(text, -1, 0))
    }

    fun testStripsAtMostOneJsExtensionAndMapsDeclarationSuffixes() {
        assertEquals("foo.cjs" to ".js", HonoPackageResolver.stripSingleJsExtension("foo.cjs.js"))
        assertEquals("foo" to ".mjs", HonoPackageResolver.stripSingleJsExtension("foo.mjs"))
        assertEquals(listOf("foo.d.ts"), HonoPackageResolver.declarationCandidates("foo.d.ts", includeDeclarations = true, preferDeclarations = true))
        val mjsCandidates = HonoPackageResolver.declarationCandidates("foo.mjs", includeDeclarations = true, preferDeclarations = true)
        assertEquals("foo.d.mts", mjsCandidates.first())
    }
}

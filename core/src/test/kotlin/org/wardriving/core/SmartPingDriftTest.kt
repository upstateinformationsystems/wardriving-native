// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.core

import java.io.File
import kotlin.test.Test
import kotlin.test.fail

/**
 * Drift check: the `core` and `ios/shared` copies of SmartPing / SmartBackoff
 * must stay semantically identical. Fails when they diverge beyond the
 * tolerated cosmetic variants catalogued in
 * docs/SMART_PING_DRIFT_INVENTORY.md §2:
 *
 *  (a) the `package` line (org.wardriving.core vs org.wardriving.shared);
 *  (b) `java.lang.Double.isNaN(<expr>)` vs `<expr>.isNaN()`;
 *  (c) `java.lang.Math.min(<a>, <b>)` vs `minOf(<a>, <b>)`;
 *  (d) the `SmartConfig.enabled` doc comment (core: two-line `//` block;
 *      ios/shared: single trailing comment).
 *
 * Nothing else is normalized — in particular no whitespace, blank-line, or
 * other-comment normalization. A new tolerated variant must be added here
 * explicitly and reviewed.
 */
class SmartPingDriftTest {

    private data class Pair(
        val name: String,
        val coreRel: String,
        val sharedRel: String,
    )

    private val pairs = listOf(
        Pair(
            "SmartPing",
            "core/src/main/kotlin/org/wardriving/core/SmartPing.kt",
            "ios/shared/src/commonMain/kotlin/org/wardriving/shared/SmartPing.kt",
        ),
        Pair(
            "SmartBackoff",
            "core/src/main/kotlin/org/wardriving/core/SmartBackoff.kt",
            "ios/shared/src/commonMain/kotlin/org/wardriving/shared/SmartBackoff.kt",
        ),
    )

    @Test
    fun `core and ios shared copies do not drift beyond tolerated variants`() {
        val root = findRepoRoot()
        for (pair in pairs) {
            val coreFile = File(root, pair.coreRel)
            val sharedFile = File(root, pair.sharedRel)
            check(coreFile.isFile) { "core copy not found: ${coreFile.path}" }
            check(sharedFile.isFile) { "ios/shared copy not found: ${sharedFile.path}" }
            val coreNorm = normalize(coreFile.readText())
            val sharedNorm = normalize(sharedFile.readText())
            if (coreNorm != sharedNorm) {
                fail(
                    "Smart-ping drift detected between ${pair.coreRel} and ${pair.sharedRel} " +
                        "(after tolerated-variant normalization; see " +
                        "docs/SMART_PING_DRIFT_INVENTORY.md §2). " +
                        "First differing region:\n" +
                        unifiedDiff(coreNorm, sharedNorm, pair.coreRel, pair.sharedRel)
                )
            }
        }
    }

    /** Drop the package line and apply ONLY the inventory §2 (b)-(d) rewrites. */
    private fun normalize(text: String): String {
        var t = text
        // (a) package line: drop whichever it is.
        t = Regex("(?m)^package [^\n]*\n").replace(t, "")
        // (b) java.lang.Double.isNaN(<expr>) -> <expr>.isNaN() and
        // (c) java.lang.Math.min(<a>, <b>) -> minOf(<a>, <b>).
        // A paren-depth scanner (not a regex) so nested parens in <expr>
        // (e.g. v.toDouble()) and the enclosing `if (...)` don't confuse it.
        t = rewriteStaticCall(t, "java.lang.Double.isNaN") { inner ->
            "$inner.isNaN()"
        }
        t = rewriteStaticCall(t, "java.lang.Math.min") { inner ->
            val parts = splitTopLevelComma(inner)
            check(parts.size == 2) { "Math.min call with ${parts.size} args: $inner" }
            "minOf(${parts[0]}, ${parts[1]})"
        }
        // (d) SmartConfig.enabled comment: core two-line // block, then the
        // ios/shared trailing comment on the field line itself.
        t = Regex(
            """(?m)^[ \t]*// smart ping default ON.*\n[ \t]*// mesh pings[^\n]*\n"""
        ).replace(t, "")
        t = Regex("""(?m)^([ \t]*val enabled: Boolean = true,)[ \t]*//[^\n]*$""")
            .replace(t) { m -> m.groupValues[1] }
        return t
    }

    /** Rewrite every `<prefix>(<inner>)` call in [text] via [render]. */
    private fun rewriteStaticCall(text: String, prefix: String, render: (String) -> String): String {
        val out = StringBuilder()
        var i = 0
        while (i < text.length) {
            val at = text.indexOf(prefix, i)
            if (at < 0) { out.append(text, i, text.length); break }
            val open = at + prefix.length
            require(open < text.length && text[open] == '(') {
                "$prefix not followed by '(' at offset $open"
            }
            var depth = 0
            var j = open
            while (j < text.length) {
                when (text[j]) {
                    '(' -> depth++
                    ')' -> { depth--; if (depth == 0) break }
                }
                j++
            }
            require(depth == 0) { "Unbalanced parens after $prefix" }
            out.append(text, i, at)
            out.append(render(text.substring(open + 1, j)))
            i = j + 1
        }
        return out.toString()
    }

    /** Split [inner] at commas not nested inside parens/brackets. */
    private fun splitTopLevelComma(inner: String): List<String> {
        val parts = mutableListOf<String>()
        var depth = 0
        var start = 0
        for (k in inner.indices) {
            when (inner[k]) {
                '(', '[', '{' -> depth++
                ')', ']', '}' -> depth--
                ',' -> if (depth == 0) {
                    parts.add(inner.substring(start, k).trim())
                    start = k + 1
                }
            }
        }
        parts.add(inner.substring(start).trim())
        return parts
    }

    /**
     * Walk up from the test JVM's working directory until a directory that
     * contains both a `core/...` and an `ios/shared/...` source tree is
     * found (Gradle test workers run with the module dir as cwd, but don't
     * depend on that).
     */
    private fun findRepoRoot(): File {
        var dir: File? = File(System.getProperty("user.dir")).canonicalFile
        while (dir != null) {
            if (File(dir, "core/src/main/kotlin/org/wardriving/core/SmartPing.kt").isFile &&
                File(dir, "ios/shared/src/commonMain/kotlin/org/wardriving/shared/SmartPing.kt").isFile
            ) {
                return dir
            }
            dir = dir.parentFile
        }
        fail("Could not locate wardriving-native repo root from ${System.getProperty("user.dir")}")
    }

    /**
     * Unified diff (3 lines of context) of the FIRST differing region only,
     * computed with a line-level LCS. `a` is the core text, `b` the
     * ios/shared text.
     */
    private fun unifiedDiff(a: String, b: String, aLabel: String, bLabel: String): String {
        val aLines = a.lines()
        val bLines = b.lines()
        // LCS length table.
        val dp = Array(aLines.size + 1) { IntArray(bLines.size + 1) }
        for (i in aLines.size - 1 downTo 0) {
            for (j in bLines.size - 1 downTo 0) {
                dp[i][j] = if (aLines[i] == bLines[j]) dp[i + 1][j + 1] + 1
                           else maxOf(dp[i + 1][j], dp[i][j + 1])
            }
        }
        // Walk the LCS, emitting edits; stop once the first change region
        // (plus trailing context) is complete.
        val out = StringBuilder()
        out.append("--- a/$aLabel\n+++ b/$bLabel\n")
        var i = 0
        var j = 0
        val pendingContext = ArrayDeque<String>()
        var hunkStarted = false
        var contextAfterChange = 0
        fun flushContext() {
            if (hunkStarted) {
                for (line in pendingContext) out.append(" $line\n")
            }
            pendingContext.clear()
        }
        while (i < aLines.size || j < bLines.size) {
            if (i < aLines.size && j < bLines.size && aLines[i] == bLines[j]) {
                if (!hunkStarted) {
                    // Buffer up to 3 leading context lines for the first hunk.
                    if (pendingContext.size < 3) pendingContext.addLast(aLines[i])
                } else if (contextAfterChange < 3) {
                    out.append(" ${aLines[i]}\n")
                    contextAfterChange++
                    if (contextAfterChange == 3) return out.toString()
                }
                i++; j++
            } else if (j < bLines.size && (i >= aLines.size || dp[i][j + 1] >= dp[i + 1][j])) {
                if (!hunkStarted) {
                    hunkStarted = true
                    out.append("@@ -${i - pendingContext.size + 1} +${j - pendingContext.size + 1} @@\n")
                    flushContext()
                }
                contextAfterChange = 0
                out.append("+${bLines[j]}\n")
                j++
            } else if (i < aLines.size) {
                if (!hunkStarted) {
                    hunkStarted = true
                    out.append("@@ -${i - pendingContext.size + 1} +${j - pendingContext.size + 1} @@\n")
                    flushContext()
                }
                contextAfterChange = 0
                out.append("-${aLines[i]}\n")
                i++
            }
        }
        return out.toString()
    }
}

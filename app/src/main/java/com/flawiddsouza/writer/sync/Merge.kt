package com.flawiddsouza.writer.sync

// Three-way merge of a note or category edited on this device and on another at the same time,
// the same rules as Quick Note's Web-UI/src/merge.js. `base` is the row as the server last had it
// before this device changed it, `local` what this device made of it, `server` what the other
// device made of it.
//
// Text is merged line by line with diff3: a line changed on one side only takes that change, a
// line changed the same way on both sides is not a conflict, and a line changed differently on
// both sides is. A conflict is never resolved by guessing: the caller keeps the server version
// and saves the local version as a copy, so nothing typed is lost.
object Merge {
    class TextResult(val text: String, val conflict: Boolean)

    private fun lines(text: String): List<String> = if (text.isEmpty()) emptyList() else text.split("\n")

    fun mergeText(base: String, local: String, server: String): TextResult {
        if (local == server || base == server) {
            return TextResult(local, false)
        }
        if (base == local) {
            return TextResult(server, false)
        }

        val regions = Diff3.merge(lines(local), lines(base), lines(server))
        if (regions.any { it.conflict }) {
            return TextResult(local, true)
        }
        return TextResult(regions.flatMap { it.ok }.joinToString("\n"), false)
    }

    // a value with no lines to merge: the side that changed it wins, this device when both did
    fun <T> mergeValue(base: T, local: T, server: T): T = if (local == base) server else local
}

// A port of node-diff3 3.2.1's diff3Merge with excludeFalseConflicts on, the library Quick Note
// merges with, so both apps merge the same edits the same way.
object Diff3 {
    class Region(val ok: List<String>, val conflict: Boolean)

    private class Candidate(val buffer1index: Int, val buffer2index: Int, val chain: Candidate?)

    private fun lcs(buffer1: List<String>, buffer2: List<String>): Candidate {
        val equivalenceClasses = HashMap<String, MutableList<Int>>()
        for (j in buffer2.indices) {
            equivalenceClasses.getOrPut(buffer2[j]) { mutableListOf() }.add(j)
        }

        val candidates = mutableListOf(Candidate(-1, -1, null))
        for (i in buffer1.indices) {
            val buffer2indices = equivalenceClasses[buffer1[i]] ?: emptyList<Int>()
            var r = 0
            var c = candidates[0]
            for (j in buffer2indices) {
                var s = r
                while (s < candidates.size) {
                    if (candidates[s].buffer2index < j && (s == candidates.size - 1 || candidates[s + 1].buffer2index > j)) {
                        break
                    }
                    s++
                }
                if (s < candidates.size) {
                    val newCandidate = Candidate(i, j, candidates[s])
                    if (r == candidates.size) {
                        candidates.add(c)
                    } else {
                        candidates[r] = c
                    }
                    r = s + 1
                    c = newCandidate
                    if (r == candidates.size) {
                        break
                    }
                }
            }
            if (r == candidates.size) {
                candidates.add(c)
            } else {
                candidates[r] = c
            }
        }
        return candidates[candidates.size - 1]
    }

    private class Hunk(val ab: Char, val oStart: Int, val oLength: Int, val abStart: Int, val abLength: Int)

    // the ranges where buffer2 differs from buffer1: (start1, length1, start2, length2)
    private fun diffIndices(buffer1: List<String>, buffer2: List<String>): List<IntArray> {
        val result = mutableListOf<IntArray>()
        var tail1 = buffer1.size
        var tail2 = buffer2.size
        var candidate: Candidate? = lcs(buffer1, buffer2)
        while (candidate != null) {
            val mismatchLength1 = tail1 - candidate.buffer1index - 1
            val mismatchLength2 = tail2 - candidate.buffer2index - 1
            tail1 = candidate.buffer1index
            tail2 = candidate.buffer2index
            if (mismatchLength1 != 0 || mismatchLength2 != 0) {
                result.add(intArrayOf(tail1 + 1, mismatchLength1, tail2 + 1, mismatchLength2))
            }
            candidate = candidate.chain
        }
        result.reverse()
        return result
    }

    private class MergeRegion(
        val stable: Boolean,
        val content: List<String> = emptyList(),
        val aContent: List<String> = emptyList(),
        val bContent: List<String> = emptyList(),
    )

    private fun mergeRegions(a: List<String>, o: List<String>, b: List<String>): List<MergeRegion> {
        val hunks = ArrayList<Hunk>()
        diffIndices(o, a).forEach { hunks.add(Hunk('a', it[0], it[1], it[2], it[3])) }
        diffIndices(o, b).forEach { hunks.add(Hunk('b', it[0], it[1], it[2], it[3])) }
        hunks.sortBy { it.oStart } // stable, as Array.prototype.sort is

        val results = mutableListOf<MergeRegion>()
        var currOffset = 0
        fun advanceTo(endOffset: Int) {
            if (endOffset > currOffset) {
                results.add(MergeRegion(true, o.subList(currOffset, endOffset)))
                currOffset = endOffset
            }
        }

        var index = 0
        while (index < hunks.size) {
            val hunk = hunks[index++]
            val regionStart = hunk.oStart
            var regionEnd = hunk.oStart + hunk.oLength
            val regionHunks = mutableListOf(hunk)
            advanceTo(regionStart)
            while (index < hunks.size) {
                val nextHunk = hunks[index]
                if (nextHunk.oStart > regionEnd) {
                    break
                }
                regionEnd = maxOf(regionEnd, nextHunk.oStart + nextHunk.oLength)
                regionHunks.add(nextHunk)
                index++
            }

            if (regionHunks.size == 1) {
                if (hunk.abLength > 0) {
                    val buffer = if (hunk.ab == 'a') a else b
                    results.add(MergeRegion(true, buffer.subList(hunk.abStart, hunk.abStart + hunk.abLength)))
                }
            } else {
                // [abStart, abEnd, oStart, oEnd] for each side
                val bounds = mapOf('a' to intArrayOf(a.size, -1, o.size, -1), 'b' to intArrayOf(b.size, -1, o.size, -1))
                for (regionHunk in regionHunks) {
                    val bound = bounds.getValue(regionHunk.ab)
                    bound[0] = minOf(regionHunk.abStart, bound[0])
                    bound[1] = maxOf(regionHunk.abStart + regionHunk.abLength, bound[1])
                    bound[2] = minOf(regionHunk.oStart, bound[2])
                    bound[3] = maxOf(regionHunk.oStart + regionHunk.oLength, bound[3])
                }
                val boundA = bounds.getValue('a')
                val boundB = bounds.getValue('b')
                val aStart = boundA[0] + (regionStart - boundA[2])
                val aEnd = boundA[1] + (regionEnd - boundA[3])
                val bStart = boundB[0] + (regionStart - boundB[2])
                val bEnd = boundB[1] + (regionEnd - boundB[3])
                results.add(MergeRegion(false, aContent = slice(a, aStart, aEnd), bContent = slice(b, bStart, bEnd)))
            }
            currOffset = regionEnd
        }
        advanceTo(o.size)
        return results
    }

    // Array.prototype.slice: clamps to the list and gives nothing for an empty range
    private fun slice(list: List<String>, start: Int, end: Int): List<String> {
        val from = start.coerceIn(0, list.size)
        val to = end.coerceIn(0, list.size)
        return if (to > from) list.subList(from, to) else emptyList()
    }

    fun merge(a: List<String>, o: List<String>, b: List<String>): List<Region> {
        val results = mutableListOf<Region>()
        var okBuffer = mutableListOf<String>()
        fun flushOk() {
            if (okBuffer.isNotEmpty()) {
                results.add(Region(okBuffer, false))
            }
            okBuffer = mutableListOf()
        }

        for (region in mergeRegions(a, o, b)) {
            if (region.stable) {
                okBuffer.addAll(region.content)
            } else if (region.aContent == region.bContent) {
                okBuffer.addAll(region.aContent)
            } else {
                flushOk()
                results.add(Region(emptyList(), true))
            }
        }
        flushOk()
        return results
    }
}

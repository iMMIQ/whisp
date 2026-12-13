// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.testing

import org.junit.Assert.assertTrue

/**
 * Deterministic t=2 (Pairwise) IPOG covering-array generator. Compresses large multi-factor feature
 * spaces into minimal test suites while mathematically guaranteeing that every pair of values from
 * any two factors appears together at least once.
 */
object PairwiseGenerator {
    private data class PairKey(val colA: Int, val valIdxA: Int, val colB: Int, val valIdxB: Int)

    fun generate(domains: List<List<Any?>>): List<List<Any?>> {
        if (domains.isEmpty()) return emptyList()
        require(domains.all { it.isNotEmpty() }) { "Every parameter domain must be non-empty" }
        if (domains.size == 1) return domains[0].map { listOf(it) }

        val order = domains.indices.sortedByDescending { domains[it].size }
        val sortedSizes = order.map { domains[it].size }
        val rows = mutableListOf<IntArray>()

        // Seed with full Cartesian product of the two largest domains.
        for (a in 0 until sortedSizes[0]) {
            for (b in 0 until sortedSizes[1]) {
                val row = IntArray(sortedSizes.size) { -1 }
                row[0] = a
                row[1] = b
                rows += row
            }
        }

        for (col in 2 until sortedSizes.size) {
            val domSize = sortedSizes[col]
            val uncovered = LinkedHashSet<PairKey>()
            for (prev in 0 until col) {
                for (pv in 0 until sortedSizes[prev]) {
                    for (cv in 0 until domSize) {
                        uncovered += PairKey(prev, pv, col, cv)
                    }
                }
            }

            // Horizontal growth: assign value in column `col` for each existing row maximizing
            // newly covered pairs.
            for (row in rows) {
                var bestVal = 0
                var bestGain = -1
                for (cv in 0 until domSize) {
                    var gain = 0
                    for (prev in 0 until col) {
                        val pv = row[prev]
                        if (pv >= 0 && PairKey(prev, pv, col, cv) in uncovered) gain++
                    }
                    if (gain > bestGain) {
                        bestGain = gain
                        bestVal = cv
                    }
                }
                row[col] = bestVal
                for (prev in 0 until col) {
                    val pv = row[prev]
                    if (pv >= 0) uncovered.remove(PairKey(prev, pv, col, bestVal))
                }
            }

            // Vertical growth: cover remaining pairs by filling wildcards (-1) or appending rows.
            while (uncovered.isNotEmpty()) {
                val pair = uncovered.first()
                var placed = false
                for (row in rows) {
                    if (
                        (row[pair.colA] == -1 || row[pair.colA] == pair.valIdxA) &&
                            (row[pair.colB] == -1 || row[pair.colB] == pair.valIdxB)
                    ) {
                        row[pair.colA] = pair.valIdxA
                        row[pair.colB] = pair.valIdxB
                        removeCoveredByRow(row, col, uncovered)
                        placed = true
                        break
                    }
                }
                if (!placed) {
                    val newRow = IntArray(sortedSizes.size) { -1 }
                    newRow[pair.colA] = pair.valIdxA
                    newRow[pair.colB] = pair.valIdxB
                    // Greedily fill earlier columns to cover additional pairs with `col`.
                    for (prev in 0 until col) {
                        if (newRow[prev] != -1) continue
                        var bestPv = 0
                        var bestScore = -1
                        for (pv in 0 until sortedSizes[prev]) {
                            val score =
                                if (PairKey(prev, pv, col, pair.valIdxB) in uncovered) 1 else 0
                            if (score > bestScore) {
                                bestScore = score
                                bestPv = pv
                            }
                        }
                        newRow[prev] = bestPv
                    }
                    rows += newRow
                    removeCoveredByRow(newRow, col, uncovered)
                }
            }
        }

        // Fill any remaining wildcards deterministically and restore original parameter ordering.
        val inverseOrder = IntArray(order.size)
        order.forEachIndexed { sortedIdx, origIdx -> inverseOrder[origIdx] = sortedIdx }
        return rows.mapIndexed { rowIdx, row ->
            List(domains.size) { origCol ->
                val sortedCol = inverseOrder[origCol]
                val rawIdx = row[sortedCol]
                val idx = if (rawIdx >= 0) rawIdx else rowIdx % domains[origCol].size
                domains[origCol][idx]
            }
        }
    }

    fun assertFullPairwiseCoverage(domains: List<List<Any?>>, rows: List<List<Any?>>) {
        for (i in domains.indices) {
            for (j in i + 1 until domains.size) {
                for (vi in domains[i]) {
                    for (vj in domains[j]) {
                        assertTrue(
                            "Missing pairwise combination: col$i=$vi with col$j=$vj",
                            rows.any { it[i] == vi && it[j] == vj },
                        )
                    }
                }
            }
        }
    }

    private fun removeCoveredByRow(row: IntArray, upToCol: Int, uncovered: MutableSet<PairKey>) {
        val cv = row[upToCol]
        if (cv < 0) return
        for (prev in 0 until upToCol) {
            val pv = row[prev]
            if (pv >= 0) uncovered.remove(PairKey(prev, pv, upToCol, cv))
        }
    }
}

// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.testing

import org.junit.Assert.*
import org.junit.Test

class PairwiseGeneratorTest {
    @Test
    fun generatesCompletePairwiseCoveringArrayCompactly() {
        assertTrue(PairwiseGenerator.generate(emptyList()).isEmpty())
        assertEquals(
            listOf(listOf("a"), listOf("b")),
            PairwiseGenerator.generate(listOf(listOf("a", "b"))),
        )

        val domains: List<List<Any?>> =
            listOf(
                listOf(false, true),
                listOf("A", "B", "C"),
                listOf(1, 2, 3, 4),
                listOf(null, "x", "y"),
                listOf(false, true),
                listOf(10, 20, 30),
            )
        val rows = PairwiseGenerator.generate(domains)
        PairwiseGenerator.assertFullPairwiseCoverage(domains, rows)
        // Full Cartesian product is 2*3*4*3*2*3 = 432; pairwise must compress drastically (< 30).
        assertTrue("Expected compact pairwise array (<30 rows), got ${rows.size}", rows.size < 30)
        // Deterministic across invocations.
        assertEquals(rows, PairwiseGenerator.generate(domains))
    }
}

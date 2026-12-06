package infoscry.entity

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RedactionMarkersTest {

    @Test
    fun `each redaction pattern is recognised`() {
        listOf("[MASKAD]", "[maskerad uppgift]", "[REDACTED]", "[Censurerad]", "XXX", "xx", "███", "■■", "****", "NN", "N.N.", "  [MASKAD]  ")
            .forEach { assertTrue(RedactionMarkers.isRedacted(it), it) }
    }

    @Test
    fun `ordinary names are not redactions`() {
        listOf("Maskadsson", "Anna Berg", "X", "Xavier", "**", "NNN", "Nils").forEach { assertFalse(RedactionMarkers.isRedacted(it), it) }
    }
}

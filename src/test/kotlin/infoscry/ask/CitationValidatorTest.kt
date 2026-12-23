package infoscry.ask

import infoscry.domain.CollectionId
import infoscry.domain.ContentUnitId
import infoscry.domain.DocumentId
import infoscry.domain.SourceLocation
import kotlin.test.Test
import kotlin.test.assertEquals

class CitationValidatorTest {
    @Test
    fun investigateRecognizesOnlySuppliedStandaloneSourceIdsInProse() {
        val evidence = Evidence("S1", "c", "d", "u", SourceLocation.TextLines(1, 2), "lines 1-2", "text")
        val supplied = listOf(evidence, evidence.copy(id = "S2"), evidence.copy(id = "S3"))
        val result = CitationValidator().validate("See (S2/S1), S2. AS3 S3ö S99 [S999]", supplied, allowBareIds = true)
        assertEquals(listOf("S2", "S1"), result.valid)
        assertEquals(listOf("S999"), result.invalid)
        assertEquals(emptyList(), CitationValidator().validate("See S1", supplied).valid)
    }

    @Test
    fun unknownIdsAreInvalidAndNeverClickable() {
        val evidence = Evidence("S1", "c", "d", "u", SourceLocation.TextLines(1, 2), "lines 1-2", "text")
        val result = CitationValidator().validate("Claim [S1] and [S999]", listOf(evidence))
        assertEquals(listOf("S1"), result.valid)
        assertEquals(listOf("S999"), result.invalid)
    }
}

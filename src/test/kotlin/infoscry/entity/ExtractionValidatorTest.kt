package infoscry.entity

import java.text.Normalizer
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ExtractionValidatorTest {

    private val text = "Möte med  ANNA BERG i Malmö den 3 mars 1986. Per Ek ringde Anna Berg efteråt."

    private fun mention(name: String, excerpt: String, type: String = "PERSON", place: Int? = null, time: AnswerTime? = null) =
        AnswerMention(type = type, name = name, excerpt = excerpt, place = place, time = time)

    @Test
    fun `excerpt and name match across case, NFD and whitespace`() {
        val nfdName = Normalizer.normalize("Anna Berg", Normalizer.Form.NFD)
        val result = ExtractionValidator.validate(
            ExtractionAnswer(listOf(mention(nfdName, "anna berg i malmö")), emptyList()),
            text,
        )
        assertEquals(1, result.mentions.size)
        assertEquals("anna berg", result.mentions[0].matchKey)
        assertEquals(0, result.dropped)
    }

    @Test
    fun `a name absent from its excerpt is dropped`() {
        val result = ExtractionValidator.validate(ExtractionAnswer(listOf(mention("Per Ek", "anna berg i malmö")), emptyList()), text)
        assertTrue(result.mentions.isEmpty())
        assertEquals(1, result.dropped)
    }

    @Test
    fun `an excerpt absent from the text is dropped`() {
        val result = ExtractionValidator.validate(ExtractionAnswer(listOf(mention("Anna Berg", "Anna Berg i Lund")), emptyList()), text)
        assertTrue(result.mentions.isEmpty())
    }

    @Test
    fun `a relation to an index out of range or to itself is dropped and the rest kept`() {
        val answer = ExtractionAnswer(
            listOf(mention("Per Ek", "Per Ek ringde Anna Berg"), mention("Anna Berg", "Per Ek ringde Anna Berg")),
            listOf(
                AnswerRelation(0, 1, "called", "Per Ek ringde Anna Berg"),
                AnswerRelation(0, 7, "called", "Per Ek ringde Anna Berg"),
                AnswerRelation(1, 1, "called", "Per Ek ringde Anna Berg"),
            ),
        )
        val result = ExtractionValidator.validate(answer, text)
        assertEquals(2, result.mentions.size)
        assertEquals(listOf(0), result.relations.map { it.position })
        assertEquals(2, result.dropped)
    }

    @Test
    fun `a relation whose subject was dropped is dropped`() {
        val answer = ExtractionAnswer(
            listOf(mention("Nobody", "Per Ek ringde"), mention("Anna Berg", "Per Ek ringde Anna Berg")),
            listOf(AnswerRelation(0, 1, "called", "Per Ek ringde Anna Berg")),
        )
        val result = ExtractionValidator.validate(answer, text)
        assertEquals(listOf(1), result.mentions.map { it.position })
        assertTrue(result.relations.isEmpty())
        assertEquals(2, result.dropped)
    }

    @Test
    fun `date from after date to drops the claim`() {
        val bad = AnswerTime("3 mars 1986", dateFrom = "1986-03-04", dateTo = "1986-03-03", precision = "DAY")
        val good = AnswerTime("3 mars 1986", dateFrom = "1986-03-03", dateTo = "1986-03-03", precision = "DAY", clockFrom = "23:20")
        val result = ExtractionValidator.validate(
            ExtractionAnswer(
                listOf(
                    mention("Möte", "Möte med  ANNA BERG", type = "EVENT", time = bad),
                    mention("Möte", "Möte med  ANNA BERG", type = "EVENT", time = good),
                ),
                emptyList(),
            ),
            text,
        )
        assertEquals(listOf(1), result.mentions.map { it.position })
        val time = result.mentions[0].time!!
        assertEquals(LocalDate.of(1986, 3, 3), time.dateFrom)
        assertEquals(TimePrecision.DAY, time.precision)
        assertEquals("23:20", time.clockFrom.toString())
    }

    @Test
    fun `81 mentions keep the first 80`() {
        val many = (0 until 81).map { mention("Anna Berg", "ANNA BERG") }
        val result = ExtractionValidator.validate(ExtractionAnswer(many, emptyList()), text)
        assertEquals(80, result.mentions.size)
        assertEquals(1, result.dropped)
    }

    @Test
    fun `a place that is not a place mention is cleared`() {
        val answer = ExtractionAnswer(
            listOf(mention("Möte", "Möte med", type = "EVENT", place = 1), mention("Per Ek", "Per Ek ringde"), mention("Malmö", "i Malmö", type = "PLACE")),
            emptyList(),
        )
        val result = ExtractionValidator.validate(answer, text)
        assertNull(result.mentions[0].placePosition)
        val pointed = ExtractionValidator.validate(answer.copy(mentions = answer.mentions.mapIndexed { i, m -> if (i == 0) m.copy(place = 2) else m }), text)
        assertEquals(2, pointed.mentions[0].placePosition)
    }

    @Test
    fun `an unknown type is dropped`() {
        val result = ExtractionValidator.validate(ExtractionAnswer(listOf(mention("Anna Berg", "ANNA BERG", type = "ANIMAL")), emptyList()), text)
        assertTrue(result.mentions.isEmpty())
    }

    @Test
    fun `configured type and typed property values are retained only when valid`() {
        val type = OntologyType("VEHICLE", "Vehicles", listOf(OntologyProperty("weight", "NUMBER", "kg", emptyList()), OntologyProperty("color", "CHOICE", null, listOf("red", "blue"))))
        val answer = ExtractionAnswer(listOf(AnswerMention("VEHICLE", "Volvo", excerpt = "Volvo weighs 15 kg, blue", properties = mapOf("weight" to "15", "color" to "red", "unknown" to "x"))), emptyList())
        val valid = ExtractionValidator.validate(answer, "Volvo weighs 15 kg, blue", listOf(type))
        assertEquals("VEHICLE", valid.mentions.single().type.name)
        assertEquals(listOf(ValidPropertyValue("weight", "NUMBER", "kg", "15")), valid.mentions.single().propertyValues)
    }

    @Test
    fun `fabricated values and number values with a mismatched unit are discarded`() {
        val type = OntologyType("VEHICLE", "Vehicles", listOf(OntologyProperty("weight", "NUMBER", "kg"), OntologyProperty("color", "CHOICE", options = listOf("red", "blue"))))
        val mention = AnswerMention("VEHICLE", "Volvo", excerpt = "Volvo weighs 15 lb and is red", properties = mapOf("weight" to "15", "color" to "blue"))
        val result = ExtractionValidator.validate(ExtractionAnswer(listOf(mention)), mention.excerpt, listOf(type))
        assertTrue(result.mentions.single().propertyValues.isEmpty())
    }

    @Test
    fun `numeric property matching respects signs decimals unit boundaries and case`() {
        val type = OntologyType("ITEM", "An item", listOf(OntologyProperty("power", "NUMBER", "mW")))
        fun property(value: String, excerpt: String) = ExtractionValidator.validate(
            ExtractionAnswer(listOf(AnswerMention("ITEM", "X", excerpt = excerpt, properties = mapOf("power" to value)))), excerpt, listOf(type),
        ).mentions.single().propertyValues
        assertTrue(property("15", "X consumed -15 mW").isEmpty())
        assertTrue(property("5", "X consumed 1.5 mW").isEmpty())
        assertTrue(property("15", "X consumed 15 mW/m").isEmpty())
        assertTrue(property("15", "X consumed 15 MW").isEmpty())
        assertEquals("15", property("15", "X consumed 15 mW").single().value)
    }

    @Test
    fun `choice and date values require whole-value boundaries`() {
        val type = OntologyType("ITEM", "An item", listOf(OntologyProperty("color", "CHOICE", options = listOf("red")), OntologyProperty("date", "DATE")))
        val mention = AnswerMention("ITEM", "X", excerpt = "X has a hundred redacted and date 1986-03-030", properties = mapOf("color" to "red", "date" to "1986-03-03"))
        val result = ExtractionValidator.validate(ExtractionAnswer(listOf(mention)), mention.excerpt, listOf(type))
        assertTrue(result.mentions.single().propertyValues.isEmpty())
    }

    @Test
    fun `property units must match the source even if the answer changes excerpt case`() {
        val type = OntologyType("DEVICE", "Devices", listOf(OntologyProperty("power", "NUMBER", "MW")))
        val mention = AnswerMention("DEVICE", "Lamp", excerpt = "Lamp 15 MW", properties = mapOf("power" to "15"))
        val result = ExtractionValidator.validate(ExtractionAnswer(listOf(mention)), "Lamp 15 mW", listOf(type))
        assertTrue(result.mentions.single().propertyValues.isEmpty())
    }

    @Test
    fun `invalid JSON throws ExtractionInvalidException`() {
        assertFailsWith<ExtractionInvalidException> { ExtractionValidator.parse("not json") }
        assertFailsWith<ExtractionInvalidException> { ExtractionValidator.parse("""{"mentions":"x"}""") }
    }

    @Test
    fun `parse reads relation object and fenced answers`() {
        val parsed = ExtractionValidator.parse(
            "```json\n" + """{"mentions":[{"type":"PERSON","name":"A","excerpt":"A"}],"relations":[{"subject":0,"object":0,"label":"x","excerpt":"A"}]}""" + "\n```",
        )
        assertEquals(1, parsed.mentions.size)
        assertEquals(0, parsed.relations[0].obj)
    }

    @Test
    fun `a redacted name keeps the mention with null match key`() {
        val redactedText = "Vittnet [MASKAD] såg en man."
        val result = ExtractionValidator.validate(ExtractionAnswer(listOf(mention("[MASKAD]", "Vittnet [MASKAD] såg")), emptyList()), redactedText)
        assertEquals(1, result.mentions.size)
        assertTrue(result.mentions[0].redacted)
        assertNull(result.mentions[0].matchKey)
    }
}

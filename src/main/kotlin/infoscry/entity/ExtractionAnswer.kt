package infoscry.entity

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** One mention as the model answers it; [place] is the position of a `PLACE` mention in the same answer. */
@Serializable
data class AnswerMention(
    val type: String,
    val name: String,
    val description: String? = null,
    val excerpt: String,
    val time: AnswerTime? = null,
    val place: Int? = null,
    val properties: Map<String, String> = emptyMap(),
)

/** One relation as the model answers it; [subject] and [obj] are positions in the answer's mention list. */
@Serializable
data class AnswerRelation(
    val subject: Int,
    @SerialName("object") val obj: Int,
    val label: String,
    val excerpt: String,
    val time: AnswerTime? = null,
)

@Serializable
data class AnswerTime(
    val text: String,
    val dateFrom: String? = null,
    val dateTo: String? = null,
    val precision: String = "UNKNOWN",
    val clockFrom: String? = null,
    val clockTo: String? = null,
)

@Serializable
data class ExtractionAnswer(val mentions: List<AnswerMention>, val relations: List<AnswerRelation> = emptyList())

/** The answer's JSON Schema: sent as the structured-output format and quoted in the prompt. */
fun answerJsonSchema(types: List<OntologyType> = emptyList()): String {
    val names = (listOf("PERSON", "ORGANIZATION", "PLACE", "EVENT") + types.map { it.name }).distinct().joinToString(",") { "\"$it\"" }
    val schema = ANSWER_JSON_SCHEMA_TEMPLATE.replace("{{TYPE_NAMES}}", names)
    if (types.isEmpty()) return schema.replace("{{PROPERTY_FIELD}}", "")
    val propertyNames = types.flatMap { it.properties }.map { it.name }.distinct().joinToString(",") { "\"$it\"" }
    val propertyField = if (propertyNames.isBlank()) "" else ", \"properties\": {\"type\":\"object\",\"propertyNames\":{\"enum\":[$propertyNames]},\"additionalProperties\":{\"type\":\"string\"}}"
    return schema.replace("{{PROPERTY_FIELD}}", propertyField)
}

val ANSWER_JSON_SCHEMA: String get() = answerJsonSchema()

private const val ANSWER_JSON_SCHEMA_TEMPLATE: String = """{
  "type": "object",
  "additionalProperties": false,
  "required": ["mentions", "relations"],
  "properties": {
    "mentions": {
      "type": "array",
      "items": {
        "type": "object",
        "additionalProperties": false,
        "required": ["type", "name", "excerpt"],
        "properties": {
          "type": {"enum": [{{TYPE_NAMES}}]},
          "name": {"type": "string"},
          "description": {"type": ["string", "null"]},
          "excerpt": {"type": "string"},
          "time": {"${'$'}ref": "#/${'$'}defs/time"},
          "place": {"type": ["integer", "null"]}
          {{PROPERTY_FIELD}}
        }
      }
    },
    "relations": {
      "type": "array",
      "items": {
        "type": "object",
        "additionalProperties": false,
        "required": ["subject", "object", "label", "excerpt"],
        "properties": {
          "subject": {"type": "integer"},
          "object": {"type": "integer"},
          "label": {"type": "string"},
          "excerpt": {"type": "string"},
          "time": {"${'$'}ref": "#/${'$'}defs/time"}
        }
      }
    }
  },
  "${'$'}defs": {
    "time": {
      "type": ["object", "null"],
      "additionalProperties": false,
      "required": ["text"],
      "properties": {
        "text": {"type": "string"},
        "dateFrom": {"type": ["string", "null"], "pattern": "^[0-9]{4}-[0-9]{2}-[0-9]{2}${'$'}"},
        "dateTo": {"type": ["string", "null"], "pattern": "^[0-9]{4}-[0-9]{2}-[0-9]{2}${'$'}"},
        "precision": {"enum": ["DAY", "MONTH", "YEAR", "UNKNOWN"]},
        "clockFrom": {"type": ["string", "null"], "pattern": "^([01][0-9]|2[0-3]):[0-5][0-9]${'$'}"},
        "clockTo": {"type": ["string", "null"], "pattern": "^([01][0-9]|2[0-3]):[0-5][0-9]${'$'}"}
      }
    }
  }
}"""

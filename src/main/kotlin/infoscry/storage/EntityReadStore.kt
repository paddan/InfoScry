package infoscry.storage

import infoscry.domain.CollectionId
import infoscry.domain.SourceLocation
import infoscry.entity.ClaimStatus
import infoscry.entity.EntityConnections
import infoscry.entity.EntityId
import infoscry.entity.EntityLine
import infoscry.entity.ViaEntity
import infoscry.entity.EntityListRow
import infoscry.entity.EntityType
import java.sql.Connection
import java.sql.ResultSet
import kotlinx.serialization.json.Json

/** A row of the entity listing before paging, and the total the listing matches. */
data class EntityRows(val rows: List<EntityListRow>, val total: Int)

/** The raw facts an entity page is built from. */
data class EntityFacts(
    val id: String,
    val type: EntityType,
    val displayName: String,
    val version: Long,
    val mentions: List<EntityLine>,
    val relations: List<EntityLine>,
    val coOccurring: List<Triple<String, String, Int>>,
    val glossaryNames: List<String>,
)

/** Where a lookup by id ended: the entity, an id that no longer names anything, or nothing at all. */
sealed interface EntityLookup {
    data class Found(val facts: EntityFacts) : EntityLookup
    data object Gone : EntityLookup
    data object Unknown : EntityLookup
}

/** Read queries over a collection's extracted people, places and events. Rejected and outdated claims never show. */
class EntityReadStore(private val database: Database) {

    fun list(collectionId: CollectionId, type: EntityType?, name: String?, statuses: Set<ClaimStatus>, offset: Int, limit: Int): EntityRows =
        database.read { connection ->
            val prefix = name?.let { infoscry.glossary.GlossaryRules.key(it) }?.takeIf(String::isNotEmpty)
            val contains = name?.trim()?.takeIf(String::isNotEmpty)
            val where = buildString {
                append("e.collection_id = ? AND m.status = ANY (?)")
                if (type != null) append(" AND e.type = ?")
            }
            val having = if (prefix == null && contains == null) "" else
                " HAVING bool_or(m.match_key LIKE ? ESCAPE '\\' OR e.display_name ILIKE ? ESCAPE '\\' OR m.name ILIKE ? ESCAPE '\\')"
            fun bind(statement: java.sql.PreparedStatement): Int {
                var index = 1
                statement.setString(index++, collectionId.value)
                statement.setArray(index++, connection.createArrayOf("text", statuses.map { it.name }.toTypedArray()))
                if (type != null) statement.setString(index++, type.name)
                if (having.isNotEmpty()) {
                    statement.setString(index++, like(prefix ?: "\u0000") + "%")
                    statement.setString(index++, "%" + like(contains ?: "") + "%")
                    statement.setString(index++, "%" + like(contains ?: "") + "%")
                }
                return index
            }
            val grouped = "SELECT e.id, e.type, e.display_name, count(m.id) AS mentions, count(DISTINCT m.document_id) AS documents, " +
                "sum(CASE WHEN m.status = 'UNREVIEWED' THEN 1 ELSE 0 END) AS to_review " +
                "FROM entities e JOIN entity_mentions m ON m.entity_id = e.id WHERE $where GROUP BY e.id, e.type, e.display_name$having"
            val total = connection.prepareStatement("SELECT count(*) FROM ($grouped) g").use { statement ->
                bind(statement)
                statement.executeQuery().use { rows -> rows.next(); rows.getInt(1) }
            }
            val rows = connection.prepareStatement("$grouped ORDER BY mentions DESC, e.display_name, e.id LIMIT ? OFFSET ?").use { statement ->
                val index = bind(statement)
                statement.setInt(index, limit)
                statement.setInt(index + 1, offset)
                statement.executeQuery().use { rows ->
                    buildList {
                        while (rows.next()) add(
                            EntityListRow(rows.getString(1), EntityType.valueOf(rows.getString(2)), rows.getString(3), rows.getInt(4), rows.getInt(5), rows.getInt(6)),
                        )
                    }
                }
            }
            EntityRows(rows, total)
        }

    fun lookup(collectionId: CollectionId, id: EntityId, statuses: Set<ClaimStatus>): EntityLookup = database.read { connection ->
        val resolved = resolve(connection, collectionId, id.value) ?: return@read EntityLookup.Unknown
        val entity = resolved.getOrNull() ?: return@read EntityLookup.Gone
        val row = connection.prepareStatement("SELECT type, display_name, version FROM entities WHERE id = ?").use { statement ->
            statement.setString(1, entity)
            statement.executeQuery().use { rows -> if (rows.next()) Triple(EntityType.valueOf(rows.getString(1)), rows.getString(2), rows.getLong(3)) else null }
        } ?: return@read EntityLookup.Gone
        val visible = connection.createArrayOf("text", statuses.map { it.name }.toTypedArray())
        val mentions = connection.prepareStatement(
            "SELECT ${lineColumns("m")}, m.properties, m.name AS other_name, NULL AS label, NULL AS other_entity, m.time_text, m.date_from, m.date_to, m.clock_from " +
                "FROM entity_mentions m ${lineJoins("m")} WHERE m.entity_id = ? AND m.status = ANY (?) ORDER BY d.original_filename, m.unit_id, m.position",
        ).use { statement ->
            statement.setString(1, entity)
            statement.setArray(2, visible)
            statement.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.toLine("MENTION")) } }
        }
        val relations = connection.prepareStatement(
            "SELECT ${lineColumns("r")}, CASE WHEN s.entity_id = ? THEN o.name ELSE s.name END AS other_name, r.label, " +
                "CASE WHEN s.entity_id = ? THEN o.entity_id ELSE s.entity_id END AS other_entity, " +
                "coalesce(r.time_text, CASE WHEN s.entity_id = ? THEN o.time_text ELSE s.time_text END) AS time_text, " +
                "coalesce(r.date_from, CASE WHEN s.entity_id = ? THEN o.date_from ELSE s.date_from END) AS date_from, " +
                "coalesce(r.date_to, CASE WHEN s.entity_id = ? THEN o.date_to ELSE s.date_to END) AS date_to, " +
                "coalesce(r.clock_from, CASE WHEN s.entity_id = ? THEN o.clock_from ELSE s.clock_from END) AS clock_from " +
                "FROM entity_relations r JOIN entity_mentions s ON s.id = r.subject_mention_id JOIN entity_mentions o ON o.id = r.object_mention_id " +
                "${lineJoins("r")} WHERE (s.entity_id = ? OR o.entity_id = ?) AND r.status = ANY (?)",
        ).use { statement ->
            (1..8).forEach { statement.setString(it, entity) }
            statement.setArray(9, visible)
            statement.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.toLine("RELATION")) } }
        }
        val coOccurring = connection.prepareStatement(
            "SELECT m2.entity_id, e.display_name, count(DISTINCT m2.unit_id) AS units FROM entity_mentions m1 " +
                "JOIN entity_mentions m2 ON m2.unit_id = m1.unit_id AND m2.text_sha256 = m1.text_sha256 AND m2.entity_id <> m1.entity_id " +
                "JOIN entities e ON e.id = m2.entity_id WHERE m1.entity_id = ? AND m1.status = ANY (?) AND m2.status = ANY (?) " +
                "GROUP BY m2.entity_id, e.display_name ORDER BY units DESC, e.display_name LIMIT 20",
        ).use { statement ->
            statement.setString(1, entity)
            statement.setArray(2, visible)
            statement.setArray(3, visible)
            statement.executeQuery().use { rows -> buildList { while (rows.next()) add(Triple(rows.getString(1), rows.getString(2), rows.getInt(3))) } }
        }
        val glossary = connection.prepareStatement(
            "SELECT DISTINCT t2.text FROM collection_glossary_terms t JOIN collection_glossary_terms t2 ON t2.group_id = t.group_id " +
                "WHERE t.collection_id = ? AND t.match_key IN (SELECT match_key FROM entity_mentions WHERE entity_id = ? AND match_key IS NOT NULL)",
        ).use { statement ->
            statement.setString(1, collectionId.value)
            statement.setString(2, entity)
            statement.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } }
        }
        EntityLookup.Found(EntityFacts(entity, row.first, row.second, row.third, mentions, relations, coOccurring, glossary))
    }

    /** The units [first] and [second] share, the relations between them, and up to five entities linking both. */
    fun connections(collectionId: CollectionId, first: EntityId, second: EntityId, statuses: Set<ClaimStatus>): EntityConnections? =
        database.read { connection ->
            val a = resolve(connection, collectionId, first.value)?.getOrNull() ?: return@read null
            val b = resolve(connection, collectionId, second.value)?.getOrNull() ?: return@read null
            val visible = connection.createArrayOf("text", statuses.map { it.name }.toTypedArray())
            val shared = connection.prepareStatement(
                "SELECT ${lineColumns("m1")}, m1.properties, m1.name AS other_name, NULL AS label, m2.entity_id AS other_entity, m1.time_text, m1.date_from, " +
                    "m1.date_to, m1.clock_from FROM entity_mentions m1 JOIN entity_mentions m2 ON m2.unit_id = m1.unit_id " +
                    "AND m2.text_sha256 = m1.text_sha256 ${lineJoins("m1")} WHERE m1.entity_id = ? AND m2.entity_id = ? " +
                    "AND m1.status = ANY (?) AND m2.status = ANY (?) ORDER BY m1.unit_id, m1.position LIMIT 20",
            ).use { statement ->
                statement.setString(1, a)
                statement.setString(2, b)
                statement.setArray(3, visible)
                statement.setArray(4, visible)
                statement.executeQuery().use { rows ->
                    val seen = HashSet<String>()
                    buildList { while (rows.next()) rows.toLine("MENTION").takeIf { seen.add(it.unitId) }?.let(::add) }
                }
            }
            val relations = connection.prepareStatement(
                "SELECT ${lineColumns("r")}, o.name AS other_name, r.label, o.entity_id AS other_entity, r.time_text, r.date_from, r.date_to, r.clock_from " +
                    "FROM entity_relations r JOIN entity_mentions s ON s.id = r.subject_mention_id JOIN entity_mentions o ON o.id = r.object_mention_id " +
                    "${lineJoins("r")} WHERE ((s.entity_id = ? AND o.entity_id = ?) OR (s.entity_id = ? AND o.entity_id = ?)) AND r.status = ANY (?) LIMIT 20",
            ).use { statement ->
                statement.setString(1, a)
                statement.setString(2, b)
                statement.setString(3, b)
                statement.setString(4, a)
                statement.setArray(5, visible)
                statement.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.toLine("RELATION")) } }
            }
            val via = connection.prepareStatement(
                "SELECT e.id, e.display_name FROM entities e WHERE e.id IN (${neighbours()}) AND e.id IN (${neighbours()}) " +
                    "AND e.id NOT IN (?, ?) ORDER BY e.display_name, e.id LIMIT 5",
            ).use { statement ->
                var index = bindNeighbours(statement, 1, a, visible)
                index = bindNeighbours(statement, index, b, visible)
                statement.setString(index, a)
                statement.setString(index + 1, b)
                statement.executeQuery().use { rows -> buildList { while (rows.next()) add(ViaEntity(rows.getString(1), rows.getString(2))) } }
            }
            EntityConnections(a, b, shared, relations, via)
        }

    /** Entities sharing a unit or a relation with one entity: binds the entity id and visible statuses, see [bindNeighbours]. */
    private fun neighbours() =
        "SELECT m2.entity_id FROM entity_mentions m1 JOIN entity_mentions m2 ON m2.unit_id = m1.unit_id AND m2.text_sha256 = m1.text_sha256 " +
            "WHERE m1.entity_id = ? AND m1.status = ANY (?) AND m2.status = ANY (?) " +
            "UNION SELECT CASE WHEN s.entity_id = ? THEN o.entity_id ELSE s.entity_id END FROM entity_relations r " +
            "JOIN entity_mentions s ON s.id = r.subject_mention_id JOIN entity_mentions o ON o.id = r.object_mention_id " +
            "WHERE (s.entity_id = ? OR o.entity_id = ?) AND r.status = ANY (?)"

    private fun bindNeighbours(statement: java.sql.PreparedStatement, start: Int, entity: String, visible: java.sql.Array): Int {
        statement.setString(start, entity)
        statement.setArray(start + 1, visible)
        statement.setArray(start + 2, visible)
        statement.setString(start + 3, entity)
        statement.setString(start + 4, entity)
        statement.setString(start + 5, entity)
        statement.setArray(start + 6, visible)
        return start + 7
    }

    /** Outdated claims and the new unreviewed claims of their unit, for the review list. */
    fun outdated(collectionId: CollectionId): List<Pair<EntityLine, List<EntityLine>>> = database.read { connection ->
        val old = connection.prepareStatement(
            "SELECT ${lineColumns("m")}, m.properties, m.name AS other_name, NULL AS label, m.entity_id AS other_entity, m.time_text, m.date_from, m.date_to, m.clock_from " +
                "FROM entity_mentions m ${lineJoins("m")} WHERE m.collection_id = ? AND m.status = 'OUTDATED' ORDER BY d.original_filename, m.unit_id LIMIT 500",
        ).use { statement ->
            statement.setString(1, collectionId.value)
            statement.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.toLine("MENTION")) } }
        }
        old.map { line ->
            val fresh = connection.prepareStatement(
                "SELECT ${lineColumns("m")}, m.properties, m.name AS other_name, NULL AS label, m.entity_id AS other_entity, m.time_text, m.date_from, m.date_to, m.clock_from " +
                    "FROM entity_mentions m ${lineJoins("m")} WHERE m.unit_id = ? AND m.status = 'UNREVIEWED' ORDER BY m.position",
            ).use { statement ->
                statement.setString(1, line.unitId)
                statement.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.toLine("MENTION")) } }
            }
            line to fresh
        }
    }

    /** Pending identity proposals with both names and the key they share. */
    fun pendingProposals(collectionId: CollectionId): List<ProposalRow> = database.read { connection ->
        connection.prepareStatement(
            "SELECT p.entity_a, p.entity_b, p.version, ea.display_name, eb.display_name, ea.type, " +
                "(SELECT match_key FROM entity_mentions WHERE entity_id = p.entity_a AND match_key IS NOT NULL LIMIT 1), " +
                "(SELECT count(DISTINCT document_id) FROM entity_mentions WHERE entity_id = p.entity_a), " +
                "(SELECT count(DISTINCT document_id) FROM entity_mentions WHERE entity_id = p.entity_b) " +
                "FROM entity_identity_proposals p JOIN entities ea ON ea.id = p.entity_a JOIN entities eb ON eb.id = p.entity_b " +
                "WHERE p.collection_id = ? AND p.status = 'PROPOSED' ORDER BY ea.display_name, p.created_at LIMIT 1000",
        ).use { statement ->
            statement.setString(1, collectionId.value)
            statement.executeQuery().use { rows ->
                buildList {
                    while (rows.next()) add(
                        ProposalRow(
                            rows.getString(1), rows.getString(2), rows.getLong(3), rows.getString(4), rows.getString(5),
                            EntityType.valueOf(rows.getString(6)), rows.getString(7) ?: "", rows.getInt(8), rows.getInt(9),
                        ),
                    )
                }
            }
        }
    }

    /** The id [id] stands for now: itself, the entity it was merged into, or null (Result of null) when it is gone. */
    private fun resolve(connection: Connection, collectionId: CollectionId, id: String): Result<String?>? {
        var current = id
        repeat(MAX_HOPS) {
            val exists = connection.prepareStatement("SELECT 1 FROM entities WHERE id = ? AND collection_id = ?").use { statement ->
                statement.setString(1, current)
                statement.setString(2, collectionId.value)
                statement.executeQuery().use { it.next() }
            }
            if (exists) return Result.success(current)
            val redirect = connection.prepareStatement("SELECT to_id FROM entity_redirects WHERE from_id = ? AND collection_id = ?").use { statement ->
                statement.setString(1, current)
                statement.setString(2, collectionId.value)
                statement.executeQuery().use { rows -> if (rows.next()) Result.success(rows.getString(1)) else null }
            } ?: return if (current == id) null else Result.success(null)
            current = redirect.getOrNull() ?: return Result.success(null)
        }
        return Result.success(null)
    }

    private fun lineColumns(alias: String) =
        "$alias.id AS claim_id, $alias.version, $alias.document_id, coalesce(d.title, d.original_filename) AS document_title, $alias.unit_id, " +
            "cu.locator AS locator, $alias.excerpt, $alias.status, " +
            "(cu.id IS NULL OR encode(sha256(convert_to(cu.extracted_text, 'UTF8')), 'hex') <> $alias.text_sha256) AS changed, " +
            "(SELECT p.revision_id FROM page_text_revisions p JOIN document_revisions dr ON dr.id = p.revision_id " +
            "WHERE p.unit_id = $alias.unit_id AND dr.document_id = $alias.document_id " +
            "AND encode(sha256(convert_to(p.extracted_text, 'UTF8')), 'hex') = $alias.text_sha256 ORDER BY dr.insert_order DESC LIMIT 1) AS revision_id"

    private fun lineJoins(alias: String) =
        "JOIN documents d ON d.id = $alias.document_id LEFT JOIN content_units cu ON cu.id = $alias.unit_id"

    private fun ResultSet.toLine(kind: String): EntityLine {
        val changed = getBoolean("changed")
        return EntityLine(
            kind = kind,
            properties = if (kind == "MENTION") LOCATOR_JSON.decodeFromString(getString("properties")) else emptyList(),
            claimId = getString("claim_id"),
            version = getLong("version"),
            documentId = getString("document_id"),
            documentTitle = getString("document_title"),
            unitId = getString("unit_id"),
            locatorLabel = getString("locator")?.let { json -> runCatching { LOCATOR_JSON.decodeFromString(SourceLocation.serializer(), json).describe() }.getOrNull() } ?: "unit",
            excerpt = getString("excerpt"),
            status = ClaimStatus.valueOf(getString("status")),
            textChanged = changed,
            revisionId = if (changed) getString("revision_id") else null,
            label = getString("label"),
            otherEntityId = getString("other_entity"),
            otherName = getString("other_name"),
            timeText = getString("time_text"),
            dateFrom = getString("date_from"),
            dateTo = getString("date_to"),
            clockFrom = getString("clock_from"),
        )
    }

    private fun like(value: String) = value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")

    private companion object {
        const val MAX_HOPS = 10
        val LOCATOR_JSON = Json { ignoreUnknownKeys = true }
    }
}

data class ProposalRow(
    val entityA: String,
    val entityB: String,
    val version: Long,
    val nameA: String,
    val nameB: String,
    val type: EntityType,
    val matchKey: String,
    val documentsA: Int,
    val documentsB: Int,
)

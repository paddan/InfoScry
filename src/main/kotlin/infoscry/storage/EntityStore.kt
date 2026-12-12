package infoscry.storage

import infoscry.domain.CollectionId
import infoscry.domain.ContentUnitId
import infoscry.domain.DocumentId
import infoscry.entity.EntityType
import infoscry.entity.ClaimTime
import infoscry.entity.ValidMention
import infoscry.entity.ValidatedAnswer
import infoscry.entity.OntologyType
import infoscry.entity.validateOntology
import infoscry.entity.canonicalOntology
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.sql.Connection
import java.sql.PreparedStatement
import java.util.UUID
import kotlinx.serialization.json.Json

/** The unit text an extraction read: its collection, document, unit, text hash and schema version. */
data class UnitKey(
    val collectionId: CollectionId,
    val documentId: DocumentId,
    val unitId: ContentUnitId,
    val textSha256: String,
    val schemaVersion: String,
)

data class StoredExtraction(val outcome: String, val failureCount: Int, val answerJson: String?, val profileId: String?, val ontology: List<OntologyType>)

data class CommitResult(val mentions: Int, val relations: Int, val proposals: Int)

/** The extraction an import or rescan was approved with. */
data class EntityFollowup(val profileId: String, val approvedUnits: Int)

/** The collection's entity settings and the collection version they were read at. */
data class EntitySettings(val defaultProfileId: String?, val version: Long)

data class EntityOntologySettings(val version: Long, val types: List<OntologyType>)

/**
 * The extracted claims of a collection: raw answers per unit text, mentions, relations, entities and identity
 * proposals.
 *
 * [commitUnit] is the only way claims enter, one unit per transaction. Ids are name-based (UUID v5) over the
 * unit, its text hash, the schema version and the claim's position in the answer, so committing the same
 * answer again changes nothing. Claims from another text of the same unit are replaced when unreviewed and
 * kept as `OUTDATED` when someone reviewed them: a reviewer's decision is never deleted by a re-extraction.
 */
class EntityStore(private val database: Database) {

    fun extraction(key: UnitKey): StoredExtraction? = database.read { connection ->
        connection.prepareStatement(
            "SELECT outcome, failure_count, answer_json, profile_id, ontology FROM entity_extractions " +
                "WHERE unit_id = ? AND text_sha256 = ? AND schema_version = ?",
        ).use { statement ->
            statement.bindKey(key)
            statement.executeQuery().use { rows ->
                if (rows.next()) StoredExtraction(rows.getString(1), rows.getInt(2), rows.getString(3), rows.getString(4), Json.decodeFromString(rows.getString(5))) else null
            }
        }
    }

    /** The last successful reading of exactly this text, including readings made before an ontology edit. */
    fun lastDoneVersion(key: UnitKey): String? = database.read { connection ->
        connection.prepareStatement(
            "SELECT schema_version FROM entity_extractions WHERE unit_id = ? AND text_sha256 = ? AND outcome = 'DONE' " +
                "ORDER BY updated_at DESC, schema_version LIMIT 1",
        ).use { statement ->
            statement.setString(1, key.unitId.value)
            statement.setString(2, key.textSha256)
            statement.executeQuery().use { rows -> if (rows.next()) rows.getString(1) else null }
        }
    }

    fun attemptedUnits(jobId: String): Map<String, Boolean> = database.read { connection ->
        connection.prepareStatement("SELECT unit_id, succeeded FROM entity_job_units WHERE job_id = ?").use { statement ->
            statement.setString(1, jobId)
            statement.executeQuery().use { rows -> buildMap { while (rows.next()) put(rows.getString(1), rows.getBoolean(2)) } }
        }
    }

    private fun recordAttempt(connection: Connection, key: UnitKey, jobId: String?, succeeded: Boolean) {
        if (jobId == null) return
        connection.prepareStatement(
            "INSERT INTO entity_job_units (job_id, unit_id, succeeded) VALUES (?, ?, ?) ON CONFLICT DO NOTHING",
        ).use { statement ->
            statement.setString(1, jobId)
            statement.setString(2, key.unitId.value)
            statement.setBoolean(3, succeeded)
            statement.executeUpdate()
        }
    }

    /** Records one failed attempt at [key]; a `DONE` extraction of the same text is never overwritten. */
    fun recordFailure(key: UnitKey, profileId: String, model: String, code: String, jobId: String? = null) {
        database.transaction { connection ->
            val now = Instants.now()
            recordAttempt(connection, key, jobId, succeeded = false)
            connection.prepareStatement(
                "INSERT INTO entity_extractions (collection_id, document_id, unit_id, text_sha256, schema_version, profile_id, " +
                    "model, outcome, error_code, answer_json, failure_count, created_at, updated_at) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, 'FAILED', ?, NULL, 1, ?, ?) " +
                    "ON CONFLICT (unit_id, text_sha256, schema_version) DO UPDATE SET " +
                    "failure_count = entity_extractions.failure_count + 1, error_code = EXCLUDED.error_code, " +
                    "profile_id = EXCLUDED.profile_id, model = EXCLUDED.model, updated_at = EXCLUDED.updated_at " +
                    "WHERE entity_extractions.outcome = 'FAILED'",
            ).use { statement ->
                statement.setString(1, key.collectionId.value)
                statement.setString(2, key.documentId.value)
                statement.setString(3, key.unitId.value)
                statement.setString(4, key.textSha256)
                statement.setString(5, key.schemaVersion)
                statement.setString(6, profileId)
                statement.setString(7, model)
                statement.setString(8, code)
                statement.setString(9, now)
                statement.setString(10, now)
                statement.executeUpdate()
            }
        }
    }

    /** Stores [answer] as the claims of [key]'s unit text, in one transaction; repeating it changes nothing. */
    fun commitUnit(
        key: UnitKey,
        profileId: String,
        model: String,
        answerJson: String,
        answer: ValidatedAnswer,
        ontology: List<OntologyType> = emptyList(),
        jobId: String? = null,
    ): CommitResult =
        database.transaction { connection ->
            val now = Instants.now()
            recordAttempt(connection, key, jobId, succeeded = true)
            upsertDone(connection, key, profileId, model, answerJson, ontology, now)
            val answerSha = sha256(answerJson)
            val mentionIds = answer.mentions.associate { it.position to claimId(key, answerSha, "m", it.position) }
            val relationIds = answer.relations.map { claimId(key, answerSha, "r", it.position) }
            val touched = retire(connection, key.unitId, key.textSha256 to key.schemaVersion, mentionIds.values.toSet() + relationIds)

            var proposals = 0
            var mentionCount = 0
            for (mention in answer.mentions) {
                val existing = existingMention(connection, mentionIds.getValue(mention.position))
                if (existing != null) {
                    mentionCount++
                    continue
                }
                val (entityId, created) = entityFor(connection, key, mention, mentionIds.getValue(mention.position), now)
                insertMention(connection, key, mention, mentionIds.getValue(mention.position), mention.placePosition?.let(mentionIds::get), entityId, now)
                mentionCount++
                if (created && mention.matchKey != null) proposals += propose(connection, key.collectionId, entityId, mention, now)
            }
            var relationCount = 0
            for (relation in answer.relations) {
                val subject = mentionIds[relation.subject] ?: continue
                val obj = mentionIds[relation.obj] ?: continue
                insertRelation(connection, key, claimId(key, answerSha, "r", relation.position), relation.position, subject, obj, relation.label, relation.excerpt, relation.time, now)
                relationCount++
            }
            removeOrphans(connection, key.collectionId, touched)
            CommitResult(mentionCount, relationCount, proposals)
        }

    /** A unit that no longer exists: its unreviewed claims go, its reviewed ones become `OUTDATED`. */
    fun retireUnit(collectionId: CollectionId, unitId: ContentUnitId) {
        database.transaction { connection ->
            val touched = retire(connection, unitId, keep = null, keepIds = emptySet())
            removeOrphans(connection, collectionId, touched)
        }
    }

    /** The text hashes the unit's current (not outdated) claims were made from. */
    fun claimHashes(unitId: ContentUnitId): Set<String> = database.read { connection ->
        connection.prepareStatement(
            "SELECT text_sha256 FROM entity_mentions WHERE unit_id = ? AND status <> 'OUTDATED' " +
                "UNION SELECT text_sha256 FROM entity_relations WHERE unit_id = ? AND status <> 'OUTDATED'",
        ).use { statement ->
            statement.setString(1, unitId.value)
            statement.setString(2, unitId.value)
            statement.executeQuery().use { rows -> buildSet { while (rows.next()) add(rows.getString(1)) } }
        }
    }

    /** The units of [documentId] that have any claim, in any state. */
    fun unitsWithClaims(documentId: DocumentId): Set<ContentUnitId> = database.read { connection ->
        connection.prepareStatement(
            "SELECT unit_id FROM entity_mentions WHERE document_id = ? UNION SELECT unit_id FROM entity_relations WHERE document_id = ?",
        ).use { statement ->
            statement.setString(1, documentId.value)
            statement.setString(2, documentId.value)
            statement.executeQuery().use { rows -> buildSet { while (rows.next()) add(ContentUnitId(rows.getString(1))) } }
        }
    }

    /** Whether any unit of [collectionId] has a finished extraction. */
    /**
     * Records the extraction an import or rescan start dialog approved, keyed by that work ([ownerId]: the import
     * job or rescan operation). Recording it again changes nothing: the first approval stands.
     */
    fun recordFollowup(ownerId: String, collectionId: CollectionId, profileId: String, approvedUnits: Int) {
        require(approvedUnits > 0) { "an extraction approves at least one unit" }
        database.transaction { connection ->
            connection.prepareStatement(
                "INSERT INTO entity_followups (owner_id, collection_id, profile_id, approved_units, created_at) VALUES (?, ?, ?, ?, ?) " +
                    "ON CONFLICT (owner_id) DO NOTHING",
            ).use { statement ->
                statement.setString(1, ownerId)
                statement.setString(2, collectionId.value)
                statement.setString(3, profileId)
                statement.setInt(4, approvedUnits)
                statement.setString(5, Instants.now())
                statement.executeUpdate()
            }
        }
    }

    fun followup(ownerId: String): EntityFollowup? = database.read { connection ->
        connection.prepareStatement("SELECT profile_id, approved_units FROM entity_followups WHERE owner_id = ?").use { statement ->
            statement.setString(1, ownerId)
            statement.executeQuery().use { rows -> if (rows.next()) EntityFollowup(rows.getString(1), rows.getInt(2)) else null }
        }
    }

    fun hasDoneExtraction(collectionId: CollectionId): Boolean = database.read { connection ->
        connection.prepareStatement("SELECT 1 FROM entity_extractions WHERE collection_id = ? AND outcome = 'DONE' LIMIT 1").use { statement ->
            statement.setString(1, collectionId.value)
            statement.executeQuery().use { it.next() }
        }
    }

    /** Filters can still name a type after its definition is removed if the collection retains its entities. */
    fun knowsType(collectionId: CollectionId, type: EntityType): Boolean =
        type in EntityType.core || database.read { connection ->
            connection.prepareStatement(
                "SELECT EXISTS (SELECT 1 FROM entities WHERE collection_id = ? AND type = ?) OR " +
                    "EXISTS (SELECT 1 FROM collections c, jsonb_array_elements(c.ontology_json) t WHERE c.id = ? AND t->>'name' = ?)",
            ).use { statement ->
                statement.setString(1, collectionId.value)
                statement.setString(2, type.name)
                statement.setString(3, collectionId.value)
                statement.setString(4, type.name)
                statement.executeQuery().use { rows -> rows.next(); rows.getBoolean(1) }
            }
        }

    /** Collection extraction vocabulary and shared settings version. */
    fun ontology(collectionId: CollectionId): EntityOntologySettings = database.read { connection ->
        connection.prepareStatement("SELECT ontology_json, version FROM collections WHERE id = ?").use { statement ->
            statement.setString(1, collectionId.value)
            statement.executeQuery().use { rows ->
                if (!rows.next()) throw NoSuchElementException("no collection with id ${collectionId.value}")
                EntityOntologySettings(rows.getLong("version"), Json.decodeFromString(rows.getString("ontology_json")))
            }
        }
    }

    /** Saves the complete vocabulary against the collection's shared optimistic version. */
    fun setOntology(collectionId: CollectionId, types: List<OntologyType>, expectedVersion: Long): EntityOntologySettings {
        validateOntology(types)
        val canonical = canonicalOntology(types)
        return database.transaction { connection ->
            val current = connection.prepareStatement(
                "SELECT ontology_json, version FROM collections WHERE id = ? FOR UPDATE",
            ).use { statement ->
                statement.setString(1, collectionId.value)
                statement.executeQuery().use { rows ->
                    if (!rows.next()) throw NoSuchElementException("no collection with id ${collectionId.value}")
                    EntityOntologySettings(rows.getLong(2), Json.decodeFromString(rows.getString(1)))
                }
            }
            if (current.types == canonical) return@transaction current
            infoscry.domain.requireVersion(expectedVersion, current.version, null)
            connection.prepareStatement("UPDATE collections SET ontology_json = ?::jsonb, updated_at = ? WHERE id = ?").use { statement ->
                statement.setString(1, Json.encodeToString(canonical))
                statement.setString(2, Instants.now())
                statement.setString(3, collectionId.value)
                statement.executeUpdate()
            }
            val version = connection.prepareStatement("SELECT version FROM collections WHERE id = ?").use { statement ->
                statement.setString(1, collectionId.value)
                statement.executeQuery().use { rows -> check(rows.next()); rows.getLong(1) }
            }
            EntityOntologySettings(version, canonical)
        }
    }

    /** The collection's default extraction profile and the collection version it was read at. */
    fun settings(collectionId: CollectionId): EntitySettings = database.read { connection -> readSettings(connection, collectionId, forUpdate = false) }

    /**
     * Sets the collection's default extraction profile. Setting the value it already has changes nothing, whatever
     * version the caller holds; a different value needs the collection's current version (409 `EDIT_CONFLICT`).
     */
    fun setDefaultProfile(collectionId: CollectionId, profileId: String?, expectedVersion: Long?): EntitySettings =
        database.transaction { connection ->
            val existing = readSettings(connection, collectionId, forUpdate = true)
            if (existing.defaultProfileId == profileId) return@transaction existing
            infoscry.domain.requireVersion(expectedVersion, existing.version, null)
            connection.prepareStatement("UPDATE collections SET default_entity_profile_id = ?, updated_at = ? WHERE id = ?").use { statement ->
                statement.setString(1, profileId)
                statement.setString(2, Instants.now())
                statement.setString(3, collectionId.value)
                statement.executeUpdate()
            }
            readSettings(connection, collectionId, forUpdate = false)
        }

    private fun readSettings(connection: Connection, collectionId: CollectionId, forUpdate: Boolean): EntitySettings =
        connection.prepareStatement(
            "SELECT default_entity_profile_id, version FROM collections WHERE id = ?" + if (forUpdate) " FOR UPDATE" else "",
        ).use { statement ->
            statement.setString(1, collectionId.value)
            statement.executeQuery().use { rows ->
                if (!rows.next()) throw NoSuchElementException("no collection with id ${collectionId.value}")
                EntitySettings(rows.getString(1), rows.getLong(2))
            }
        }

    // ---- writing ----

    private fun upsertDone(connection: Connection, key: UnitKey, profileId: String, model: String, answerJson: String, ontology: List<OntologyType>, now: String) {
        connection.prepareStatement(
            "INSERT INTO entity_extractions (collection_id, document_id, unit_id, text_sha256, schema_version, profile_id, model, " +
                "outcome, error_code, answer_json, failure_count, created_at, updated_at, ontology) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, 'DONE', NULL, ?, 0, ?, ?, ?::jsonb) " +
                "ON CONFLICT (unit_id, text_sha256, schema_version) DO UPDATE SET outcome = 'DONE', error_code = NULL, " +
                "ontology = EXCLUDED.ontology, answer_json = EXCLUDED.answer_json, profile_id = EXCLUDED.profile_id, model = EXCLUDED.model, " +
                "updated_at = EXCLUDED.updated_at",
        ).use { statement ->
            statement.setString(1, key.collectionId.value)
            statement.setString(2, key.documentId.value)
            statement.setString(3, key.unitId.value)
            statement.setString(4, key.textSha256)
            statement.setString(5, key.schemaVersion)
            statement.setString(6, profileId)
            statement.setString(7, model)
            statement.setString(8, answerJson)
            statement.setString(9, now)
            statement.setString(10, now)
            statement.setString(11, Json.encodeToString(ontology))
            statement.executeUpdate()
        }
    }

    /**
     * Retires the claims of [unitId] that the new answer does not hold ([keepIds]): unreviewed ones are deleted,
     * reviewed ones from another text than [keep] (every text when null) become `OUTDATED`, and reviewed ones of
     * the same text stay as they are. An unreviewed mention a remaining relation still points at is outdated
     * rather than deleted, so the relation keeps both ends. Returns the entities that lost mentions.
     */
    private fun retire(connection: Connection, unitId: ContentUnitId, keep: Pair<String, String>?, keepIds: Set<String>): Set<String> {
        val otherText = if (keep == null) "TRUE" else "NOT (text_sha256 = ? AND schema_version = ?)"
        val kept = connection.createArrayOf("text", keepIds.toTypedArray())
        fun PreparedStatement.bindUnit(withText: Boolean, withIds: Boolean): PreparedStatement {
            var index = 1
            setString(index++, unitId.value)
            if (withText && keep != null) {
                setString(index++, keep.first)
                setString(index++, keep.second)
            }
            if (withIds) setArray(index, kept)
            return this
        }
        connection.prepareStatement(
            "DELETE FROM entity_relations WHERE unit_id = ? AND status = 'UNREVIEWED' AND id <> ALL (?)",
        ).use { it.bindUnit(withText = false, withIds = true).executeUpdate() }
        connection.prepareStatement(
            "UPDATE entity_relations SET status = 'OUTDATED' WHERE unit_id = ? AND $otherText AND status IN ('CONFIRMED', 'CORRECTED')",
        ).use { it.bindUnit(withText = true, withIds = false).executeUpdate() }
        connection.prepareStatement(
            "UPDATE entity_mentions SET status = 'OUTDATED' WHERE unit_id = ? AND $otherText AND status IN ('CONFIRMED', 'CORRECTED')",
        ).use { it.bindUnit(withText = true, withIds = false).executeUpdate() }
        connection.prepareStatement(
            "UPDATE entity_mentions SET status = 'OUTDATED' WHERE unit_id = ? AND status = 'UNREVIEWED' AND id <> ALL (?) AND " +
                "EXISTS (SELECT 1 FROM entity_relations r WHERE r.subject_mention_id = entity_mentions.id " +
                "OR r.object_mention_id = entity_mentions.id)",
        ).use { it.bindUnit(withText = false, withIds = true).executeUpdate() }
        val touched = connection.prepareStatement(
            "SELECT DISTINCT entity_id FROM entity_mentions WHERE unit_id = ? AND status = 'UNREVIEWED' AND id <> ALL (?)",
        ).use { statement ->
            statement.bindUnit(withText = false, withIds = true).executeQuery().use { rows -> buildSet { while (rows.next()) add(rows.getString(1)) } }
        }
        connection.prepareStatement(
            "DELETE FROM entity_mentions WHERE unit_id = ? AND status = 'UNREVIEWED' AND id <> ALL (?)",
        ).use { it.bindUnit(withText = false, withIds = true).executeUpdate() }
        return touched
    }

    private fun existingMention(connection: Connection, id: String): String? =
        connection.prepareStatement("SELECT entity_id FROM entity_mentions WHERE id = ?").use { statement ->
            statement.setString(1, id)
            statement.executeQuery().use { rows -> if (rows.next()) rows.getString(1) else null }
        }

    /**
     * The entity a new mention belongs to and whether it was created now: the document's entity with the same
     * type and key, else a new one named after the document, type and key (a redacted mention gets its own).
     */
    private fun entityFor(connection: Connection, key: UnitKey, mention: ValidMention, mentionId: String, now: String): Pair<String, Boolean> {
        if (mention.matchKey != null) {
            connection.prepareStatement(
                "SELECT entity_id FROM entity_mentions WHERE document_id = ? AND type = ? AND match_key = ? ORDER BY created_at, id LIMIT 1",
            ).use { statement ->
                statement.setString(1, key.documentId.value)
                statement.setString(2, mention.type.name)
                statement.setString(3, mention.matchKey)
                statement.executeQuery().use { rows -> if (rows.next()) return rows.getString(1) to false }
            }
        }
        val id = if (mention.matchKey != null) {
            uuidV5("entity|${key.collectionId.value}|${key.documentId.value}|${mention.type.name}|${mention.matchKey}")
        } else {
            uuidV5("entity|redacted|$mentionId")
        }
        val created = connection.prepareStatement(
            "INSERT INTO entities (id, collection_id, type, display_name, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?) " +
                "ON CONFLICT (id) DO NOTHING",
        ).use { statement ->
            statement.setString(1, id)
            statement.setString(2, key.collectionId.value)
            statement.setString(3, mention.type.name)
            statement.setString(4, mention.name)
            statement.setString(5, now)
            statement.setString(6, now)
            statement.executeUpdate() > 0
        }
        if (created) {
            connection.prepareStatement("DELETE FROM entity_redirects WHERE from_id = ?").use { statement ->
                statement.setString(1, id)
                statement.executeUpdate()
            }
        }
        return id to created
    }

    private fun insertMention(
        connection: Connection,
        key: UnitKey,
        mention: ValidMention,
        id: String,
        placeId: String?,
        entityId: String,
        now: String,
    ) {
        connection.prepareStatement(
            "INSERT INTO entity_mentions (id, collection_id, document_id, unit_id, text_sha256, schema_version, position, type, name, " +
                "match_key, redacted, description, excerpt, time_text, date_from, date_to, precision, clock_from, clock_to, " +
                "place_mention_id, entity_id, status, created_at, updated_at, properties) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'UNREVIEWED', ?, ?, ?::jsonb) ON CONFLICT (id) DO NOTHING",
        ).use { statement ->
            statement.setString(1, id)
            statement.setString(2, key.collectionId.value)
            statement.setString(3, key.documentId.value)
            statement.setString(4, key.unitId.value)
            statement.setString(5, key.textSha256)
            statement.setString(6, key.schemaVersion)
            statement.setInt(7, mention.position)
            statement.setString(8, mention.type.name)
            statement.setString(9, mention.name)
            statement.setString(10, mention.matchKey)
            statement.setInt(11, if (mention.redacted) 1 else 0)
            statement.setString(12, mention.description)
            statement.setString(13, mention.excerpt)
            statement.bindTime(14, mention.time)
            statement.setString(20, placeId)
            statement.setString(21, entityId)
            statement.setString(22, now)
            statement.setString(23, now)
            statement.setString(24, Json.encodeToString(mention.propertyValues))
            statement.executeUpdate()
        }
    }

    private fun insertRelation(
        connection: Connection,
        key: UnitKey,
        id: String,
        position: Int,
        subject: String,
        obj: String,
        label: String,
        excerpt: String,
        time: ClaimTime?,
        now: String,
    ) {
        connection.prepareStatement(
            "INSERT INTO entity_relations (id, collection_id, document_id, unit_id, text_sha256, schema_version, position, " +
                "subject_mention_id, object_mention_id, label, excerpt, time_text, date_from, date_to, precision, clock_from, clock_to, " +
                "status, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'UNREVIEWED', ?, ?) " +
                "ON CONFLICT (id) DO NOTHING",
        ).use { statement ->
            statement.setString(1, id)
            statement.setString(2, key.collectionId.value)
            statement.setString(3, key.documentId.value)
            statement.setString(4, key.unitId.value)
            statement.setString(5, key.textSha256)
            statement.setString(6, key.schemaVersion)
            statement.setInt(7, position)
            statement.setString(8, subject)
            statement.setString(9, obj)
            statement.setString(10, label)
            statement.setString(11, excerpt)
            statement.bindTime(12, time)
            statement.setString(18, now)
            statement.setString(19, now)
            statement.executeUpdate()
        }
    }

    /**
     * Proposes that the new entity [entityId] is the same as the existing entity with the same type and key and
     * the most reviewed mentions (ties: the oldest), skipping any pair someone rejected. Returns 1 when a
     * proposal was added.
     */
    private fun propose(connection: Connection, collectionId: CollectionId, entityId: String, mention: ValidMention, now: String): Int {
        val candidate = connection.prepareStatement(
            "SELECT e.id FROM entities e JOIN entity_mentions m ON m.entity_id = e.id " +
                "WHERE e.collection_id = ? AND e.type = ? AND m.match_key = ? AND e.id <> ? " +
                "AND NOT EXISTS (SELECT 1 FROM entity_identity_proposals p WHERE p.collection_id = e.collection_id " +
                "AND p.status = 'REJECTED' AND p.entity_a = least(e.id COLLATE \"C\", ? COLLATE \"C\") " +
                "AND p.entity_b = greatest(e.id COLLATE \"C\", ? COLLATE \"C\")) " +
                "GROUP BY e.id, e.created_at " +
                "ORDER BY sum(CASE WHEN m.status IN ('CONFIRMED', 'CORRECTED') THEN 1 ELSE 0 END) DESC, e.created_at, e.id LIMIT 1",
        ).use { statement ->
            statement.setString(1, collectionId.value)
            statement.setString(2, mention.type.name)
            statement.setString(3, mention.matchKey)
            statement.setString(4, entityId)
            statement.setString(5, entityId)
            statement.setString(6, entityId)
            statement.executeQuery().use { rows -> if (rows.next()) rows.getString(1) else null }
        } ?: return 0
        val (a, b) = canonicalPair(entityId, candidate)
        return connection.prepareStatement(
            "INSERT INTO entity_identity_proposals (collection_id, entity_a, entity_b, reason, status, created_at, updated_at) " +
                "VALUES (?, ?, ?, 'SAME_NAME', 'PROPOSED', ?, ?) ON CONFLICT DO NOTHING",
        ).use { statement ->
            statement.setString(1, collectionId.value)
            statement.setString(2, a)
            statement.setString(3, b)
            statement.setString(4, now)
            statement.setString(5, now)
            statement.executeUpdate()
        }
    }

    /** Deletes the entities among [candidates] that have no mention left, with their proposals; their ids redirect to nothing. */
    private fun removeOrphans(connection: Connection, collectionId: CollectionId, candidates: Set<String>) {
        for (entityId in candidates) {
            val orphan = connection.prepareStatement("SELECT NOT EXISTS (SELECT 1 FROM entity_mentions WHERE entity_id = ?)").use { statement ->
                statement.setString(1, entityId)
                statement.executeQuery().use { rows -> rows.next() && rows.getBoolean(1) }
            }
            if (!orphan) continue
            connection.prepareStatement(
                "DELETE FROM entity_identity_proposals WHERE collection_id = ? AND (entity_a = ? OR entity_b = ?)",
            ).use { statement ->
                statement.setString(1, collectionId.value)
                statement.setString(2, entityId)
                statement.setString(3, entityId)
                statement.executeUpdate()
            }
            connection.prepareStatement("UPDATE entity_redirects SET to_id = NULL WHERE to_id = ?").use { statement ->
                statement.setString(1, entityId)
                statement.executeUpdate()
            }
            connection.prepareStatement("DELETE FROM entities WHERE id = ?").use { statement ->
                statement.setString(1, entityId)
                statement.executeUpdate()
            }
            connection.prepareStatement(
                "INSERT INTO entity_redirects (from_id, collection_id, to_id) VALUES (?, ?, NULL) " +
                    "ON CONFLICT (from_id) DO UPDATE SET to_id = NULL",
            ).use { statement ->
                statement.setString(1, entityId)
                statement.setString(2, collectionId.value)
                statement.executeUpdate()
            }
        }
    }

    private fun PreparedStatement.bindKey(key: UnitKey) {
        setString(1, key.unitId.value)
        setString(2, key.textSha256)
        setString(3, key.schemaVersion)
    }

    /** Binds a time's six columns from [first]: text, date from, date to, precision, clock from, clock to. */
    private fun PreparedStatement.bindTime(first: Int, time: ClaimTime?) {
        setString(first, time?.text)
        setString(first + 1, time?.dateFrom?.toString())
        setString(first + 2, time?.dateTo?.toString())
        setString(first + 3, time?.precision?.name)
        setString(first + 4, time?.clockFrom?.toString())
        setString(first + 5, time?.clockTo?.toString())
    }

    companion object {
        private val NAMESPACE: UUID = UUID.fromString("6f1d2c44-8b0e-4f7a-9c3e-1d5a7b9e2f60")

        /** A claim's id: the same answer for the same unit text always gives the same ids, another answer new ones. */
        fun claimId(key: UnitKey, answerSha256: String, kind: String, position: Int): String =
            uuidV5("${key.unitId.value}|${key.textSha256}|${key.schemaVersion}|$answerSha256|$kind|$position")

        fun sha256(text: String): String =
            MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

        /** The order a proposal stores its pair in: by code point, as the table's `COLLATE "C"` check compares. */
        fun canonicalPair(first: String, second: String): Pair<String, String> =
            if (first < second) first to second else second to first

        /** RFC 4122 section 4.3: SHA-1 over the namespace and the name, with version 5 and the RFC variant. */
        fun uuidV5(name: String): String {
            val digest = MessageDigest.getInstance("SHA-1")
            digest.update(ByteBuffer.allocate(16).putLong(NAMESPACE.mostSignificantBits).putLong(NAMESPACE.leastSignificantBits).array())
            val hash = digest.digest(name.toByteArray(Charsets.UTF_8))
            hash[6] = ((hash[6].toInt() and 0x0f) or 0x50).toByte()
            hash[8] = ((hash[8].toInt() and 0x3f) or 0x80).toByte()
            val buffer = ByteBuffer.wrap(hash, 0, 16)
            return UUID(buffer.long, buffer.long).toString()
        }
    }
}

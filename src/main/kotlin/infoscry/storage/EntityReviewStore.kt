package infoscry.storage

import infoscry.domain.ApiFaultException
import infoscry.domain.ApiStatus
import infoscry.domain.CollectionId
import infoscry.domain.ContentUnitId
import infoscry.domain.requireVersion
import infoscry.entity.ClaimDecision
import infoscry.entity.ClaimStatus
import infoscry.entity.EntityId
import infoscry.entity.EntityType
import infoscry.entity.ExtractionValidator
import infoscry.entity.MentionView
import infoscry.entity.ProposalReason
import infoscry.entity.ProposalStatus
import infoscry.entity.ProposalView
import infoscry.entity.RelationView
import infoscry.glossary.GlossaryRules
import java.sql.Connection
import java.sql.ResultSet
import java.util.UUID
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

class EntityClaimNotFoundException : ApiFaultException(ApiStatus.NOT_FOUND, "NOT_FOUND", "no such claim, entity or proposal in this collection")

class ClaimOutdatedException : ApiFaultException(
    ApiStatus.CONFLICT,
    "CLAIM_OUTDATED",
    "The source text changed since this was extracted; keep or discard it in Source text changed.",
)

class SourceTextChangedException : ApiFaultException(
    ApiStatus.CONFLICT,
    "SOURCE_TEXT_CHANGED",
    "The passage is no longer in the source text, so the decision cannot be kept.",
)

class ProposalDecidedException : ApiFaultException(ApiStatus.CONFLICT, "PROPOSAL_DECIDED", "This proposal was already decided the other way.")

class InvalidEntityReviewException(message: String) : ApiFaultException(ApiStatus.BAD_REQUEST, "INVALID_REQUEST", message)

/**
 * Review decisions on extracted claims and identities, each in one transaction.
 *
 * Every decision is idempotent: repeating it returns the current state whatever version the caller holds, and a
 * different decision needs the row's current version (409 `EDIT_CONFLICT`). Attribution is stamped by the tables'
 * triggers from the ambient actor.
 */
class EntityReviewStore(private val database: Database) {

    fun reviewMention(collectionId: CollectionId, id: String, version: Long, decision: ClaimDecision): MentionView =
        database.transaction { connection ->
            val row = mention(connection, collectionId, id, forUpdate = true) ?: throw EntityClaimNotFoundException()
            if (row.status == ClaimStatus.OUTDATED) throw ClaimOutdatedException()
            when (decision) {
                ClaimDecision.Confirm -> if (row.status == ClaimStatus.CONFIRMED) return@transaction row
                ClaimDecision.Reject -> if (row.status == ClaimStatus.REJECTED) return@transaction row
                is ClaimDecision.Correct -> if (row.status == ClaimStatus.CORRECTED && row.matches(decision.fields)) return@transaction row
            }
            requireVersion(version, row.version, null)
            val now = Instants.now()
            when (decision) {
                ClaimDecision.Confirm -> setStatus(connection, "entity_mentions", id, ClaimStatus.CONFIRMED, now)
                ClaimDecision.Reject -> setStatus(connection, "entity_mentions", id, ClaimStatus.REJECTED, now)
                is ClaimDecision.Correct -> correctMention(connection, collectionId, row, decision.fields, now)
            }
            checkNotNull(mention(connection, collectionId, id, forUpdate = false))
        }

    fun reviewRelation(collectionId: CollectionId, id: String, version: Long, decision: ClaimDecision): RelationView =
        database.transaction { connection ->
            val row = relation(connection, collectionId, id) ?: throw EntityClaimNotFoundException()
            if (row.status == ClaimStatus.OUTDATED) throw ClaimOutdatedException()
            when (decision) {
                ClaimDecision.Confirm -> if (row.status == ClaimStatus.CONFIRMED) return@transaction row
                ClaimDecision.Reject -> if (row.status == ClaimStatus.REJECTED) return@transaction row
                is ClaimDecision.Correct -> if (row.status == ClaimStatus.CORRECTED && decision.fields["label"]?.jsonPrimitive?.contentOrNull == row.label) return@transaction row
            }
            requireVersion(version, row.version, null)
            val now = Instants.now()
            when (decision) {
                ClaimDecision.Confirm -> setStatus(connection, "entity_relations", id, ClaimStatus.CONFIRMED, now)
                ClaimDecision.Reject -> setStatus(connection, "entity_relations", id, ClaimStatus.REJECTED, now)
                is ClaimDecision.Correct -> {
                    val label = decision.fields["label"]?.jsonPrimitive?.contentOrNull?.let(GlossaryRules::clean)
                    if (label.isNullOrEmpty() || label.length > ExtractionValidator.MAX_LABEL) throw InvalidEntityReviewException("a relation needs a label of at most 60 characters")
                    connection.prepareStatement(
                        "UPDATE entity_relations SET label = ?, status = 'CORRECTED', reviewed_at = ?, updated_at = ?, " +
                            "original_json = coalesce(original_json, ?) WHERE id = ?",
                    ).use { statement ->
                        statement.setString(1, label)
                        statement.setString(2, now)
                        statement.setString(3, now)
                        statement.setString(4, buildJsonObject { put("label", JsonPrimitive(row.label)) }.toString())
                        statement.setString(5, id)
                        statement.executeUpdate()
                    }
                }
            }
            checkNotNull(relation(connection, collectionId, id))
        }

    fun decideProposal(collectionId: CollectionId, first: EntityId, second: EntityId, version: Long, accept: Boolean): ProposalView =
        database.transaction { connection ->
            val (a, b) = EntityStore.canonicalPair(first.value, second.value)
            val row = proposal(connection, collectionId, a, b, forUpdate = true) ?: throw EntityClaimNotFoundException()
            val target = if (accept) ProposalStatus.ACCEPTED else ProposalStatus.REJECTED
            if (row.status == target) return@transaction row
            if (row.status != ProposalStatus.PROPOSED) throw ProposalDecidedException()
            requireVersion(version, row.version, null)
            if (accept && (!entityExists(connection, a) || !entityExists(connection, b))) throw EntityClaimNotFoundException()
            connection.prepareStatement(
                "UPDATE entity_identity_proposals SET status = ?, decided_at = ?, updated_at = ? WHERE collection_id = ? AND entity_a = ? AND entity_b = ?",
            ).use { statement ->
                val now = Instants.now()
                statement.setString(1, target.name)
                statement.setString(2, now)
                statement.setString(3, now)
                statement.setString(4, collectionId.value)
                statement.setString(5, a)
                statement.setString(6, b)
                statement.executeUpdate()
            }
            if (accept) merge(connection, collectionId, a, b)
            checkNotNull(proposal(connection, collectionId, a, b, forUpdate = false))
        }

    /** Accepts every pending proposal between entities named [matchKey]; returns how many merges it made. */
    fun acceptAllForName(collectionId: CollectionId, type: EntityType, matchKey: String): Int = database.transaction { connection ->
        var merged = 0
        while (true) {
            val next = connection.prepareStatement(
                "SELECT p.entity_a, p.entity_b, p.version FROM entity_identity_proposals p WHERE p.collection_id = ? AND p.status = 'PROPOSED' " +
                    "AND EXISTS (SELECT 1 FROM entity_mentions m WHERE m.entity_id = p.entity_a AND m.type = ? AND m.match_key = ?) " +
                    "AND EXISTS (SELECT 1 FROM entity_mentions m WHERE m.entity_id = p.entity_b AND m.type = ? AND m.match_key = ?) " +
                    "ORDER BY p.created_at LIMIT 1",
            ).use { statement ->
                statement.setString(1, collectionId.value)
                statement.setString(2, type.name)
                statement.setString(3, matchKey)
                statement.setString(4, type.name)
                statement.setString(5, matchKey)
                statement.executeQuery().use { rows -> if (rows.next()) Triple(rows.getString(1), rows.getString(2), rows.getLong(3)) else null }
            } ?: break
            decideProposal(collectionId, EntityId(next.first), EntityId(next.second), next.third, accept = true)
            merged++
        }
        merged
    }

    /** Moves [mentionIds] out of [entityId] into a new entity and records that the two are not the same. */
    fun split(collectionId: CollectionId, entityId: EntityId, mentionIds: List<String>, version: Long): EntityId =
        database.transaction { connection ->
            if (mentionIds.isEmpty()) throw InvalidEntityReviewException("choose the mentions to move")
            val owners = connection.prepareStatement(
                "SELECT DISTINCT entity_id FROM entity_mentions WHERE collection_id = ? AND id = ANY (?)",
            ).use { statement ->
                statement.setString(1, collectionId.value)
                statement.setArray(2, connection.createArrayOf("text", mentionIds.toTypedArray()))
                statement.executeQuery().use { rows -> buildSet { while (rows.next()) add(rows.getString(1)) } }
            }
            if (owners.isEmpty()) throw EntityClaimNotFoundException()
            val single = owners.singleOrNull()
            if (single != null && single != entityId.value) {
                val (a, b) = EntityStore.canonicalPair(single, entityId.value)
                if (proposal(connection, collectionId, a, b, forUpdate = false)?.status == ProposalStatus.REJECTED) return@transaction EntityId(single)
            }
            if (owners != setOf(entityId.value)) throw InvalidEntityReviewException("every mention to move must belong to this entity")
            val entity = connection.prepareStatement("SELECT type, version FROM entities WHERE id = ? AND collection_id = ? FOR UPDATE").use { statement ->
                statement.setString(1, entityId.value)
                statement.setString(2, collectionId.value)
                statement.executeQuery().use { rows -> if (rows.next()) rows.getString(1) to rows.getLong(2) else null }
            } ?: throw EntityClaimNotFoundException()
            requireVersion(version, entity.second, null)
            val remaining = count(connection, "SELECT count(*) FROM entity_mentions WHERE entity_id = ? AND NOT (id = ANY (?))", entityId.value, mentionIds)
            if (remaining == 0) throw InvalidEntityReviewException("at least one mention must stay with the entity")
            val now = Instants.now()
            val newId = UUID.randomUUID().toString()
            val name = connection.prepareStatement("SELECT name FROM entity_mentions WHERE id = ? ").use { statement ->
                statement.setString(1, mentionIds.first())
                statement.executeQuery().use { rows -> rows.next(); rows.getString(1) }
            }
            connection.prepareStatement("INSERT INTO entities (id, collection_id, type, display_name, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?)").use { statement ->
                statement.setString(1, newId)
                statement.setString(2, collectionId.value)
                statement.setString(3, entity.first)
                statement.setString(4, name)
                statement.setString(5, now)
                statement.setString(6, now)
                statement.executeUpdate()
            }
            connection.prepareStatement("UPDATE entity_mentions SET entity_id = ? WHERE entity_id = ? AND id = ANY (?)").use { statement ->
                statement.setString(1, newId)
                statement.setString(2, entityId.value)
                statement.setArray(3, connection.createArrayOf("text", mentionIds.toTypedArray()))
                statement.executeUpdate()
            }
            connection.prepareStatement("UPDATE entities SET updated_at = ? WHERE id = ?").use { statement ->
                statement.setString(1, now)
                statement.setString(2, entityId.value)
                statement.executeUpdate()
            }
            upsertProposal(connection, collectionId, entityId.value, newId, ProposalReason.SAME_NAME, ProposalStatus.REJECTED, createdBy = null, now)
            EntityId(newId)
        }

    /** Keeps the decision of an outdated claim: on the matching new claim, or on itself when its passage is still there. */
    fun keepOutdated(collectionId: CollectionId, claimId: String, version: Long, currentText: (ContentUnitId) -> String?) {
        database.transaction { connection ->
            val row = mention(connection, collectionId, claimId, forUpdate = true)
            if (row != null) keepMention(connection, row, version, currentText) else keepRelation(connection, collectionId, claimId, version, currentText)
        }
    }

    fun discardOutdated(collectionId: CollectionId, claimId: String, version: Long) {
        database.transaction { connection ->
            val (table, status, current) = mention(connection, collectionId, claimId, forUpdate = true)?.let { Triple("entity_mentions", it.status, it.version) }
                ?: relation(connection, collectionId, claimId)?.let { Triple("entity_relations", it.status, it.version) }
                ?: throw EntityClaimNotFoundException()
            if (status == ClaimStatus.REJECTED) return@transaction
            if (status != ClaimStatus.OUTDATED) throw InvalidEntityReviewException("only a claim whose source text changed can be discarded")
            requireVersion(version, current, null)
            setStatus(connection, table, claimId, ClaimStatus.REJECTED, Instants.now())
        }
    }

    /**
     * Merges same-type entities whose names fall in one glossary group, recording an accepted `GLOSSARY` proposal
     * attributed to the group's last editor. A pair someone rejected is never merged.
     */
    fun applyGlossary(collectionId: CollectionId) {
        database.transaction { connection ->
            val groups = connection.prepareStatement(
                "SELECT g.id, g.updated_by, t.match_key FROM collection_glossary_terms t JOIN collection_glossary_groups g ON g.id = t.group_id " +
                    "WHERE t.collection_id = ? ORDER BY g.id",
            ).use { statement ->
                statement.setString(1, collectionId.value)
                statement.executeQuery().use { rows ->
                    val keys = linkedMapOf<String, Pair<String?, MutableList<String>>>()
                    while (rows.next()) keys.getOrPut(rows.getString(1)) { rows.getString(2) to mutableListOf() }.second += rows.getString(3)
                    keys.values.toList()
                }
            }
            for ((editor, keys) in groups) {
                val byType = connection.prepareStatement(
                    "SELECT DISTINCT type, entity_id FROM entity_mentions WHERE collection_id = ? AND match_key = ANY (?) " +
                        "AND status NOT IN ('REJECTED', 'OUTDATED') ORDER BY type, entity_id",
                ).use { statement ->
                    statement.setString(1, collectionId.value)
                    statement.setArray(2, connection.createArrayOf("text", keys.toTypedArray()))
                    statement.executeQuery().use { rows ->
                        val found = linkedMapOf<String, MutableList<String>>()
                        while (rows.next()) found.getOrPut(rows.getString(1)) { mutableListOf() } += rows.getString(2)
                        found.values
                    }
                }
                for (entities in byType) {
                    var survivor = entities.first()
                    for (other in entities.drop(1)) {
                        val (a, b) = EntityStore.canonicalPair(survivor, other)
                        if (proposal(connection, collectionId, a, b, forUpdate = false)?.status == ProposalStatus.REJECTED) continue
                        upsertProposal(connection, collectionId, survivor, other, ProposalReason.GLOSSARY, ProposalStatus.ACCEPTED, editor, Instants.now())
                        survivor = merge(connection, collectionId, survivor, other)
                    }
                }
            }
        }
    }

    // ---- merging ----

    /**
     * Merges two entities into the one with more mentions (ties: the older), and returns it. Mentions move, every
     * redirect to the loser now points at the survivor, the loser redirects there too, and the loser's other
     * proposals are retargeted to the survivor (a pair that would name one entity twice is dropped).
     */
    private fun merge(connection: Connection, collectionId: CollectionId, x: String, y: String): String {
        val ranked = connection.prepareStatement(
            "SELECT e.id FROM entities e LEFT JOIN entity_mentions m ON m.entity_id = e.id WHERE e.id IN (?, ?) " +
                "GROUP BY e.id, e.created_at ORDER BY count(m.id) DESC, e.created_at, e.id",
        ).use { statement ->
            statement.setString(1, x)
            statement.setString(2, y)
            statement.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } }
        }
        if (ranked.size < 2) return ranked.firstOrNull() ?: x
        val (survivor, loser) = ranked[0] to ranked[1]
        update(connection, "UPDATE entity_mentions SET entity_id = ? WHERE entity_id = ?", survivor, loser)
        update(connection, "UPDATE entity_redirects SET to_id = ? WHERE to_id = ?", survivor, loser)
        update(
            connection,
            "INSERT INTO entity_redirects (from_id, collection_id, to_id) VALUES (?, ?, ?) ON CONFLICT (from_id) DO UPDATE SET to_id = EXCLUDED.to_id",
            loser,
            collectionId.value,
            survivor,
        )
        val (decidedA, decidedB) = EntityStore.canonicalPair(x, y)
        val others = connection.prepareStatement(
            "SELECT entity_a, entity_b, reason, status, created_by FROM entity_identity_proposals " +
                "WHERE collection_id = ? AND (entity_a = ? OR entity_b = ?) AND NOT (entity_a = ? AND entity_b = ?)",
        ).use { statement ->
            statement.setString(1, collectionId.value)
            statement.setString(2, loser)
            statement.setString(3, loser)
            statement.setString(4, decidedA)
            statement.setString(5, decidedB)
            statement.executeQuery().use { rows ->
                buildList { while (rows.next()) add(listOf(rows.getString(1), rows.getString(2), rows.getString(3), rows.getString(4), rows.getString(5))) }
            }
        }
        for ((a, b, reason, status, createdBy) in others) {
            update(connection, "DELETE FROM entity_identity_proposals WHERE collection_id = ? AND entity_a = ? AND entity_b = ?", collectionId.value, a, b)
            val other = if (a == loser) b else a
            if (other != survivor) {
                upsertProposal(connection, collectionId, survivor, other, ProposalReason.valueOf(reason), ProposalStatus.valueOf(status), createdBy, Instants.now(), keepExisting = true)
            }
        }
        update(connection, "DELETE FROM entities WHERE id = ?", loser)
        return survivor
    }

    private fun upsertProposal(
        connection: Connection,
        collectionId: CollectionId,
        first: String,
        second: String,
        reason: ProposalReason,
        status: ProposalStatus,
        createdBy: String?,
        now: String,
        keepExisting: Boolean = false,
    ) {
        val (a, b) = EntityStore.canonicalPair(first, second)
        val onConflict = if (keepExisting) "DO NOTHING" else
            "DO UPDATE SET status = EXCLUDED.status, reason = EXCLUDED.reason, decided_at = EXCLUDED.decided_at, updated_at = EXCLUDED.updated_at " +
                "WHERE entity_identity_proposals.status <> EXCLUDED.status"
        connection.prepareStatement(
            "INSERT INTO entity_identity_proposals (collection_id, entity_a, entity_b, reason, status, decided_at, created_at, updated_at, created_by, updated_by) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT (collection_id, entity_a, entity_b) $onConflict",
        ).use { statement ->
            statement.setString(1, collectionId.value)
            statement.setString(2, a)
            statement.setString(3, b)
            statement.setString(4, reason.name)
            statement.setString(5, status.name)
            statement.setString(6, if (status == ProposalStatus.PROPOSED) null else now)
            statement.setString(7, now)
            statement.setString(8, now)
            statement.setString(9, createdBy)
            statement.setString(10, createdBy)
            statement.executeUpdate()
        }
    }

    // ---- keeping outdated claims ----

    private fun keepMention(connection: Connection, row: MentionView, version: Long, currentText: (ContentUnitId) -> String?) {
        if (row.status == ClaimStatus.CONFIRMED || row.status == ClaimStatus.CORRECTED) return
        if (row.status != ClaimStatus.OUTDATED) throw InvalidEntityReviewException("only a claim whose source text changed can be kept")
        requireVersion(version, row.version, null)
        val prior = if (row.originalJson != null) ClaimStatus.CORRECTED else ClaimStatus.CONFIRMED
        val now = Instants.now()
        val match = connection.prepareStatement(
            "SELECT id, excerpt FROM entity_mentions WHERE unit_id = ? AND status = 'UNREVIEWED' AND type = ? AND match_key IS NOT DISTINCT FROM ? " +
                "AND id <> ? AND properties = (SELECT properties FROM entity_mentions WHERE id = ?)",
        ).use { statement ->
            statement.setString(1, row.unitId)
            statement.setString(2, row.type.name)
            statement.setString(3, row.matchKey)
            statement.setString(4, row.id)
            statement.setString(5, row.id)
            statement.executeQuery().use { rows ->
                var found: String? = null
                while (found == null && rows.next()) {
                    if (ExtractionValidator.normalize(rows.getString(2)) == ExtractionValidator.normalize(row.excerpt)) found = rows.getString(1)
                }
                found
            }
        }
        if (match != null) {
            connection.prepareStatement(
                "UPDATE entity_mentions SET status = ?, name = ?, description = ?, original_json = ?, reviewed_at = ?, updated_at = ? WHERE id = ?",
            ).use { statement ->
                statement.setString(1, prior.name)
                statement.setString(2, row.name)
                statement.setString(3, row.description)
                statement.setString(4, row.originalJson)
                statement.setString(5, now)
                statement.setString(6, now)
                statement.setString(7, match)
                statement.executeUpdate()
            }
            retireKept(connection, "entity_mentions", row.id, now)
            return
        }
        val text = currentText(ContentUnitId(row.unitId)) ?: throw SourceTextChangedException()
        if (!ExtractionValidator.normalize(text).contains(ExtractionValidator.normalize(row.excerpt))) throw SourceTextChangedException()
        connection.prepareStatement("UPDATE entity_mentions SET status = ?, text_sha256 = ?, reviewed_at = ?, updated_at = ? WHERE id = ?").use { statement ->
            statement.setString(1, prior.name)
            statement.setString(2, EntityStore.sha256(text))
            statement.setString(3, now)
            statement.setString(4, now)
            statement.setString(5, row.id)
            statement.executeUpdate()
        }
    }

    private fun keepRelation(connection: Connection, collectionId: CollectionId, id: String, version: Long, currentText: (ContentUnitId) -> String?) {
        val row = relation(connection, collectionId, id) ?: throw EntityClaimNotFoundException()
        if (row.status == ClaimStatus.CONFIRMED || row.status == ClaimStatus.CORRECTED) return
        if (row.status != ClaimStatus.OUTDATED) throw InvalidEntityReviewException("only a claim whose source text changed can be kept")
        requireVersion(version, row.version, null)
        val prior = if (row.originalJson != null) ClaimStatus.CORRECTED else ClaimStatus.CONFIRMED
        val now = Instants.now()
        val match = connection.prepareStatement(
            "SELECT r.id, r.label FROM entity_relations r JOIN entity_mentions s ON s.id = r.subject_mention_id JOIN entity_mentions o ON o.id = r.object_mention_id " +
                "JOIN entity_relations old ON old.id = ? JOIN entity_mentions os ON os.id = old.subject_mention_id JOIN entity_mentions oo ON oo.id = old.object_mention_id " +
                "WHERE r.unit_id = old.unit_id AND r.status = 'UNREVIEWED' AND r.id <> old.id " +
                "AND s.match_key IS NOT DISTINCT FROM os.match_key AND o.match_key IS NOT DISTINCT FROM oo.match_key",
        ).use { statement ->
            statement.setString(1, id)
            statement.executeQuery().use { rows ->
                var found: String? = null
                while (found == null && rows.next()) {
                    if (ExtractionValidator.normalize(rows.getString(2)) == ExtractionValidator.normalize(row.label)) found = rows.getString(1)
                }
                found
            }
        }
        if (match != null) {
            update(connection, "UPDATE entity_relations SET status = ?, reviewed_at = ?, updated_at = ? WHERE id = ?", prior.name, now, now, match)
            update(connection, "UPDATE entity_relations SET status = 'REJECTED', updated_at = ? WHERE id = ?", now, id)
            return
        }
        val text = currentText(ContentUnitId(row.unitId)) ?: throw SourceTextChangedException()
        if (!ExtractionValidator.normalize(text).contains(ExtractionValidator.normalize(row.excerpt))) throw SourceTextChangedException()
        update(connection, "UPDATE entity_relations SET status = ?, text_sha256 = ?, reviewed_at = ?, updated_at = ? WHERE id = ?", prior.name, EntityStore.sha256(text), now, now, id)
    }

    /** An outdated mention whose decision moved: deleted, unless a relation still points at it (then rejected). */
    private fun retireKept(connection: Connection, table: String, id: String, now: String) {
        val referenced = count(connection, "SELECT count(*) FROM entity_relations WHERE subject_mention_id = ? OR object_mention_id = ?", id, id) > 0
        if (referenced) update(connection, "UPDATE $table SET status = 'REJECTED', updated_at = ? WHERE id = ?", now, id)
        else update(connection, "DELETE FROM $table WHERE id = ?", id)
    }

    // ---- reading rows ----

    private fun mention(connection: Connection, collectionId: CollectionId, id: String, forUpdate: Boolean): MentionView? =
        connection.prepareStatement(
            "SELECT $MENTION_COLUMNS FROM entity_mentions WHERE id = ? AND collection_id = ?" + if (forUpdate) " FOR UPDATE" else "",
        ).use { statement ->
            statement.setString(1, id)
            statement.setString(2, collectionId.value)
            statement.executeQuery().use { rows -> if (rows.next()) rows.toMention() else null }
        }

    private fun relation(connection: Connection, collectionId: CollectionId, id: String): RelationView? =
        connection.prepareStatement(
            "SELECT id, unit_id, label, excerpt, status, version, original_json, subject_mention_id, object_mention_id " +
                "FROM entity_relations WHERE id = ? AND collection_id = ? FOR UPDATE",
        ).use { statement ->
            statement.setString(1, id)
            statement.setString(2, collectionId.value)
            statement.executeQuery().use { rows ->
                if (!rows.next()) null else RelationView(
                    id = rows.getString(1), unitId = rows.getString(2), label = rows.getString(3), excerpt = rows.getString(4),
                    status = ClaimStatus.valueOf(rows.getString(5)), version = rows.getLong(6), originalJson = rows.getString(7),
                    subjectMentionId = rows.getString(8), objectMentionId = rows.getString(9),
                )
            }
        }

    private fun proposal(connection: Connection, collectionId: CollectionId, a: String, b: String, forUpdate: Boolean): ProposalView? =
        connection.prepareStatement(
            "SELECT entity_a, entity_b, reason, status, version FROM entity_identity_proposals WHERE collection_id = ? AND entity_a = ? AND entity_b = ?" +
                if (forUpdate) " FOR UPDATE" else "",
        ).use { statement ->
            statement.setString(1, collectionId.value)
            statement.setString(2, a)
            statement.setString(3, b)
            statement.executeQuery().use { rows ->
                if (!rows.next()) null else ProposalView(
                    rows.getString(1), rows.getString(2), ProposalReason.valueOf(rows.getString(3)), ProposalStatus.valueOf(rows.getString(4)), rows.getLong(5),
                )
            }
        }

    private fun entityExists(connection: Connection, id: String) = count(connection, "SELECT count(*) FROM entities WHERE id = ?", id) > 0

    private fun setStatus(connection: Connection, table: String, id: String, status: ClaimStatus, now: String) =
        update(connection, "UPDATE $table SET status = ?, reviewed_at = ?, updated_at = ? WHERE id = ?", status.name, now, now, id)

    private fun correctMention(connection: Connection, collectionId: CollectionId, row: MentionView, fields: Map<String, kotlinx.serialization.json.JsonElement>, now: String) {
        fun text(name: String, current: String?): String? =
            if (name in fields) fields[name]?.jsonPrimitive?.contentOrNull?.let(GlossaryRules::clean)?.takeIf(String::isNotEmpty) else current
        val name = text("name", row.name) ?: throw InvalidEntityReviewException("a mention needs a name")
        if (name.length > ExtractionValidator.MAX_NAME) throw InvalidEntityReviewException("a name has at most 200 characters")
        val type = text("type", row.type.name)?.let { runCatching { EntityType.valueOf(it) }.getOrNull() }
            ?: throw InvalidEntityReviewException("unknown type")
        if (type != row.type && type !in EntityType.core) {
            val configured = connection.prepareStatement(
                "SELECT EXISTS (SELECT 1 FROM collections c, jsonb_array_elements(c.ontology_json) t WHERE c.id = ? AND t->>'name' = ?)",
            ).use { statement ->
                statement.setString(1, collectionId.value)
                statement.setString(2, type.name)
                statement.executeQuery().use { rows -> rows.next(); rows.getBoolean(1) }
            }
            if (!configured) throw InvalidEntityReviewException("unknown type")
        }
        val original = buildJsonObject {
            put("name", JsonPrimitive(row.name))
            put("type", JsonPrimitive(row.type.name))
            put("description", JsonPrimitive(row.description))
            put("timeText", JsonPrimitive(row.timeText))
            put("dateFrom", JsonPrimitive(row.dateFrom))
            put("dateTo", JsonPrimitive(row.dateTo))
        }
        val key = if (RedactionMarkers.isRedacted(name)) null else GlossaryRules.key(name).ifEmpty { throw InvalidEntityReviewException("a name needs letters or digits") }
        connection.prepareStatement(
            "UPDATE entity_mentions SET name = ?, type = ?, match_key = ?, redacted = ?, description = ?, time_text = ?, date_from = ?, date_to = ?, " +
                "status = 'CORRECTED', original_json = coalesce(original_json, ?), reviewed_at = ?, updated_at = ? WHERE id = ?",
        ).use { statement ->
            statement.setString(1, name)
            statement.setString(2, type.name)
            statement.setString(3, key)
            statement.setInt(4, if (key == null) 1 else 0)
            statement.setString(5, text("description", row.description))
            statement.setString(6, text("timeText", row.timeText))
            statement.setString(7, text("dateFrom", row.dateFrom)?.also(::requireDate))
            statement.setString(8, text("dateTo", row.dateTo)?.also(::requireDate))
            statement.setString(9, original.toString())
            statement.setString(10, now)
            statement.setString(11, now)
            statement.setString(12, row.id)
            statement.executeUpdate()
        }
    }

    private fun requireDate(value: String) {
        runCatching { java.time.LocalDate.parse(value) }.getOrElse { throw InvalidEntityReviewException("dates are written YYYY-MM-DD") }
    }

    private fun MentionView.matches(fields: Map<String, kotlinx.serialization.json.JsonElement>): Boolean = fields.all { (name, value) ->
        val wanted = value.jsonPrimitive.contentOrNull
        when (name) {
            "name" -> wanted == this.name
            "type" -> wanted == type.name
            "description" -> wanted == description
            "timeText" -> wanted == timeText
            "dateFrom" -> wanted == dateFrom
            "dateTo" -> wanted == dateTo
            else -> false
        }
    }

    private fun update(connection: Connection, sql: String, vararg values: String?): Int =
        connection.prepareStatement(sql).use { statement ->
            values.forEachIndexed { index, value -> statement.setString(index + 1, value) }
            statement.executeUpdate()
        }

    private fun count(connection: Connection, sql: String, first: String, ids: List<String>): Int =
        connection.prepareStatement(sql).use { statement ->
            statement.setString(1, first)
            statement.setArray(2, connection.createArrayOf("text", ids.toTypedArray()))
            statement.executeQuery().use { rows -> rows.next(); rows.getInt(1) }
        }

    private fun count(connection: Connection, sql: String, vararg values: String): Int =
        connection.prepareStatement(sql).use { statement ->
            values.forEachIndexed { index, value -> statement.setString(index + 1, value) }
            statement.executeQuery().use { rows -> rows.next(); rows.getInt(1) }
        }

    private fun ResultSet.toMention() = MentionView(
        id = getString("id"), entityId = getString("entity_id"), unitId = getString("unit_id"), documentId = getString("document_id"),
        type = EntityType.valueOf(getString("type")), name = getString("name"), matchKey = getString("match_key"),
        description = getString("description"), excerpt = getString("excerpt"), timeText = getString("time_text"),
        dateFrom = getString("date_from"), dateTo = getString("date_to"), status = ClaimStatus.valueOf(getString("status")),
        version = getLong("version"), originalJson = getString("original_json"),
    )

    private companion object {
        const val MENTION_COLUMNS =
            "id, entity_id, unit_id, document_id, type, name, match_key, description, excerpt, time_text, date_from, date_to, status, version, original_json"
    }
}

private val RedactionMarkers = infoscry.entity.RedactionMarkers

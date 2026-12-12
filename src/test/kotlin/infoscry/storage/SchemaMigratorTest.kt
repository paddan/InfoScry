package infoscry.storage

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SchemaMigratorTest {

    private val temporaryDirectories = mutableListOf<Path>()

    private fun newDatabase(): Database {
        val directory = Files.createTempDirectory("infoscry-schema")
        temporaryDirectories.add(directory)
        return Database(TestDatabases.emptyConfig(directory), maximumPoolSize = 2)
    }

    @AfterTest
    fun removeTemporaryDirectories() {
        temporaryDirectories.forEach { it.toFile().deleteRecursively() }
    }

    private fun count(database: Database, table: String): Int = database.read { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT count(*) FROM $table").use { rows ->
                rows.next()
                rows.getInt(1)
            }
        }
    }

    private fun tableNames(database: Database): List<String> = database.read { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT table_name FROM information_schema.tables WHERE table_schema = 'public'").use { rows ->
                buildList { while (rows.next()) add(rows.getString(1)) }
            }
        }
    }


    @Test
    fun `a fresh database gets the baseline at version one`() {
        newDatabase().use { database ->
            assertEquals(0, database.schemaVersion())

            SchemaMigrator(database).migrate()

            assertEquals(SchemaMigrator.SUPPORTED_VERSION, database.schemaVersion())
            assertEquals(9, SchemaMigrator.SUPPORTED_VERSION)
            assertEquals(SchemaMigrator.SUPPORTED_VERSION, count(database, "schema_version"), "one row per applied step")
        }
    }

    @Test
    fun `a database at an older version gets the later steps and keeps its rows`() {
        newDatabase().use { database ->
            SchemaMigrator(database).migrate(upTo = 1)
            assertEquals(1, database.schemaVersion())
            database.transaction { connection ->
                connection.createStatement().use {
                    it.executeUpdate(
                        "INSERT INTO collections (id, name, created_at, updated_at) " +
                            "VALUES ('kept', 'Kept', '2026-11-06T00:00:00Z', '2026-11-06T00:00:00Z')",
                    )
                }
            }

            SchemaMigrator(database).migrate()
            SchemaMigrator(database).migrate()

            assertEquals(SchemaMigrator.SUPPORTED_VERSION, database.schemaVersion())
            assertFalse("import_roots" in tableNames(database), "version 3 removes the import roots version 2 added")
            assertEquals(1, count(database, "collections"), "a step keeps what the database already holds")
        }
    }

    @Test
    fun `a database with import roots from version 2 loses only that list`() {
        newDatabase().use { database ->
            SchemaMigrator(database).migrate(upTo = 2)
            database.transaction { connection ->
                connection.createStatement().use {
                    it.executeUpdate("INSERT INTO import_roots (id, path, created_at, updated_at) VALUES ('r', '/srv/a', 'x', 'x')")
                }
            }

            SchemaMigrator(database).migrate()

            assertEquals(SchemaMigrator.SUPPORTED_VERSION, database.schemaVersion())
            assertFalse("import_roots" in tableNames(database))
        }
    }

    @Test
    fun `a version three database gains the image tables and keeps its rows with images off`() {
        newDatabase().use { database ->
            SchemaMigrator(database).migrate(upTo = 3)
            database.transaction { connection ->
                connection.createStatement().use {
                    it.executeUpdate(
                        "INSERT INTO collections (id, name, created_at, updated_at) " +
                            "VALUES ('kept', 'Kept', '2026-11-06T00:00:00Z', '2026-11-06T00:00:00Z')",
                    )
                    it.executeUpdate(
                        "INSERT INTO documents (id, collection_id, sha256, media_type, original_filename, original_path, " +
                            "size_bytes, status, created_at, updated_at) VALUES ('d', 'kept', 'h', 'application/pdf', " +
                            "'d.pdf', '/d.pdf', 1, 'COMPLETE', '2026-11-06T00:00:00Z', '2026-11-06T00:00:00Z')",
                    )
                }
            }

            SchemaMigrator(database).migrate(upTo = 6)
            SchemaMigrator(database).migrate(upTo = 6)

            assertEquals(6, database.schemaVersion())
            assertEquals(1, count(database, "collections"))
            assertEquals(1, count(database, "documents"))
            assertTrue(tableNames(database).containsAll(listOf("document_images", "image_extraction_checkpoints")))
            val mode = database.read { connection ->
                connection.createStatement().use { statement ->
                    statement.executeQuery("SELECT default_image_extraction FROM collections WHERE id = 'kept'").use { rows ->
                        rows.next()
                        rows.getString(1)
                    }
                }
            }
            assertEquals("OFF", mode)
            assertEquals(6, count(database, "schema_version"), "no step may be applied twice")
        }
    }

    @Test
    fun `the page-text caption source is allowed from version five and an earlier image row is kept`() {
        newDatabase().use { database ->
            SchemaMigrator(database).migrate(upTo = 4)
            database.transaction { connection ->
                connection.createStatement().use {
                    it.executeUpdate(
                        "INSERT INTO collections (id, name, created_at, updated_at) " +
                            "VALUES ('kept', 'Kept', '2026-11-06T00:00:00Z', '2026-11-06T00:00:00Z')",
                    )
                    it.executeUpdate(
                        "INSERT INTO documents (id, collection_id, sha256, media_type, original_filename, original_path, " +
                            "size_bytes, status, created_at, updated_at) VALUES ('d', 'kept', 'h', 'application/pdf', " +
                            "'d.pdf', '/d.pdf', 1, 'COMPLETE', '2026-11-06T00:00:00Z', '2026-11-06T00:00:00Z')",
                    )
                    it.executeUpdate(
                        "INSERT INTO document_images (document_id, unit_id, artifact_sha256, parent_unit_id, source_kind, " +
                            "artifact_relative_path, thumbnail_relative_path, media_type, width_px, height_px, caption, " +
                            "caption_source, created_at) VALUES ('d', 'u', '" + "a".repeat(64) + "', 'p', 'EMBEDDED', " +
                            "'images/a.png', 'images/thumbs/a.png', 'image/png', 10, 10, 'A harbour', 'ALT_TEXT', " +
                            "'2026-11-06T00:00:00Z')",
                    )
                }
            }

            SchemaMigrator(database).migrate()

            database.transaction { connection ->
                connection.createStatement().use {
                    assertEquals(
                        1,
                        it.executeUpdate("UPDATE document_images SET caption_source = 'PAGE_TEXT' WHERE unit_id = 'u'"),
                    )
                }
            }
            assertEquals(1, count(database, "document_images"))
        }
    }

    @Test
    fun `migration is idempotent on an already migrated database`() {
        newDatabase().use { database ->
            SchemaMigrator(database).migrate()
            SchemaMigrator(database).migrate()

            assertEquals(SchemaMigrator.SUPPORTED_VERSION, database.schemaVersion())
            assertEquals(SchemaMigrator.SUPPORTED_VERSION, count(database, "schema_version"), "no step may be applied twice")
        }
    }

    @Test
    fun `migration creates the core tables and exposes no collection in a new archive`() {
        newDatabase().use { database ->
            SchemaMigrator(database).migrate()

            val tables = tableNames(database)
            assertTrue(
                tables.containsAll(
                    listOf(
                        "schema_version",
                        "collections",
                        "documents",
                        "jobs",
                        "import_items",
                        "deletion_operations",
                        "document_deletion_targets",
                        "content_units",
                        "chunks",
                        "extraction_checkpoints",
                        "document_extractions",
                        "document_extraction_progress",
                        "document_chunking",
                        "llm_profiles",
                        "ocr_profiles",
                        "ocr_profile_revisions",
                        "app_defaults",
                        "collection_prompts",
                        "conversations",
                        "messages",
                        "model_calls",
                        "citations",
                        "usage_totals",
                        "tool_calls",
                        "evidence_ledger",
                        "request_eligibility",
                        "request_omissions",
                        "limit_events",
                    ),
                ),
                "missing tables, found $tables",
            )

            assertEquals(0, count(database, "collections"), "a new archive must expose no collection")
        }
    }

    @Test
    fun `the evidence ledger holds its excerpt and revision and the resolver lookup is indexed`() {
        newDatabase().use { database ->
            SchemaMigrator(database).migrate()

            val columns = database.read { connection ->
                connection.createStatement().use { statement ->
                    statement.executeQuery("SELECT column_name AS name FROM information_schema.columns WHERE table_name = 'evidence_ledger'").use { rows ->
                        buildList { while (rows.next()) add(rows.getString("name")) }
                    }
                }
            }
            assertTrue(columns.containsAll(listOf("excerpt", "revision_id")), "ledger provenance columns, found $columns")

            val plan = database.read { connection ->
                connection.createStatement().use { statement ->
                    // An empty table would always be scanned, so the planner is told to prefer any index.
                    statement.execute("SET enable_seqscan = off")
                    statement.executeQuery(
                        "EXPLAIN SELECT h.document_id FROM page_text_revisions p " +
                            "JOIN document_revisions h ON h.id = p.revision_id WHERE p.unit_id = 'unit' LIMIT 1",
                    ).use { rows -> buildList { while (rows.next()) add(rows.getString(1)) }.joinToString("; ") }
                }
            }
            assertTrue(plan.contains("page_text_revisions_unit"), "the citation-to-document resolver must not scan every page: $plan")
        }
    }


    @Test
    fun `a new database accepts NONE as a collection's engine`() {
        newDatabase().use { database ->
            SchemaMigrator(database).migrate()

            assertEquals(SchemaMigrator.SUPPORTED_VERSION, database.schemaVersion())
            val now = "2026-01-01T00:00:00Z"
            database.transaction { connection ->
                connection.createStatement().use { statement ->
                    statement.execute(
                        "INSERT INTO collections (id, name, ocr_languages, lifecycle, created_at, updated_at, " +
                            "ocr_engine) VALUES ('c1', 'Case', 'eng', 'ACTIVE', '$now', '$now', 'NONE')",
                    )
                }
            }
        }
    }

    private fun columnNames(database: Database, table: String): List<String> = database.read { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT column_name AS name FROM information_schema.columns WHERE table_name = '$table'").use { rows ->
                buildList { while (rows.next()) add(rows.getString("name")) }
            }
        }
    }

    private fun insertCorrectionsJob(database: Database) = database.transaction { connection ->
        connection.createStatement().use { statement ->
            statement.execute(
                "INSERT INTO jobs (id, collection_id, type, state, created_at, updated_at) " +
                    "VALUES ('j2', 'c1', 'CORRECTIONS', 'QUEUED', '2026-01-01T00:00:00Z', '2026-01-01T00:00:00Z')",
            )
        }
    }

    @Test
    fun `a page reading is stored whole or not at all`() {
        newDatabase().use { database ->
            SchemaMigrator(database).migrate()
            val now = "2026-01-01T00:00:00Z"
            database.transaction { connection ->
                connection.createStatement().use { statement ->
                    statement.execute(
                        "INSERT INTO collections (id, name, ocr_languages, lifecycle, created_at, updated_at) " +
                            "VALUES ('c1', 'Case', 'swe', 'ACTIVE', '$now', '$now')",
                    )
                    statement.execute(
                        "INSERT INTO documents (id, collection_id, sha256, media_type, original_filename, " +
                            "original_path, size_bytes, status, created_at, updated_at) VALUES ('d1', 'c1', 'abc', " +
                            "'text/plain', 'a.txt', '/tmp/a.txt', 3, 'QUEUED', '$now', '$now')",
                    )
                }
            }
            assertFailsWith<java.sql.SQLException> {
                database.transaction { connection ->
                    connection.createStatement().use { statement ->
                        statement.execute(
                            "INSERT INTO content_units (id, document_id, ordinal, locator_type, locator, extracted_text, " +
                                "search_text, created_at, updated_at, reading_extracted_text) VALUES ('u1', 'd1', 0, " +
                                "'TEXT', '{}', 'Spinnars', 'Spinnars', '$now', '$now', 'spinners')",
                        )
                    }
                }
            }
        }
    }

    @Test
    fun `migration refuses a database written by newer code`() {
        newDatabase().use { database ->
            SchemaMigrator(database).migrate()
            val future = SchemaMigrator.SUPPORTED_VERSION + 1
            database.transaction { connection ->
                connection.prepareStatement("INSERT INTO schema_version (version, applied_at) VALUES (?, ?)").use {
                    it.setInt(1, future)
                    it.setString(2, Instants.now())
                    it.executeUpdate()
                }
            }

            val failure = assertFailsWith<SchemaVersionTooNewException> {
                SchemaMigrator(database).migrate()
            }

            assertEquals(future, failure.found)
            assertEquals(SchemaMigrator.SUPPORTED_VERSION, failure.supported)
            assertTrue(
                failure.message!!.contains("$future") && failure.message!!.contains("${SchemaMigrator.SUPPORTED_VERSION}"),
                "message should name both versions, was ${failure.message}",
            )
        }
    }

    @Test
    fun `deleting a collection cascades documents and jobs but keeps deletion records`() {
        newDatabase().use { database ->
            SchemaMigrator(database).migrate()
            val now = "2026-01-01T00:00:00Z"
            database.transaction { connection ->
                connection.createStatement().use { statement ->
                    statement.execute(
                        "INSERT INTO collections (id, name, ocr_languages, lifecycle, created_at, updated_at) " +
                            "VALUES ('c1', 'Case', 'eng', 'ACTIVE', '$now', '$now')",
                    )
                    statement.execute(
                        "INSERT INTO documents (id, collection_id, sha256, media_type, original_filename, " +
                            "original_path, size_bytes, status, created_at, updated_at) VALUES ('d1', 'c1', 'abc', " +
                            "'application/pdf', 'a.pdf', '/tmp/a.pdf', 3, 'QUEUED', '$now', '$now')",
                    )
                    statement.execute(
                        "INSERT INTO jobs (id, type, state, created_at, updated_at) " +
                            "VALUES ('j1', 'IMPORT', 'QUEUED', '$now', '$now')",
                    )
                    statement.execute(
                        "INSERT INTO jobs (id, collection_id, type, state, created_at, updated_at) " +
                            "VALUES ('j2', 'c1', 'IMPORT', 'QUEUED', '$now', '$now')",
                    )
                    statement.execute(
                        "INSERT INTO import_items (id, job_id, item_key, source_path, outcome, created_at, updated_at) " +
                            "VALUES ('i1', 'j1', 'a.pdf', '/tmp/a.pdf', 'PENDING', '$now', '$now')",
                    )
                    statement.execute(
                        "INSERT INTO import_items (id, job_id, item_key, source_path, outcome, created_at, updated_at) " +
                            "VALUES ('i2', 'j2', 'b.pdf', '/tmp/b.pdf', 'PENDING', '$now', '$now')",
                    )
                    statement.execute(
                        "INSERT INTO deletion_operations (id, collection_id, collection_name, trash_basename, " +
                            "managed_originals_existed, phase, created_at, updated_at) VALUES ('op1', 'c1', 'Case', " +
                            "'trash-op1', 1, 'PREPARED', '$now', '$now')",
                    )
                }
            }

            database.transaction { connection ->
                connection.createStatement().use { statement ->
                    statement.execute("DELETE FROM collections WHERE id = 'c1'")
                }
            }

            assertEquals(0, count(database, "documents"))
            assertEquals(0, count(database, "collections"))
            assertEquals(1, count(database, "deletion_operations"))
            assertEquals(1, count(database, "jobs"))
            assertEquals(1, count(database, "import_items"))
            assertEquals("c1", database.read { connection ->
                connection.createStatement().use { statement ->
                    statement.executeQuery("SELECT collection_id FROM deletion_operations").use { rows ->
                        rows.next()
                        rows.getString(1)
                    }
                }
            })
        }
    }

    @Test
    fun `the OCR schema refuses values the application would reject`() {
        newDatabase().use { database ->
            SchemaMigrator(database).migrate()
            val now = "2026-09-30T07:00:00Z"

            // Every one of these is a value the store's own validation refuses, so the schema has to
            // refuse it too: nothing may be written around the application's rules.
            val refused = listOf(
                "INSERT INTO collections (id, name, ocr_languages, lifecycle, created_at, updated_at, " +
                    "ocr_engine) VALUES ('c1', 'Case', 'eng', 'ACTIVE', '$now', '$now', 'VISION')",
                "INSERT INTO collections (id, name, ocr_languages, lifecycle, created_at, updated_at, " +
                    "ocr_import_mode) VALUES ('c1', 'Case', 'eng', 'ACTIVE', '$now', '$now', 'IMPROVE_ALWAYS')",
                "INSERT INTO collections (id, name, ocr_languages, lifecycle, created_at, updated_at, " +
                    "ocr_external_page_limit) VALUES ('c1', 'Case', 'eng', 'ACTIVE', '$now', '$now', -1)",
                "INSERT INTO ocr_profile_revisions (revision_id, profile_id, sequence, provider, model, " +
                    "api_key_environment_variable, context_window, max_output_tokens, " +
                    "input_price_per_million, output_price_per_million, created_at) VALUES ('r1', 'p1', 1, " +
                    "'OPENAI_COMPATIBLE', 'model', 'sk-live-not-a-name', 32000, 4096, 0.0, 0.0, '$now')",
                "INSERT INTO ocr_profile_revisions (revision_id, profile_id, sequence, provider, model, " +
                    "context_window, max_output_tokens, input_price_per_million, " +
                    "output_price_per_million, created_at) VALUES ('r1', 'p1', 1, 'GEMINI', 'model', " +
                    "32000, 4096, 0.0, 0.0, '$now')",
                "INSERT INTO ocr_profile_revisions (revision_id, profile_id, sequence, provider, model, " +
                    "context_window, max_output_tokens, input_price_per_million, " +
                    "output_price_per_million, created_at) VALUES ('r1', 'p1', 1, 'OPENAI_COMPATIBLE', " +
                    "'model', 32000, 4096, -1.0, 0.0, '$now')",
                "INSERT INTO ocr_profile_revisions (revision_id, profile_id, sequence, provider, model, " +
                    "context_window, max_output_tokens, input_price_per_million, " +
                    "output_price_per_million, created_at) VALUES ('r1', 'p1', 0, 'OPENAI_COMPATIBLE', " +
                    "'model', 32000, 4096, 0.0, 0.0, '$now')",
            )
            refused.forEach { statement ->
                assertFailsWith<java.sql.SQLException>("the schema must refuse: $statement") {
                    database.transaction { connection ->
                        connection.createStatement().use { it.execute(statement) }
                    }
                }
            }
            assertEquals(0, count(database, "collections"))
            assertEquals(0, count(database, "ocr_profile_revisions"))
        }
    }

    @Test
    fun `the page table refuses a reference outside its root and a document owns its pages`() {
        newDatabase().use { database ->
            SchemaMigrator(database).migrate()
            val now = "2026-10-07T07:00:00Z"
            database.transaction { connection ->
                connection.createStatement().use { statement ->
                    listOf(
                        "INSERT INTO collections (id, name, ocr_languages, lifecycle, created_at, updated_at) " +
                            "VALUES ('c1', 'Case', 'eng', 'ACTIVE', '$now', '$now')",
                        "INSERT INTO documents (id, collection_id, sha256, media_type, original_filename, " +
                            "original_path, size_bytes, status, created_at, updated_at) VALUES ('d1', 'c1', " +
                            "'${"a".repeat(64)}', 'image/png', 'scan.png', '/tmp/scan.png', 42, 'COMPLETE', " +
                            "'$now', '$now')",
                        "INSERT INTO document_revisions (id, document_id, parent_revision_id, state, " +
                            "provenance, created_at) VALUES ('r1', 'd1', NULL, 'CANDIDATE', 'RESCAN', '$now')",
                        "INSERT INTO page_text_revisions (revision_id, ordinal, unit_id, locator, " +
                            "extracted_text, search_text, approval, created_at, source_image_root, " +
                            "source_image_relative_path, source_image_sha256, source_image_render_version) " +
                            "VALUES ('r1', 0, 'unit-0', '{\"type\":\"pdf_page\",\"page\":1}', 't', 't', " +
                            "'PENDING', '$now', 'ARTIFACTS', 'fp/pages/page-000001.png', '${"b".repeat(64)}', 1)",
                    ).forEach(statement::execute)
                }
            }

            assertFailsWith<java.sql.SQLException> {
                database.transaction { connection ->
                    connection.createStatement().use { statement ->
                        statement.execute(
                            "INSERT INTO page_text_revisions (revision_id, ordinal, unit_id, locator, " +
                                "extracted_text, search_text, approval, created_at, source_image_root, " +
                                "source_image_relative_path, source_image_sha256, source_image_render_version) " +
                                "VALUES ('r1', 1, 'unit-1', '{\"type\":\"pdf_page\",\"page\":2}', 't', 't', " +
                                "'PENDING', '$now', 'ARTIFACTS', '/abs/page.png', '${"d".repeat(64)}', 1)",
                        )
                    }
                }
            }
            assertEquals(1, count(database, "page_text_revisions"))

            database.transaction { connection ->
                connection.createStatement().use { statement -> statement.execute("DELETE FROM documents") }
            }
            assertEquals(0, count(database, "page_text_revisions"), "deleting a document must remove its pages")
        }
    }

    @Test
    fun `an OCR profile cannot reference a revision its own row does not own`() {
        newDatabase().use { database ->
            SchemaMigrator(database).migrate()
            val now = "2026-09-30T07:00:00Z"

            val failure = assertFailsWith<java.sql.SQLException> {
                database.transaction { connection ->
                    connection.createStatement().use { statement ->
                        statement.execute(
                            "INSERT INTO ocr_profiles (id, name, enabled, current_revision_id, created_at, " +
                                "updated_at) VALUES ('p1', 'Vision', 1, 'missing-revision', '$now', '$now')",
                        )
                    }
                }
            }

            // The profile's current revision is a real row or the transaction does not commit: a profile
            // that pointed at nothing would fail later, when a job tried to read its model.
            assertTrue(failure.message!!.contains("foreign key constraint"), "was ${failure.message}")
            assertEquals(0, count(database, "ocr_profiles"))
        }
    }

    /** Migration 028 is the evidence revision provenance column; the schema version moves with it. */
    @Test
    fun `version six keeps existing jobs and accepts the collection image rescan job`() {
        newDatabase().use { database ->
            SchemaMigrator(database).migrate(upTo = 5)
            database.transaction { connection ->
                connection.createStatement().use {
                    it.executeUpdate(
                        "INSERT INTO collections (id, name, created_at, updated_at) " +
                            "VALUES ('c', 'C', '2026-11-07T00:00:00Z', '2026-11-07T00:00:00Z')",
                    )
                    it.executeUpdate(
                        "INSERT INTO jobs (id, collection_id, type, state, created_at, updated_at) " +
                            "VALUES ('old', 'c', 'CORRECTIONS', 'COMPLETE', '2026-11-07T00:00:00Z', '2026-11-07T00:00:00Z')",
                    )
                }
            }

            SchemaMigrator(database).migrate(upTo = 6)
            SchemaMigrator(database).migrate(upTo = 6)

            assertEquals(6, database.schemaVersion())
            database.transaction { connection ->
                connection.createStatement().use {
                    it.executeUpdate(
                        "INSERT INTO jobs (id, collection_id, type, state, created_at, updated_at) " +
                            "VALUES ('new', 'c', 'IMAGE_RESCAN', 'QUEUED', '2026-11-07T00:00:00Z', '2026-11-07T00:00:00Z')",
                    )
                }
            }
            assertEquals(2, count(database, "jobs"))
        }
    }

    @Test
    fun `version seven adds the entity tables and keeps rows`() {
        newDatabase().use { database ->
            SchemaMigrator(database).migrate(upTo = 6)
            database.transaction { connection ->
                connection.createStatement().use {
                    it.executeUpdate(
                        "INSERT INTO collections (id, name, created_at, updated_at) " +
                            "VALUES ('c', 'C', '2026-12-06T00:00:00Z', '2026-12-06T00:00:00Z')",
                    )
                }
            }

            SchemaMigrator(database).migrate(upTo = 7)

            assertEquals(7, database.schemaVersion())
            assertEquals(9, SchemaMigrator.SUPPORTED_VERSION)
            assertEquals(1, count(database, "collections"))
            for (table in listOf("entity_extractions", "entities", "entity_redirects", "entity_mentions", "entity_relations", "entity_identity_proposals")) {
                assertEquals(0, count(database, table))
            }
            database.transaction { connection ->
                connection.createStatement().use {
                    it.executeQuery("SELECT default_entity_profile_id FROM collections WHERE id = 'c'").use { rows ->
                        assertTrue(rows.next())
                        assertEquals(null, rows.getString(1))
                    }
                    it.executeUpdate(
                        "INSERT INTO jobs (id, collection_id, type, state, created_at, updated_at) " +
                            "VALUES ('e', 'c', 'ENTITY_EXTRACTION', 'QUEUED', '2026-12-06T00:00:00Z', '2026-12-06T00:00:00Z')",
                    )
                }
            }
        }
    }

    @Test
    fun `version seven populated entity claims and extraction survive ontology migrations`() {
        newDatabase().use { database ->
            SchemaMigrator(database).migrate(upTo = 7)
            database.transaction { connection ->
                connection.createStatement().use { statement ->
                    statement.executeUpdate(
                        "INSERT INTO collections (id, name, created_at, updated_at) VALUES " +
                            "('c', 'C', '2026-12-06T00:00:00Z', '2026-12-06T00:00:00Z')",
                    )
                    statement.executeUpdate(
                        "INSERT INTO documents (id, collection_id, sha256, media_type, original_filename, original_path, " +
                            "size_bytes, status, created_at, updated_at) VALUES " +
                            "('d', 'c', 'hash', 'text/plain', 'd.txt', '/d.txt', 1, 'COMPLETE', " +
                            "'2026-12-06T00:00:00Z', '2026-12-06T00:00:00Z')",
                    )
                    statement.executeUpdate(
                        "INSERT INTO entities (id, collection_id, type, display_name, created_at, updated_at) VALUES " +
                            "('entity-old', 'c', 'PERSON', 'Anna', '2026-12-06T00:00:00Z', '2026-12-06T00:00:00Z')",
                    )
                    statement.executeUpdate(
                        "INSERT INTO entity_mentions (id, collection_id, document_id, unit_id, text_sha256, schema_version, " +
                            "position, type, name, match_key, redacted, excerpt, entity_id, status, reviewed_at, created_at, updated_at) VALUES " +
                            "('mention-old', 'c', 'd', 'unit-old', '${"a".repeat(64)}', 1, 0, 'PERSON', 'Anna', 'anna', 0, " +
                            "'Anna', 'entity-old', 'CONFIRMED', '2026-12-06T00:00:00Z', '2026-12-06T00:00:00Z', '2026-12-06T00:00:00Z')",
                    )
                    statement.executeUpdate(
                        "INSERT INTO entity_extractions (collection_id, document_id, unit_id, text_sha256, schema_version, profile_id, " +
                            "model, outcome, answer_json, created_at, updated_at) VALUES " +
                            "('c', 'd', 'unit-old', '${"a".repeat(64)}', 1, 'profile-old', 'model-old', 'DONE', '{\"claims\":1}', " +
                            "'2026-12-06T00:00:00Z', '2026-12-06T00:00:00Z')",
                    )
                }
            }

            SchemaMigrator(database).migrate()
            SchemaMigrator(database).migrate()

            assertEquals(9, database.schemaVersion())
            database.read { connection ->
                connection.createStatement().use { statement ->
                    statement.executeQuery(
                        "SELECT id, entity_id, status, schema_version, properties FROM entity_mentions WHERE id = 'mention-old'",
                    ).use { rows ->
                        assertTrue(rows.next())
                        assertEquals("mention-old", rows.getString("id"))
                        assertEquals("entity-old", rows.getString("entity_id"))
                        assertEquals("CONFIRMED", rows.getString("status"))
                        assertEquals("1", rows.getString("schema_version"))
                        assertEquals("[]", rows.getString("properties"))
                    }
                    statement.executeQuery(
                        "SELECT outcome, profile_id, model, answer_json, schema_version, ontology FROM entity_extractions " +
                            "WHERE unit_id = 'unit-old' AND text_sha256 = '${"a".repeat(64)}' AND schema_version = '1'",
                    ).use { rows ->
                        assertTrue(rows.next())
                        assertEquals("DONE", rows.getString("outcome"))
                        assertEquals("profile-old", rows.getString("profile_id"))
                        assertEquals("model-old", rows.getString("model"))
                        assertEquals("{\"claims\":1}", rows.getString("answer_json"))
                        assertEquals("1", rows.getString("schema_version"))
                        assertEquals("[]", rows.getString("ontology"))
                        assertFalse(rows.next(), "the extraction's composite key remains stable")
                    }
                    statement.executeQuery("SELECT ontology_json FROM collections WHERE id = 'c'").use { rows ->
                        assertTrue(rows.next())
                        assertEquals("[]", rows.getString(1))
                    }
                }
            }
        }
    }

    @Test
    fun `sql splitting keeps quoted semicolons and drops comments`() {
        val script = """
            -- the default collection; inserted once
            CREATE TABLE a (name TEXT NOT NULL DEFAULT 'x;y');
            CREATE TABLE b (
                id TEXT NOT NULL -- trailing comment; still a comment
            );
        """.trimIndent()

        val statements = splitSqlStatements(script)

        assertEquals(2, statements.size)
        assertEquals("CREATE TABLE a (name TEXT NOT NULL DEFAULT 'x;y')", statements[0])
        assertTrue(statements[1].startsWith("CREATE TABLE b ("), "was ${statements[1]}")
        assertTrue(statements[1].contains("id TEXT NOT NULL"), "was ${statements[1]}")
        assertTrue(statements[1].endsWith(")"), "was ${statements[1]}")
        assertFalse(statements.any { it.contains("--") }, "comments must be stripped")
    }
}

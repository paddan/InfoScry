package infoscry.entity

import infoscry.domain.CollectionId
import infoscry.storage.CollectionStore
import infoscry.storage.Database
import infoscry.storage.EntityStore
import infoscry.storage.SchemaMigrator
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals

class OntologySettingsTest {
    private val directory = Files.createTempDirectory("infoscry-ontology")
    private val database = Database(directory.resolve("state.db"))
    private lateinit var store: EntityStore
    private var collection = CollectionId("unset")

    @BeforeTest fun open() {
        SchemaMigrator(database).migrate()
        store = EntityStore(database)
        collection = CollectionStore(database).create("Ontology").id
    }

    @AfterTest fun close() { database.close(); directory.toFile().deleteRecursively() }

    @Test fun `ontology settings round trip and share collection version`() {
        val before = store.ontology(collection)
        assertEquals(emptyList(), before.types)
        val definitions = listOf(OntologyType("PERSON", "People", listOf(OntologyProperty("HEIGHT", "NUMBER", "cm"))))
        val after = store.setOntology(collection, definitions, before.version)
        assertEquals(definitions, after.types)
        assertNotEquals(before.version, after.version)
        assertEquals(after, store.ontology(collection))
    }

    @Test fun `stale ontology edit conflicts and identical edit is a no-op`() {
        val initial = store.ontology(collection)
        val types = listOf(OntologyType("CASE", "Cases", emptyList()))
        val changed = store.setOntology(collection, types, initial.version)
        assertEquals(changed, store.setOntology(collection, types, initial.version))
        assertFailsWith<Exception> { store.setOntology(collection, emptyList(), initial.version) }
    }

    @Test fun `definition order and choice order canonicalize without a version bump`() {
        val initial = store.ontology(collection)
        val first = listOf(
            OntologyType("ZZ", "Last", listOf(OntologyProperty("z", "CHOICE", options = listOf("b", "a")))),
            OntologyType("AA", "First", listOf(OntologyProperty("b", "TEXT"), OntologyProperty("a", "DATE"))),
        )
        val saved = store.setOntology(collection, first, initial.version)
        val reordered = store.setOntology(collection, first.reversed().map { it.copy(properties = it.properties.reversed().map { p -> p.copy(options = p.options.reversed()) }) }, initial.version)
        assertEquals(saved.version, reordered.version)
        assertEquals(listOf("AA", "ZZ"), reordered.types.map { it.name })
        assertEquals(listOf("a", "b"), reordered.types.last().properties.single().options)
    }

    @Test fun `definitions of one collection stay out of another`() {
        val other = CollectionStore(database).create("Other").id
        val types = listOf(OntologyType("CASE", "Cases", listOf(OntologyProperty("weight", "NUMBER", "kg"))))
        store.setOntology(collection, types, store.ontology(collection).version)
        assertEquals(emptyList(), store.ontology(other).types)
        assertEquals(true, store.knowsType(collection, EntityType.valueOf("CASE")))
        assertEquals(false, store.knowsType(other, EntityType.valueOf("CASE")))
    }

    @Test fun `names and choices differing only in case are ambiguous`() {
        assertFailsWith<IllegalArgumentException> {
            validateOntology(listOf(OntologyType("CASE", "x", listOf(OntologyProperty("weight", "TEXT"), OntologyProperty("Weight", "TEXT")))))
        }
        assertFailsWith<IllegalArgumentException> {
            validateOntology(listOf(OntologyType("CASE", "x", listOf(OntologyProperty("color", "CHOICE", options = listOf("Red", "red"))))))
        }
        assertFailsWith<IllegalArgumentException> {
            validateOntology(listOf(OntologyType("CASE", "x", listOf(OntologyProperty("color", "CHOICE", options = listOf("red", " red"))))))
        }
    }

    @Test fun `ontology rejects ambiguous and malformed definitions`() {
        assertFailsWith<IllegalArgumentException> { validateOntology(listOf(OntologyType("lower", "x", emptyList()))) }
        assertFailsWith<IllegalArgumentException> {
            validateOntology(listOf(OntologyType("CASE", "x", listOf(OntologyProperty("VALUE", "CHOICE")))))
        }
    }
}

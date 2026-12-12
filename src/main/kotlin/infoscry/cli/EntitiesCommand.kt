package infoscry.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.findObject
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.int
import infoscry.domain.JobState
import infoscry.server.ApiJson
import infoscry.server.StartEntityExtractionRequest
import kotlinx.coroutines.runBlocking

/**
 * `infoscry collection entities …` — people, places and events extracted from a collection.
 *
 * Thin over the same routes the web UI uses: extraction runs as a server job, and a repeated `extract` answers with
 * the run already covering it.
 */
class EntitiesCommand : CliktCommand(name = "entities") {

    init {
        subcommands(ExtractEntitiesCommand(), ListEntitiesCommand())
    }

    override fun run() {
        // Each subcommand reads its own arguments.
    }
}

/**
 * `infoscry collection entities extract <collection> [--profile <id>] [--again] [--max-units <n>] [--wait]`.
 *
 * Without `--profile` the collection default is used; without `--max-units` every unit that needs reading is approved.
 */
class ExtractEntitiesCommand : CliktCommand(name = "extract") {

    private val collection by argument("collection", help = "The collection's name or id")

    private val profile by option("--profile", help = "The LLM profile to extract with; by default the collection's")

    private val again by option("--again", help = "Read units again that already have a current extraction").flag()

    private val maxUnits by option("--max-units", help = "Send at most this many units").int()

    private val waitFlag by option("--wait", help = "Wait for the extraction to finish").flag()

    private val parentOptions by findObject<CliOptions>()

    override fun run() {
        resolveOptions(parentOptions, false, null)
        try {
            CliSession.connect().use { session ->
                runBlocking {
                    val profileId = profile ?: session.entitySettings(collection).defaultProfileId
                        ?: throw CliFailure("the collection has no default extraction profile; pass --profile <id>")
                    val census = session.entityCensus(collection, profileId, again)
                    val approved = maxUnits ?: census.toRead
                    if (approved < 1) {
                        echo("Nothing to read: ${census.current} ${units(census.current)} already have a current extraction.")
                        return@runBlocking
                    }
                    val job = session.startEntityExtraction(collection, StartEntityExtractionRequest(profileId, again, approved))
                    val sent = minOf(approved, census.toRead)
                    echo("Started extraction job ${job.id.value}: up to $sent ${units(sent)} with $profileId.")
                    if (waitFlag) {
                        val done = awaitTerminalJob({ session.job(job.id) }, "extraction")
                        echo("Extraction job ${job.id.value} ended: ${done.state.name}${done.errorCode?.let { " ($it)" } ?: ""}.")
                        if (done.state != JobState.COMPLETE) throw CliFailure("the extraction did not complete")
                    }
                }
            }
        } catch (failure: CliFailure) {
            throw failure
        } catch (failure: Exception) {
            throw CliFailure(failure.message ?: "the extraction could not be started", failure)
        }
    }

    private fun units(n: Int) = if (n == 1) "unit" else "units"
}

/** `infoscry collection entities list <collection> [--type <t>] [--name <s>]` — `name<TAB>type<TAB>counts` per entity. */
class ListEntitiesCommand : CliktCommand(name = "list") {

    private val collection by argument("collection", help = "The collection's name or id")

    private val type by option("--type", help = "A core or collection-defined entity type")

    private val name by option("--name", help = "Only names containing this")

    private val jsonFlag by option("--json", help = JSON_HELP).flag()

    private val parentOptions by findObject<CliOptions>()

    override fun run() {
        val options = resolveOptions(parentOptions, jsonFlag, null)
        try {
            CliSession.connect().use { session ->
                val page = runBlocking { session.listEntities(collection, type?.uppercase(), name, LIMIT) }
                if (options.json) {
                    echo(ApiJson.encodeToString(page))
                } else {
                    page.rows.forEach { row ->
                        val counts = buildList {
                            add("${row.mentions} ${if (row.mentions == 1) "mention" else "mentions"}")
                            add("${row.documents} ${if (row.documents == 1) "document" else "documents"}")
                            if (row.toReview > 0) add("${row.toReview} to review")
                        }
                        // Written raw: a terminal-formatting echo would expand the tabs a script splits on.
                        writeStdout((listOf(row.displayName, row.type.name) + counts).joinToString("\t") + "\n")
                    }
                    if (page.total > page.rows.size) echo("… ${page.total - page.rows.size} more; narrow with --type or --name.", err = true)
                }
            }
        } catch (failure: Exception) {
            throw CliFailure(failure.message ?: "the entities could not be listed", failure)
        }
    }

    private companion object {
        const val LIMIT = 200
    }
}

package demo.triage

import com.google.adk.kt.agents.Context
import com.google.adk.kt.annotations.ExperimentalWorkflowApi
import com.google.adk.kt.apps.App
import com.google.adk.kt.events.Event
import com.google.adk.kt.types.Content
import com.google.adk.kt.workflow.DynamicNodeFailedException
import com.google.adk.kt.workflow.Start
import com.google.adk.kt.workflow.node
import com.google.adk.kt.workflow.workflow
import java.time.DateTimeException
import java.util.logging.Logger
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

private val logger = Logger.getLogger("demo.triage.TriageWorkflow")
private val priorities = setOf("High", "Normal", "Low", "Needs info")

internal data class TriageEntry(
    val explanation: String,
    val priority: String,
    val priorityReason: String,
    val nextAction: String,
)

internal data class CoverageCheck(
    val entries: Map<Long, TriageEntry>,
    val feedback: List<String>,
) {
    val passed: Boolean get() = feedback.isEmpty()
}

internal data class RevisionFixture(val batchJson: String, val draft: String)

@OptIn(ExperimentalWorkflowApi::class)
internal fun triageApp(fixture: RevisionFixture? = null): App {
    val triage = node<Content, Content>("triage", rerunOnResume = true) { context, userMessage ->
        val report = runTriage(context, userMessage, fixture)
        emit(Event(content = report))
        report
    }
    val graph = workflow("issue_triage") { chain(Start, triage) }
    val appName = if (fixture == null) "issue_triage" else "issue_triage_fixture"
    return App(appName = appName, rootNode = graph)
}

@OptIn(ExperimentalWorkflowApi::class)
private suspend fun runTriage(context: Context, userMessage: Content, fixture: RevisionFixture?): Content {
    val firstDraft = if (fixture != null) {
        fixture.draft
    } else {
        try {
            (context.runNode(IssueTriageAgent.rootAgent, nodeInput = userMessage, runId = "draft") as? String).orEmpty()
        } catch (failure: DynamicNodeFailedException) {
            logger.warning("Draft agent failed (${failure.error.javaClass.simpleName}).")
            ""
        }
    }

    val batchJson = fixture?.batchJson ?: context.state[ISSUE_BATCH_STATE_KEY] as? String
        ?: return Content.fromText("model", "**Retrieval failed.** The GitHub tool supplied no issue batch for this run.")
    val batch = try {
        parseIssueBatch(batchJson)
    } catch (failure: Exception) {
        when (failure) {
            is IllegalArgumentException, is DateTimeException, is NoSuchElementException ->
                return Content.fromText("model", "**Retrieval failed.** The saved GitHub issue batch was unreadable.")
            else -> throw failure
        }
    }
    val isFixture = fixture != null
    if (batch.retrievalStatus == RetrievalStatus.FAILED || batch.issues.isEmpty()) {
        return renderReport(batch, CoverageCheck(emptyMap(), emptyList()), isFixture)
    }

    val firstCheck = checkCoverage(batch, firstDraft)
    logCoverage("First draft", batch, firstCheck)
    if (firstCheck.passed) return renderReport(batch, firstCheck, isFixture)

    val revisionInput = Content.fromText("user", buildJsonObject {
        put("issueBatch", batch.toJson())
        put("firstDraft", firstDraft)
        put("feedback", JsonArray(firstCheck.feedback.map(::JsonPrimitive)))
    }.toString())
    val revisedDraft = try {
        (context.runNode(IssueTriageAgent.revisionAgent, nodeInput = revisionInput, runId = "revision") as? String).orEmpty()
    } catch (failure: DynamicNodeFailedException) {
        logger.warning("Revision agent failed (${failure.error.javaClass.simpleName}).")
        return renderReport(batch, firstCheck, isFixture, "Gemini could not complete the revision.")
    }

    val revisionCheck = checkCoverage(batch, revisedDraft)
    logCoverage("Revision", batch, revisionCheck)
    return if (revisionCheck.entries.size >= firstCheck.entries.size) {
        renderReport(batch, revisionCheck, isFixture)
    } else {
        renderReport(batch, firstCheck, isFixture, "Showing the first draft's verified entries after the revision lost coverage.")
    }
}

internal fun checkCoverage(batch: IssueBatch, draft: String): CoverageCheck {
    val items = try {
        (Json.parseToJsonElement(draft) as? JsonObject)?.get("entries") as? JsonArray
    } catch (_: SerializationException) {
        null
    } ?: return CoverageCheck(emptyMap(), listOf("Return a JSON object with an entries array."))

    val expected = batch.issues.associateBy { it.getValue("id").jsonPrimitive.long }
    val feedback = mutableListOf<String>()
    val entriesById = mutableMapOf<Long, MutableList<JsonObject>>()
    for ((index, rawEntry) in items.withIndex()) {
        val entry = rawEntry as? JsonObject
        val id = (entry?.get("issueId") as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
        if (entry == null || id == null) {
            feedback += "Entry ${index + 1} must include a numeric issueId."
            continue
        }
        entriesById.getOrPut(id) { mutableListOf() }.add(entry)
    }

    val verified = mutableMapOf<Long, TriageEntry>()
    for ((id, issue) in expected) {
        val number = issue.getValue("number").jsonPrimitive.int
        val entries = entriesById[id].orEmpty()
        when (entries.size) {
            0 -> feedback += "Issue #$number is missing. Add a triage entry using the fetched issue data."
            1 -> {
                val entry = readTriageEntry(entries.single())
                if (entry == null) {
                    feedback += "Issue #$number needs an explanation, a valid priority, a priorityReason, and a nextAction."
                } else {
                    verified[id] = entry
                }
            }
            else -> feedback += "Issue #$number appears ${entries.size} times. Keep exactly one entry."
        }
    }
    for (id in entriesById.keys - expected.keys) {
        feedback += "Remove all entries for unknown issue ID $id."
    }
    return CoverageCheck(verified, feedback)
}

private fun readTriageEntry(entry: JsonObject): TriageEntry? {
    val explanation = entry.nonBlankText("explanation") ?: return null
    val priority = entry.nonBlankText("priority")?.takeIf { it in priorities } ?: return null
    val priorityReason = entry.nonBlankText("priorityReason") ?: return null
    val nextAction = entry.nonBlankText("nextAction") ?: return null
    return TriageEntry(explanation, priority, priorityReason, nextAction)
}

private fun JsonObject.nonBlankText(key: String): String? =
    (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }

private fun logCoverage(stage: String, batch: IssueBatch, check: CoverageCheck) {
    val summary = "$stage coverage for ${batch.repo}: ${check.entries.size} of ${batch.issues.size} issues triaged."
    logger.info((listOf(summary) + check.feedback).joinToString(" "))
}

private fun renderReport(
    batch: IssueBatch,
    check: CoverageCheck,
    isFixture: Boolean,
    revisionNote: String? = null,
): Content = Content.fromText("model", buildString {
    appendLine("# Triage for `${batch.repo}`")
    appendLine()
    if (isFixture) appendLine("**Source** Saved revision fixture")
    appendLine("**Window (UTC)** `${batch.windowStart}` to `${batch.windowEnd}`")
    appendLine()
    if (batch.retrievalStatus == RetrievalStatus.FAILED) {
        appendLine("**Retrieval failed.** ${batch.error ?: "GitHub could not supply the issue batch."}")
        return@buildString
    }
    appendLine("**Coverage** ${check.entries.size} of ${batch.issues.size} issues triaged")
    if (!check.passed) {
        appendLine()
        appendLine("**Report incomplete.**")
        revisionNote?.let { appendLine(it) }
        check.feedback.forEach { appendLine("- $it") }
    } else if (batch.issues.isEmpty()) {
        appendLine()
        appendLine("No issues matched this window.")
    }
    for (issue in batch.issues) {
        val entry = check.entries[issue.getValue("id").jsonPrimitive.long] ?: continue
        val number = issue.getValue("number").jsonPrimitive.int
        val url = issue.getValue("html_url").jsonPrimitive.content
        val state = issue.getValue("state").jsonPrimitive.content
        appendLine()
        appendLine("### [#$number]($url) · $state")
        appendLine()
        appendLine(entry.explanation)
        appendLine()
        appendLine("- **Priority** ${entry.priority} — ${entry.priorityReason}")
        appendLine("- **Next action** ${entry.nextAction}")
    }
})

internal fun loadRevisionFixture(): RevisionFixture {
    val text = requireNotNull(RevisionFixture::class.java.getResourceAsStream("/demo/triage/revision-fixture.json"))
        .bufferedReader().use { it.readText() }
    val fixture = Json.parseToJsonElement(text).jsonObject
    val omittedId = fixture.getValue("omitIssueId").jsonPrimitive.long
    val entries = fixture.getValue("draft").jsonObject.getValue("entries").jsonArray
    val incompleteEntries = entries.filterNot { it.jsonObject.getValue("issueId").jsonPrimitive.long == omittedId }
    check(incompleteEntries.size == entries.size - 1) { "The fixture must omit exactly one issue from its draft." }
    val draft = buildJsonObject { put("entries", JsonArray(incompleteEntries)) }
    return RevisionFixture(fixture.getValue("issueBatch").toString(), draft.toString())
}

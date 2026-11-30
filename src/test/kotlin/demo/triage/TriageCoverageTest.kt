package demo.triage

import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class TriageCoverageTest {
    private val end = Instant.parse("2026-11-30T00:00:00Z")
    private val batch = IssueBatch(
        repo = "octocat/Hello-World",
        windowStart = end.minus(7, ChronoUnit.DAYS),
        windowEnd = end,
        issues = listOf(issue(5_000_000_041, 41), issue(5_000_000_042, 42)),
        retrievalStatus = RetrievalStatus.COMPLETE,
    )

    @Test
    fun acceptsOneEntryPerIssueInAnyOrder() {
        val result = checkCoverage(batch, draft(entry(5_000_000_042), entry(5_000_000_041)))

        assertTrue(result.passed)
        assertEquals(setOf(5_000_000_041L, 5_000_000_042L), result.entries.keys)
    }

    @Test
    fun reportsMissingDuplicateAndUnknownIds() {
        val duplicate = entry(5_000_000_041)
        val result = checkCoverage(batch, draft(duplicate, duplicate, entry(99)))

        assertFalse(result.passed)
        assertTrue(result.entries.isEmpty())
        assertEquals(
            listOf(
                "Issue #41 appears 2 times. Keep exactly one entry.",
                "Issue #42 is missing. Add a triage entry using the fetched issue data.",
                "Remove all entries for unknown issue ID 99.",
            ),
            result.feedback,
        )
    }

    @Test
    fun rejectsMalformedDraftsAndAJsonArrayAtTheTopLevel() {
        for (text in listOf("{", "[]", "[${draft(entry(5_000_000_041))}]")) {
            val result = checkCoverage(batch, text)

            assertEquals(listOf("Return a JSON object with an entries array."), result.feedback)
            assertTrue(result.entries.isEmpty())
        }
    }

    @Test
    fun rejectsAnInvalidPriorityAndKeepsTheOtherVerifiedEntry() {
        val result = checkCoverage(batch, draft(entry(5_000_000_041), entry(5_000_000_042, priority = "Urgent")))

        assertFalse(result.passed)
        assertEquals(setOf(5_000_000_041L), result.entries.keys)
        assertTrue(result.feedback.single().contains("Issue #42 needs"))
    }

    @Test
    fun acceptsAnEmptyDraftForAnEmptyBatch() {
        val result = checkCoverage(batch.copy(issues = emptyList()), draft())

        assertTrue(result.passed)
        assertTrue(result.entries.isEmpty())
    }

    @Test
    fun fixtureOmitsOneDraftEntryAndPreservesAllThreeFetchedIssues() {
        val fixture = loadRevisionFixture()
        val savedBatch = parseIssueBatch(fixture.batchJson)
        val result = checkCoverage(savedBatch, fixture.draft)

        assertEquals(3, savedBatch.issues.size)
        assertEquals(2, result.entries.size)
        assertEquals(
            listOf("Issue #11794 is missing. Add a triage entry using the fetched issue data."),
            result.feedback,
        )
    }

    private fun issue(id: Long, number: Int) = buildJsonObject {
        put("id", id)
        put("number", number)
    }

    private fun draft(vararg entries: String): String = """{"entries":[${entries.joinToString(",")}]}"""

    private fun entry(id: Long, priority: String = "Normal"): String = buildJsonObject {
        put("issueId", id)
        put("explanation", "The report describes a login problem.")
        put("priority", priority)
        put("priorityReason", "Login may be blocked.")
        put("nextAction", "Request reproduction steps.")
    }.toString()
}

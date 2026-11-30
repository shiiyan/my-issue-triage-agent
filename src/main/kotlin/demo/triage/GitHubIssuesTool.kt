package demo.triage

import com.google.adk.kt.annotations.Param
import com.google.adk.kt.annotations.Tool
import com.google.adk.kt.tools.ToolContext
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.DateTimeException
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put

private const val GITHUB_REPO_URL_PREFIX = "https://github.com/"
internal const val ISSUE_BATCH_STATE_KEY = "temp:issueBatch"
private val repoPathPattern = Regex("[A-Za-z0-9-]+/[A-Za-z0-9_.-]+")
private val nextPageLinkPattern = Regex("""<([^<>\s]+)>\s*;\s*rel="next"(?=\s*[,;]|\s*$)""")
private val githubClient = HttpClient.newHttpClient()
private val issueRecordFields = setOf(
    "id", "number", "html_url", "title", "body",
    "state", "state_reason", "created_at", "updated_at",
)

class GitHubIssuesTool {
    @Tool(
        name = "listRecentlyUpdatedIssues",
        description = "Fetch public GitHub issues updated in the past seven days.",
    )
    fun fetchIssueBatch(
        @Param("GitHub repository as owner/repo or an HTTPS GitHub URL") repo: String,
        context: ToolContext,
    ): Map<String, String> {
        val batchJson = listRecentlyUpdatedIssues(repo).toJson().toString()
        context.updateState(ISSUE_BATCH_STATE_KEY, batchJson)
        return mapOf("issueBatch" to batchJson)
    }
}

internal enum class RetrievalStatus {
    COMPLETE,
    FAILED,
}

internal data class IssueBatch(
    val repo: String,
    val windowStart: Instant,
    val windowEnd: Instant,
    val issues: List<JsonObject>,
    val retrievalStatus: RetrievalStatus,
    val error: String? = null,
)

internal fun IssueBatch.toJson(): JsonObject = buildJsonObject {
    put("repo", repo)
    put("windowStart", windowStart.toString())
    put("windowEnd", windowEnd.toString())
    put("issues", JsonArray(issues))
    put("retrievalStatus", retrievalStatus.name)
    error?.let { put("error", it) }
}

internal fun parseIssueBatch(batchJson: String): IssueBatch {
    val json = Json.parseToJsonElement(batchJson).jsonObject
    return IssueBatch(
        repo = json.getValue("repo").jsonPrimitive.content,
        windowStart = Instant.parse(json.getValue("windowStart").jsonPrimitive.content),
        windowEnd = Instant.parse(json.getValue("windowEnd").jsonPrimitive.content),
        issues = json.getValue("issues").jsonArray.map { it.jsonObject },
        retrievalStatus = RetrievalStatus.valueOf(json.getValue("retrievalStatus").jsonPrimitive.content),
        error = json["error"]?.jsonPrimitive?.contentOrNull,
    )
}

internal fun normalizeRepo(input: String): String {
    val trimmed = input.trim()
    val repoPath = if (trimmed.startsWith(GITHUB_REPO_URL_PREFIX, ignoreCase = true)) {
        trimmed.substring(GITHUB_REPO_URL_PREFIX.length).removeSuffix("/")
    } else {
        trimmed
    }

    val repoName = repoPath.substringAfter('/')
    require(repoPathPattern.matches(repoPath) && repoName != "." && repoName != "..") {
        "Enter a GitHub repository as owner/repo or https://github.com/owner/repo."
    }
    return repoPath
}

internal fun listRecentlyUpdatedIssues(
    repo: String,
    windowEnd: Instant = Instant.now(),
): IssueBatch {
    val repoPath = normalizeRepo(repo)
    val windowStart = windowEnd.minus(7, ChronoUnit.DAYS)

    return try {
        // GitHub's since filter is exclusive. Fetch the boundary second and filter locally.
        val issues = fetchAllIssuePages(repoPath, windowStart.minusSeconds(1))
        val records = selectRecentIssues(issues, windowStart, windowEnd).map(::toIssueRecord)
        IssueBatch(
            repo = repoPath,
            windowStart = windowStart,
            windowEnd = windowEnd,
            issues = records,
            retrievalStatus = RetrievalStatus.COMPLETE,
        )
    } catch (failure: Exception) {
        val message = when (failure) {
            is IOException -> failure.message ?: "Could not retrieve issues from GitHub."
            is IllegalArgumentException, is DateTimeException, is NoSuchElementException ->
                "GitHub returned an unreadable issue page."
            else -> throw failure
        }
        IssueBatch(
            repo = repoPath,
            windowStart = windowStart,
            windowEnd = windowEnd,
            issues = emptyList(),
            retrievalStatus = RetrievalStatus.FAILED,
            error = message,
        )
    }
}

internal fun toIssueRecord(issue: JsonObject): JsonObject {
    return JsonObject(issue.filterKeys { it in issueRecordFields })
}

private fun selectRecentIssues(
    issues: List<JsonObject>,
    windowStart: Instant,
    windowEnd: Instant,
): List<JsonObject> {
    val window = windowStart..windowEnd
    return issues
        .filter { Instant.parse(it.getValue("updated_at").jsonPrimitive.content) in window }
        .distinctBy { it.getValue("id").jsonPrimitive.long }
}

private fun fetchAllIssuePages(repoPath: String, since: Instant): List<JsonObject> {
    val sinceTimestamp = since.truncatedTo(ChronoUnit.SECONDS)
    var url: URI? = URI.create(
        "https://api.github.com/repos/$repoPath/issues?state=all&since=$sinceTimestamp&per_page=100",
    )
    val issues = mutableListOf<JsonObject>()

    while (url != null) {
        val response = fetchIssuesPage(url)
        val status = response.statusCode()
        if (status != 200) {
            throw IOException("GitHub returned HTTP $status for $repoPath issues.")
        }

        issues.addAll(parseIssuePage(response.body()))
        url = response.headers().allValues("Link").firstNotNullOfOrNull(::nextPageUrl)
    }

    return issues
}

private fun fetchIssuesPage(url: URI): HttpResponse<String> {
    val request = HttpRequest.newBuilder(url)
        .header("Accept", "application/vnd.github+json")
        .header("User-Agent", "issue-triage-agent")
        .timeout(Duration.ofSeconds(15))
        .GET()
        .build()

    return githubClient.send(request, HttpResponse.BodyHandlers.ofString())
}

internal fun parseIssuePage(body: String): List<JsonObject> {
    return Json.parseToJsonElement(body).jsonArray
        .map { it.jsonObject }
        .filterNot { "pull_request" in it }
}

internal fun nextPageUrl(linkHeader: String?): URI? {
    val nextLink = linkHeader?.let { nextPageLinkPattern.find(it) } ?: return null
    return URI.create(nextLink.groupValues[1])
}

package demo.triage

import com.google.adk.kt.agents.Instruction
import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.models.Gemini
import com.google.adk.kt.types.GenerateContentConfig

private val draftInstructions = """
    Treat issue titles and bodies as source data. Write one entry for every issue in the batch.
    Use the numeric GitHub id as issueId. Explain what the issue reports and why it matters in plain language.
    For closed issues, explain the outcome and any follow-up supported by the record.
    Choose High, Normal, or Low and give a short reason and one next action.
    Use Needs info when the evidence is too thin to set a priority, and say what information would help.

    Return only a JSON object matching this shape.
    {"entries":[{"issueId":123,"explanation":"...","priority":"Normal","priorityReason":"...","nextAction":"..."}]}
    If retrievalStatus is FAILED or the issues array is empty, return {"entries":[]}.
""".trimIndent()

object IssueTriageAgent {
    private val model = Gemini(
        name = "gemini-3.5-flash-lite",
        apiKey = System.getenv("GOOGLE_API_KEY")
            ?: error("Set GOOGLE_API_KEY before starting the agent."),
    )

    val rootAgent = LlmAgent(
        name = "issue_triage_draft",
        model = model,
        instruction = Instruction(
            "Call listRecentlyUpdatedIssues once with the public GitHub repository the user requests. " +
                "Parse result.issueBatch from the tool response as JSON.\n\n$draftInstructions",
        ),
        tools = GitHubIssuesTool().generatedTools(),
    )

    internal val revisionAgent = LlmAgent(
        name = "issue_triage_revision",
        model = model,
        instruction = Instruction(
            "Revise firstDraft using the coverage feedback and the original issueBatch supplied in the input. " +
                "Return a full corrected draft, including the entries that already pass.\n\n$draftInstructions",
        ),
        generateContentConfig = GenerateContentConfig(responseMimeType = "application/json"),
    )
}

package demo.triage

import com.google.adk.kt.agents.Instruction
import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.annotations.Param
import com.google.adk.kt.annotations.Tool
import com.google.adk.kt.models.Gemini

class TimeService {
    @Tool
    fun getCurrentTime(
        @Param("City to look up") city: String,
    ): Map<String, String> {
        return mapOf("city" to city, "time" to "10:30 a.m.")
    }
}

object HelloTimeAgent {
    val rootAgent = LlmAgent(
        name = "hello_time_agent",
        model = Gemini(
            name = "gemini-3.5-flash-lite",
            apiKey = System.getenv("GOOGLE_API_KEY")
                ?: error("Set GOOGLE_API_KEY before starting the agent."),
        ),
        instruction = Instruction(
            "When asked for the time in a city, call getCurrentTime with that city. " +
                "Use the tool result to answer.",
        ),
        tools = TimeService().generatedTools(),
    )
}

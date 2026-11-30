package demo.triage

import com.google.adk.kt.webserver.AdkServerConfig
import com.google.adk.kt.webserver.dev.AdkDevServer

fun main(args: Array<String>) {
    val agent = when {
        args.isEmpty() -> IssueTriageAgent.rootAgent
        args.singleOrNull() == "time" -> HelloTimeAgent.rootAgent
        else -> error("Use ./gradlew run for triage or ./gradlew run --args=time for the quickstart.")
    }

    val config = AdkServerConfig.inMemory(agent)
        .copy(captureMessageContent = true)
    AdkDevServer(config).start(wait = true)
}

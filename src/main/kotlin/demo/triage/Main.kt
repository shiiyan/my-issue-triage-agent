package demo.triage

import com.google.adk.kt.webserver.AdkServerConfig
import com.google.adk.kt.webserver.dev.AdkDevServer

fun main(args: Array<String>) {
    require(args.singleOrNull() == "time") {
        "Start the quickstart with ./gradlew run --args=time"
    }

    val config = AdkServerConfig.inMemory(HelloTimeAgent.rootAgent)
        .copy(captureMessageContent = true)
    AdkDevServer(config).start(wait = true)
}

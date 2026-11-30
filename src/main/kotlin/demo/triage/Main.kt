package demo.triage

import com.google.adk.kt.webserver.AdkServerConfig
import com.google.adk.kt.webserver.dev.AdkDevServer

fun main(args: Array<String>) {
    val config = when {
        args.isEmpty() -> AdkServerConfig.inMemory(triageApp())
        args.singleOrNull() == "time" -> AdkServerConfig.inMemory(HelloTimeAgent.rootAgent)
        args.singleOrNull() == "fixture" -> AdkServerConfig.inMemory(triageApp(loadRevisionFixture()))
        else -> error("Use ./gradlew run with no arguments, --args=time, or --args=fixture.")
    }

    AdkDevServer(config.copy(captureMessageContent = true)).start(wait = true)
}

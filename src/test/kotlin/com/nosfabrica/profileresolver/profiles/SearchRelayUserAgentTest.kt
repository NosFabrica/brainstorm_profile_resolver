package com.nosfabrica.profileresolver.profiles

import com.nosfabrica.profileresolver.http.FencedHttp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals

class SearchRelayUserAgentTest {
    @Test
    fun theRelayHandshakeNamesTheJob() =
        runBlocking {
            MockWebServer().use { server ->
                server.start()
                server.enqueue(MockResponse.Builder().code(400).build()) // the handshake's request is all this needs
                SearchRelayProfiles("ws://127.0.0.1:${server.port}/").use { source ->
                    val read = launch(Dispatchers.IO) { source.byAuthors(listOf("a".repeat(64))) }
                    val handshake = server.takeRequest(10, TimeUnit.SECONDS)
                    read.cancel()
                    assertEquals(FencedHttp.USER_AGENT, handshake?.headers?.get("User-Agent"))
                }
            }
        }
}

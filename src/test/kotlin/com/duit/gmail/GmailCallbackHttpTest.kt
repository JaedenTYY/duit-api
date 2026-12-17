package com.duit.gmail

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.context.annotation.Configuration
import org.springframework.http.HttpHeaders
import org.springframework.http.server.reactive.ReactorHttpHandlerAdapter
import org.springframework.test.web.reactive.server.WebTestClient
import org.springframework.web.reactive.config.EnableWebFlux
import org.springframework.web.server.adapter.WebHttpHandlerBuilder
import reactor.core.publisher.Mono
import reactor.netty.http.server.HttpServer

class GmailCallbackHttpTest {
    @Test
    fun `declined or missing authorization redirects without exchanging a code`() {
        val connection = mockk<GmailConnectionService>()

        withCallbackServer(connection) { client ->
            listOf("?error=access_denied&state=synthetic", "?code=synthetic").forEach { query ->
                expectRedirect(client, query, connected = false)
            }
        }

        verify(exactly = 0) { connection.completeGoogleConnection(any(), any()) }
    }

    @Test
    fun `rejected state redirects to failure and successful exchange redirects to success`() {
        val connection = mockk<GmailConnectionService>()
        every { connection.completeGoogleConnection("test-code", "rejected-state") } returns
            Mono.error(GmailConnectionException("Gmail OAuth state is invalid or expired"))
        every { connection.completeGoogleConnection("test-code", "accepted-state") } returns Mono.empty()

        withCallbackServer(connection) { client ->
            expectRedirect(client, "?code=test-code&state=rejected-state", connected = false)
            expectRedirect(client, "?code=test-code&state=accepted-state", connected = true)
        }
    }

    private fun expectRedirect(client: WebTestClient, query: String, connected: Boolean) {
        client.get().uri("/gmail/callback$query").exchange()
            .expectStatus().isFound
            .expectHeader().valueEquals(HttpHeaders.LOCATION, "$frontendUrl?connected=$connected")
            .expectBody().isEmpty
    }

    private fun withCallbackServer(connection: GmailConnectionService, test: (WebTestClient) -> Unit) {
        AnnotationConfigApplicationContext().use { context ->
            context.register(WebConfiguration::class.java)
            context.beanFactory.registerSingleton(
                "gmailController",
                GmailController(connection, mockk(), mockk(), mockk(), frontendUrl)
            )
            context.refresh()
            val handler = ReactorHttpHandlerAdapter(WebHttpHandlerBuilder.applicationContext(context).build())
            val server = HttpServer.create().host("127.0.0.1").port(0).handle(handler).bindNow()
            try {
                test(WebTestClient.bindToServer().baseUrl("http://127.0.0.1:${server.port()}").build())
            } finally {
                server.disposeNow()
            }
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableWebFlux
    class WebConfiguration

    private companion object {
        const val frontendUrl = "https://app.example.test/gmail"
    }
}

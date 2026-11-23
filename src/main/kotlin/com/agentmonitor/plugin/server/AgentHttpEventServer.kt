package com.agentmonitor.plugin.server

import com.agentmonitor.plugin.model.AgentEvent
import com.agentmonitor.plugin.model.JsonCodec
import com.intellij.openapi.diagnostic.thisLogger
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.ByteArrayOutputStream
import java.net.BindException
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Lightweight local HTTP server bound strictly to 127.0.0.1 using JDK built-in HttpServer.
 * Exposes `POST /events` and `GET /health`.
 */
class AgentHttpEventServer(
    private val projectName: String,
    private val activeAgentCountProvider: () -> Int,
    private val onEventReceived: (AgentEvent) -> Unit,
) {
    private val log = thisLogger()

    @Volatile
    private var server: HttpServer? = null
    private var executor: ExecutorService? = null

    val boundPort: Int
        get() = server?.address?.port ?: -1

    val isRunning: Boolean
        get() = server != null

    @Synchronized
    fun start(preferredPort: Int = DEFAULT_PORT): Int {
        server?.let { existing ->
            return existing.address.port
        }

        val httpServer = createBoundServer(preferredPort)
        val threadCounter = AtomicInteger(1)
        val pool = Executors.newCachedThreadPool { runnable ->
            Thread(runnable, "agent-squad-http-${threadCounter.getAndIncrement()}").apply {
                isDaemon = true
            }
        }

        httpServer.executor = pool
        httpServer.createContext("/health") { exchange -> handleHealth(exchange) }
        httpServer.createContext("/events") { exchange -> handleEvents(exchange) }
        httpServer.start()

        server = httpServer
        executor = pool
        val actualPort = httpServer.address.port
        log.info("Agent Squad Monitor HTTP server listening on http://127.0.0.1:$actualPort (project=$projectName)")
        return actualPort
    }

    @Synchronized
    fun stop() {
        val currentServer = server
        val currentExecutor = executor
        server = null
        executor = null

        try {
            currentServer?.stop(0)
        } catch (e: Exception) {
            log.warn("Error stopping AgentHttpEventServer", e)
        }
        currentExecutor?.shutdownNow()
    }

    private fun createBoundServer(preferredPort: Int): HttpServer {
        val sanitizedPort = preferredPort.takeIf { it in 0..65535 } ?: DEFAULT_PORT
        if (sanitizedPort > 0) {
            try {
                return HttpServer.create(InetSocketAddress(LOOPBACK_HOST, sanitizedPort), 0)
            } catch (e: BindException) {
                log.info("Port $sanitizedPort is already in use; falling back to an available ephemeral port.")
            }
        }
        return HttpServer.create(InetSocketAddress(LOOPBACK_HOST, 0), 0)
    }

    private fun handleHealth(exchange: HttpExchange) {
        try {
            when (exchange.requestMethod.uppercase()) {
                "OPTIONS" -> sendEmpty(exchange, 204)
                "GET" -> {
                    val body = JsonCodec.toJsonObject(
                        linkedMapOf(
                            "status" to "UP",
                            "port" to boundPort,
                            "project" to projectName,
                            "activeAgents" to activeAgentCountProvider(),
                        )
                    )
                    sendJson(exchange, 200, body)
                }
                else -> sendJson(exchange, 405, JsonCodec.toJsonObject(mapOf("error" to "Method Not Allowed")))
            }
        } catch (e: Exception) {
            log.warn("Failed handling /health", e)
            sendJson(exchange, 500, JsonCodec.toJsonObject(mapOf("error" to (e.message ?: "Internal Server Error"))))
        }
    }

    private fun handleEvents(exchange: HttpExchange) {
        try {
            when (exchange.requestMethod.uppercase()) {
                "OPTIONS" -> sendEmpty(exchange, 204)
                "POST" -> {
                    val rawBody = readRequestBody(exchange, MAX_BODY_BYTES)
                    if (rawBody.isBlank()) {
                        sendJson(exchange, 400, JsonCodec.toJsonObject(mapOf("error" to "Empty request body")))
                        return
                    }
                    val event = try {
                        JsonCodec.parseAgentEvent(rawBody)
                    } catch (e: IllegalArgumentException) {
                        sendJson(
                            exchange,
                            400,
                            JsonCodec.toJsonObject(mapOf("error" to "Invalid JSON: ${e.message}"))
                        )
                        return
                    }

                    onEventReceived(event)
                    sendJson(
                        exchange,
                        200,
                        JsonCodec.toJsonObject(
                            linkedMapOf(
                                "ok" to true,
                                "agentId" to event.agentId,
                                "status" to event.status.name,
                            )
                        )
                    )
                }
                else -> sendJson(exchange, 405, JsonCodec.toJsonObject(mapOf("error" to "Method Not Allowed")))
            }
        } catch (e: Exception) {
            log.warn("Failed handling /events", e)
            sendJson(exchange, 500, JsonCodec.toJsonObject(mapOf("error" to (e.message ?: "Internal Server Error"))))
        }
    }

    private fun readRequestBody(exchange: HttpExchange, maxBytes: Int): String {
        exchange.requestBody.use { input ->
            val buffer = ByteArrayOutputStream()
            val chunk = ByteArray(4096)
            var total = 0
            while (true) {
                val read = input.read(chunk)
                if (read < 0) break
                total += read
                if (total > maxBytes) {
                    throw IllegalArgumentException("Payload exceeds maximum size of $maxBytes bytes")
                }
                buffer.write(chunk, 0, read)
            }
            return buffer.toString(StandardCharsets.UTF_8)
        }
    }

    private fun sendJson(exchange: HttpExchange, statusCode: Int, jsonBody: String) {
        val bytes = jsonBody.toByteArray(StandardCharsets.UTF_8)
        exchange.responseHeaders.apply {
            set("Content-Type", "application/json; charset=utf-8")
            set("Access-Control-Allow-Origin", "*")
            set("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
            set("Access-Control-Allow-Headers", "Content-Type")
        }
        exchange.sendResponseHeaders(statusCode, bytes.size.toLong())
        exchange.responseBody.use { out ->
            out.write(bytes)
        }
    }

    private fun sendEmpty(exchange: HttpExchange, statusCode: Int) {
        exchange.responseHeaders.apply {
            set("Access-Control-Allow-Origin", "*")
            set("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
            set("Access-Control-Allow-Headers", "Content-Type")
        }
        exchange.sendResponseHeaders(statusCode, -1L)
        exchange.close()
    }

    companion object {
        const val LOOPBACK_HOST = "127.0.0.1"
        const val DEFAULT_PORT = 18923
        private const val MAX_BODY_BYTES = 256 * 1024
    }
}

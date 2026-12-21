package com.agenticmessenger.agent

import dev.aidos.amp.AmpAgentTurnResult
import dev.aidos.amp.AmpConversationTurn
import dev.aidos.amp.AmpToolDefinition
import dev.aidos.amp.AmpToolExecutionResult
import dev.aidos.amp.DefaultJavaHttpTransport
import dev.aidos.amp.ExecutedToolCall
import dev.aidos.amp.HttpTransport
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.ConnectException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/** Where the desktop Aidos app is listening and the token it accepts (`~/.aidos/engine.json`). */
data class AidosEndpoint(val baseUrl: String, val token: String) {
    /**
     * Ids of the chat models installed in Aidos (`GET /v1/models`), in Aidos's order. Empty when none is
     * installed; throws when Aidos does not answer, so callers can tell "nothing installed" from "not running".
     */
    suspend fun installedChatModels(): List<String> = withContext(Dispatchers.IO) {
        val request = HttpRequest.newBuilder(URI.create("$baseUrl/v1/models"))
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/json")
            .timeout(Duration.ofSeconds(10))
            .GET()
            .build()
        val response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString())
        check(response.statusCode() in 200..299) { "Aidos /v1/models: HTTP ${response.statusCode()}" }
        Json.parseToJsonElement(response.body()).jsonObject.getValue("data").jsonArray
            .map { it.jsonObject }
            .filter { it["kind"]?.jsonPrimitive?.contentOrNull == "chat" && it["installed"]?.jsonPrimitive?.contentOrNull == "true" }
            .map { it.getValue("id").jsonPrimitive.content }
    }

    companion object {
        /** The default discovery file, or the one named by `AIDOS_ENGINE_DISCOVERY`. */
        fun defaultDiscoveryFile(): File =
            System.getenv("AIDOS_ENGINE_DISCOVERY")?.let(::File)
                ?: File(System.getProperty("user.home"), ".aidos/engine.json")

        /** Null when Aidos is not running (no file), not ready, or not offering the agent API. */
        fun discover(file: File = defaultDiscoveryFile()): AidosEndpoint? = runCatching {
            val o = Json.parseToJsonElement(file.readText()).jsonObject
            if (o["status"]?.jsonPrimitive?.contentOrNull != "READY") return null
            if (o["agentApi"] == null) return null
            AidosEndpoint(
                o.getValue("baseUrl").jsonPrimitive.content.trimEnd('/'),
                o.getValue("token").jsonPrimitive.content,
            )
        }.getOrNull()
    }
}

/**
 * Runs an agent turn on the desktop Aidos app (`/v1/agent`, aidos D48) instead of in this process.
 *
 * Aidos owns the loop and the model; Amp owns the messaging domain, so the tools run here: when the
 * runtime asks for one, [AmpToolDefinition.handler] is called and its result posted back. Amp's own
 * policy still applies because the handlers are the same ones the embedded runner would call.
 */
class AidosDesktopAgent(
    endpoint: AidosEndpoint,
    private val transport: HttpTransport = DefaultJavaHttpTransport(),
    /** Guards against a runtime that keeps asking for tools. */
    private val maxToolRounds: Int = 16,
    /**
     * Re-reads the discovery file. Called only when a request fails because the endpoint is stale (401, or the
     * connection is refused, e.g. after an Aidos restart mints a new token). The request is retried once, and only
     * when the file names a different endpoint, so a genuinely wrong token still fails fast (same rule as the
     * Engine's AdminAuth).
     */
    private val rediscover: () -> AidosEndpoint? = { AidosEndpoint.discover() },
) {
    private val json = Json { ignoreUnknownKeys = true }
    private var current: AidosEndpoint = endpoint

    suspend fun executeTurn(
        model: String,
        systemPrompt: String,
        incomingMessage: String,
        history: List<AmpConversationTurn>,
        tools: List<AmpToolDefinition>,
        /** `local_only`, `trusted_cluster` or `any` (aidos RFC-0104); null: Aidos decides, and says local only. */
        locality: String? = null,
    ): Result<AmpAgentTurnResult> = runCatching {
        val byName = tools.associateBy { it.name }
        var response = post("/v1/agent/turns", buildJsonObject {
            put("model", model)
            put("message", incomingMessage)
            put("systemPrompt", systemPrompt)
            locality?.let { put("locality", it) }
            put("history", buildJsonArray {
                history.forEach { add(buildJsonObject { put("role", it.role); put("text", it.text); it.senderId?.let { s -> put("senderId", s) } }) }
            })
            put("tools", buildJsonArray {
                tools.forEach { add(buildJsonObject { put("name", it.name); put("description", it.description); put("inputSchema", it.inputSchema) }) }
            })
        })
        var rounds = 0
        while (response.status == "tool_calls") {
            check(++rounds <= maxToolRounds) { "Aidos asked for tools more than $maxToolRounds times" }
            val results = response.toolCalls.map { call ->
                val tool = byName[call.name]
                val result = if (tool == null) {
                    AmpToolExecutionResult("Tool '${call.name}' not found in registry", isError = true)
                } else {
                    try {
                        tool.handler(call.arguments)
                    } catch (e: Exception) {
                        AmpToolExecutionResult("Tool '${call.name}' threw error: ${e.message}", isError = true)
                    }
                }
                buildJsonObject { put("callId", call.callId); put("output", result.outputText); put("isError", result.isError) }
            }
            response = post("/v1/agent/runs/${response.runId}/tool-results", buildJsonObject { put("results", JsonArray(results)) })
        }
        check(response.status == "completed") { "Aidos agent run failed: ${response.error ?: response.status}" }
        AmpAgentTurnResult(response.reply.orEmpty(), response.executed, response.steps)
    }

    private suspend fun send(target: AidosEndpoint, path: String, body: JsonObject): String =
        transport.postJson(target.baseUrl + path, mapOf("Authorization" to "Bearer ${target.token}"), body.toString())

    /**
     * True when the failure means the endpoint we hold is out of date: the connection was refused (Aidos is
     * restarting or has moved), or Aidos answered 401 (the token belonged to a previous start). The 401 check
     * matches the message [DefaultJavaHttpTransport] throws, since [HttpTransport] does not expose the status.
     */
    private fun Throwable.isStaleEndpoint(): Boolean =
        generateSequence(this) { it.cause }.any { c ->
            c is ConnectException || (c is IllegalStateException && c.message?.startsWith("HTTP 401:") == true)
        }

    private class Step(
        val status: String,
        val runId: String?,
        val reply: String?,
        val error: String?,
        val steps: Int,
        val toolCalls: List<Call>,
        val executed: List<ExecutedToolCall>,
    )

    private class Call(val callId: String, val name: String, val arguments: JsonObject)

    private suspend fun post(path: String, body: JsonObject): Step {
        val raw = try {
            send(current, path, body)
        } catch (e: Exception) {
            if (!e.isStaleEndpoint()) throw e
            val fresh = runCatching { rediscover() }.getOrNull()?.takeIf { it != current } ?: throw e
            current = fresh
            send(fresh, path, body)
        }
        val o = json.parseToJsonElement(raw).jsonObject
        o["error"]?.takeIf { it is JsonObject }?.let { err ->
            error("Aidos: ${err.jsonObject["message"]?.jsonPrimitive?.contentOrNull ?: "request failed"}")
        }
        return Step(
            status = o.getValue("status").jsonPrimitive.content,
            runId = o["runId"]?.jsonPrimitive?.contentOrNull,
            reply = o["reply"]?.jsonPrimitive?.contentOrNull,
            error = o["error"]?.jsonPrimitive?.contentOrNull,
            steps = o["steps"]?.jsonPrimitive?.int ?: 0,
            toolCalls = o["toolCalls"]?.jsonArray.orEmpty().map {
                val c = it.jsonObject
                Call(c.getValue("callId").jsonPrimitive.content, c.getValue("name").jsonPrimitive.content, c["arguments"]?.jsonObject ?: JsonObject(emptyMap()))
            },
            executed = o["executedToolCalls"]?.jsonArray.orEmpty().map {
                val c = it.jsonObject
                ExecutedToolCall(c.getValue("toolName").jsonPrimitive.content, c["argumentsJson"]?.jsonPrimitive?.contentOrNull.orEmpty(), c["resultText"]?.jsonPrimitive?.contentOrNull.orEmpty())
            },
        )
    }
}

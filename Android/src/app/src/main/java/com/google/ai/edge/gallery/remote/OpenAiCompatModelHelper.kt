/*
 * Copyright 2026 OpenEdge Gallery fork
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.ai.edge.gallery.remote

import android.content.Context
import android.graphics.Bitmap
import android.util.Base64
import android.util.Log
import com.google.ai.edge.gallery.common.metrics.InferenceStatus
import com.google.ai.edge.gallery.common.metrics.MetricsTracker
import com.google.ai.edge.gallery.common.metrics.ConversationSession
import com.google.ai.edge.gallery.common.metrics.InferenceBenchmark
import com.google.ai.edge.gallery.data.DEFAULT_TEMPERATURE
import com.google.ai.edge.gallery.data.DEFAULT_TOPP
import com.google.ai.edge.gallery.data.ConfigKeys
import com.google.ai.edge.gallery.data.markInitializationFailed
import com.google.ai.edge.gallery.data.markInitializationStarted
import com.google.ai.edge.gallery.data.markInitialized
import com.google.ai.edge.gallery.data.resetInitialization
import com.google.ai.edge.gallery.runtime.CleanUpListener
import com.google.ai.edge.gallery.runtime.EXTRA_CONTEXT_MAX_OUTPUT_TOKENS
import com.google.ai.edge.gallery.runtime.LlmConversationInstance
import com.google.ai.edge.gallery.runtime.LlmModelHelper
import com.google.ai.edge.gallery.runtime.ResultListener
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.Role
import com.google.ai.edge.litertlm.ToolProvider
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

private const val TAG = "OpenAiCompatHelper"
private const val CONNECT_TIMEOUT_MS = 6_000
private const val READ_TIMEOUT_MS = 300_000
private const val MAX_TOOL_LOOP_ROUNDS = 8
private const val USER_AGENT = "OpenEdgeGallery/1.0 (Android)"

/** One message in the client-side conversation history (the server is stateless). */
data class OpenAiChatEntry(
  val role: String, // "system" | "user" | "assistant" | "tool"
  val content: String,
  /** Base64 PNG data URLs for image parts (user entries only). */
  val imageDataUrls: List<String> = emptyList(),
  /** Assistant entries only: OpenAI-style tool call objects {"id","type","function":{...}}. */
  val toolCalls: JsonArray? = null,
  /** Tool entries only. */
  val toolCallId: String = "",
) {
  fun tokenEstimate(): Int =
    estimateRemoteTokens(content) + imageDataUrls.sumOf { estimateRemoteTokens(it) / 100 }
}

/** Performance numbers of one completed remote turn, used by the benchmark UI and health stats. */
data class RemoteTurnStats(
  val timeToFirstTokenMs: Long,
  val decodeDurationMs: Long,
  val outputTokenCount: Int,
  val promptTokenCount: Int,
) {
  val decodeTokensPerSecond: Double
    get() = if (decodeDurationMs > 0) outputTokenCount * 1000.0 / decodeDurationMs else 0.0

  val prefillTokensPerSecond: Double
    get() =
      if (timeToFirstTokenMs > 0 && promptTokenCount > 0) {
        promptTokenCount * 1000.0 / timeToFirstTokenMs
      } else {
        0.0
      }
}

/**
 * Runtime state for one loaded remote model. Mirrors [com.google.ai.edge.gallery.ui.llmchat.LlmModelInstance]:
 * the remote equivalent of a LiteRT-LM conversation is the client-side history, because the
 * OpenAI chat protocol is stateless and history is re-sent with every request.
 */
class RemoteModelInstance(
  val baseUrl: String,
  val apiKey: String,
  val modelId: String,
  val maxTokens: Int,
  val temperature: Float,
  val topP: Float,
  val metricsTracker: MetricsTracker?,
) : LlmConversationInstance {

  @Volatile
  var conversation: OpenAiConversation? = null

  override fun getTokenCount(): Int = conversation?.getTokenCount() ?: 0

  override fun sendMessage(prompt: String, maxOutputTokens: Int?): Message =
    runBlocking { requireConversation().sendMessageBlocking(prompt, maxOutputTokens) }

  fun requireConversation(): OpenAiConversation =
    checkNotNull(conversation) { "No active conversation. Call resetConversation() first." }
}

/**
 * The remote equivalent of a LiteRT-LM [com.google.ai.edge.litertlm.Conversation]: owns the
 * client-side message history and streams completions from the OpenAI-compatible endpoint.
 */
class OpenAiConversation(
  private val instance: RemoteModelInstance,
  systemInstructionText: String?,
  initialMessages: List<Message>,
  val tools: List<ToolProvider>,
  private val toolsEnabled: Boolean,
  private val ioDispatcher: CoroutineDispatcher,
) {

  private val history: MutableList<OpenAiChatEntry> =
    Collections.synchronizedList(mutableListOf())

  private val tokenCount = AtomicInteger(0)

  private val cancelled = AtomicBoolean(false)

  @Volatile private var activeConnection: HttpURLConnection? = null

  @Volatile private var activeJob: Job? = null

  /** Statistics of the last completed turn, exposed through [RemoteConversationSession]. */
  @Volatile var lastTurnStats: RemoteTurnStats? = null
    private set

  /** OpenAI tool schemas for the current conversation, or null when tools are disabled. */
  val toolsJson: JsonArray? =
    if (toolsEnabled && tools.isNotEmpty()) RemoteToolBridge.toolsToJsonArray(tools) else null

  init {
    // The system instruction becomes an OpenAI "system" message so remote servers apply it as one.
    systemInstructionText?.takeIf { it.isNotBlank() }?.let {
      history.add(OpenAiChatEntry(role = "system", content = it))
    }
    for (message in initialMessages) {
      val text = message.contents.toString()
      if (text.isNotBlank()) {
        history.add(
          OpenAiChatEntry(
            role = if (message.role == Role.USER) "user" else "assistant",
            content = text,
          )
        )
      }
    }
  }

  fun asSession(): ConversationSession =
    object : ConversationSession {
      override val isAlive: Boolean
        get() = true

      override fun getTokenCount(): Int? = tokenCount.get()

      override fun getBenchmark(): InferenceBenchmark? =
        lastTurnStats?.let { stats ->
          InferenceBenchmark(
            prefillTokenCount = stats.promptTokenCount.takeIf { it > 0 },
            decodeTokenCount = stats.outputTokenCount.takeIf { it > 0 },
            prefillSpeedTps = stats.prefillTokensPerSecond.takeIf { it > 0.0 }?.toFloat(),
            decodeSpeedTps = stats.decodeTokensPerSecond.takeIf { it > 0.0 }?.toFloat(),
          )
        }
    }

  fun getTokenCount(): Int = tokenCount.get()

  /** Synchronous, blocking send used by context compaction. */
  internal suspend fun sendMessageBlocking(prompt: String, maxOutputTokens: Int?): Message {
    val parts =
      JsonArray().apply {
        add(
          JsonObject().apply {
            addProperty("type", "text")
            addProperty("text", prompt)
          }
        )
      }
    val reply = complete(parts = parts, maxTokensOverride = maxOutputTokens).first
    history.add(OpenAiChatEntry(role = "user", content = prompt))
    history.add(OpenAiChatEntry(role = "assistant", content = reply))
    tokenCount.addAndGet(estimateRemoteTokens(prompt) + estimateRemoteTokens(reply))
    // Message's constructor is internal to the SDK; the public companion factory is the way in.
    return Message.model(reply)
  }

  /**
   * Streams one turn. Executes the OpenAI tool-call loop when tools are enabled and the server
   * requests tool executions; only invokes `done` on the listener after the final text turn.
   */
  fun runInferenceAsync(
    input: String,
    images: List<Bitmap>,
    resultListener: ResultListener,
    onError: (message: String) -> Unit,
    maxTokensOverride: Int?,
    coroutineScope: CoroutineScope?,
  ) {
    cancelled.set(false)
    val job =
      (coroutineScope ?: CoroutineScope(ioDispatcher)).launch(ioDispatcher) {
        try {
          runTurn(
            input = input,
            images = images,
            resultListener = resultListener,
            onError = onError,
            maxTokensOverride = maxTokensOverride,
          )
        } catch (e: kotlinx.coroutines.CancellationException) {
          resultListener("", true, null)
        } catch (e: Exception) {
          if (cancelled.get()) {
            resultListener("", true, null)
          } else {
            Log.e(TAG, "Remote inference failed", e)
            onError(e.message ?: "Remote inference failed")
          }
        }
      }
    activeJob = job
  }

  private suspend fun runTurn(
    input: String,
    images: List<Bitmap>,
    resultListener: ResultListener,
    onError: (message: String) -> Unit,
    maxTokensOverride: Int?,
  ) {
    // Seed the user turn into the request; it is appended to history only after a successful
    // response so a failed turn can be retried without duplicates.
    val imageDataUrls = images.map { bitmapToDataUrl(it) }
    val exchangeEntries = mutableListOf<OpenAiChatEntry>()
    val requestMessages =
      mutableListOf(
        OpenAiChatEntry(role = "user", content = input, imageDataUrls = imageDataUrls)
      )
    requestMessages.addAll(0, synchronized(history) { history.toList() })

    for (round in 0 until MAX_TOOL_LOOP_ROUNDS) {
      val outcome =
        streamOnce(
          entries = requestMessages,
          resultListener = resultListener,
          onError = onError,
          maxTokensOverride = maxTokensOverride,
        )
      when (outcome) {
        is StreamOutcome.Finished -> {
          // Persist the full exchange, including intermediate tool rounds, so the next turn's
          // request has the complete context.
          history.add(OpenAiChatEntry(role = "user", content = input, imageDataUrls = imageDataUrls))
          history.addAll(exchangeEntries)
          history.addAll(outcome.entriesToAdd)
          resultListener("", true, null)
          return
        }
        is StreamOutcome.ToolCalls -> {
          // Append the assistant tool-call message plus the tool results, then loop.
          exchangeEntries.add(outcome.assistantEntry)
          exchangeEntries.addAll(outcome.toolEntries)
          requestMessages.add(outcome.assistantEntry)
          requestMessages.addAll(outcome.toolEntries)
          continue
        }
        is StreamOutcome.Failed -> return // onError already invoked by streamOnce.
      }
    }
    onError("Tool loop exceeded $MAX_TOOL_LOOP_ROUNDS rounds; aborting.")
  }

  private sealed interface StreamOutcome {
    /** Streaming completed normally. [entriesToAdd] are appended to history by the caller. */
    data class Finished(val entriesToAdd: List<OpenAiChatEntry>) : StreamOutcome

    /** The server requested tool executions before producing a final reply. */
    data class ToolCalls(val assistantEntry: OpenAiChatEntry, val toolEntries: List<OpenAiChatEntry>) :
      StreamOutcome

    data class Failed(val message: String) : StreamOutcome
  }

  private suspend fun streamOnce(
    entries: List<OpenAiChatEntry>,
    resultListener: ResultListener,
    onError: (message: String) -> Unit,
    maxTokensOverride: Int?,
  ): StreamOutcome {
    val request = buildChatCompletionRequest(entries, stream = true, maxTokensOverride = maxTokensOverride)
    val connection = openConnection(request.json)
    activeConnection = connection
    val fullText = StringBuilder()
    val fullThinking = StringBuilder()
    val entriesToAdd = mutableListOf<OpenAiChatEntry>()
    val startedAt = System.currentTimeMillis()
    var firstTokenAtMs = -1L
    var lastTokenAtMs = startedAt
    var deltaCount = 0
    var promptTokens = 0
    var toolCallAccumulator = ToolCallAccumulator()
    var finishReason: String? = null

    try {
      connection.connect()
      val code = connection.responseCode
      if (code !in 200..299) {
        val errorBody =
          try {
            connection.errorStream?.use { it.readBytes().decodeToString() } ?: ""
          } catch (_: Exception) {
            ""
          }
        val message = extractErrorMessage(errorBody) ?: "HTTP $code"
        onError("Remote server error: $message")
        return StreamOutcome.Failed(message)
      }

      val reader =
        BufferedReader(InputStreamReader(connection.inputStream, Charsets.UTF_8))
      while (true) {
        if (cancelled.get()) {
          return StreamOutcome.Failed("cancelled")
        }
        val line = reader.readLine() ?: break
        if (!line.startsWith("data:")) {
          continue
        }
        val payload = line.removePrefix("data:").trim()
        if (payload == "[DONE]") {
          break
        }
        val chunk = JsonParser.parseString(payload).asJsonObject
        chunk.getAsJsonObject("usage")?.let { usage ->
          usage.get("prompt_tokens")?.takeIf { it.isJsonPrimitive }?.let { promptTokens = it.asInt }
        }
        val choices = chunk.getAsJsonArray("choices") ?: continue
        if (choices.size() == 0) {
          continue
        }
        val choice = choices[0].asJsonObject
        choice.get("finish_reason")?.takeIf { it.isJsonPrimitive && !it.asString.isNullOrEmpty() }
          ?.let { finishReason = it.asString }
        val delta = choice.getAsJsonObject("delta") ?: continue

        delta.get("reasoning_content")?.takeIf { it.isJsonPrimitive }?.asString?.let { thinking ->
          if (thinking.isNotEmpty()) {
            fullThinking.append(thinking)
            // Stream reasoning into the app's thinking channel (llama.cpp --reasoning-format,
            // vLLM reasoning parsers, ...).
            resultListener("", false, thinking)
          }
        }
        delta.get("content")?.takeIf { it.isJsonPrimitive }?.asString?.let { text ->
          if (text.isNotEmpty()) {
            if (firstTokenAtMs < 0) {
              firstTokenAtMs = System.currentTimeMillis()
            }
            lastTokenAtMs = System.currentTimeMillis()
            deltaCount++
            fullText.append(text)
            resultListener(text, false, null)
          }
        }
        delta.getAsJsonArray("tool_calls")?.let { toolCallAccumulator.ingestDeltas(it) }
      }

      lastTurnStats =
        RemoteTurnStats(
          timeToFirstTokenMs = (if (firstTokenAtMs > 0) firstTokenAtMs else startedAt) - startedAt,
          decodeDurationMs = if (firstTokenAtMs > 0) lastTokenAtMs - firstTokenAtMs else 0,
          outputTokenCount =
            if (deltaCount > 0) deltaCount else estimateRemoteTokens(fullText.toString()),
          promptTokenCount =
            if (promptTokens > 0) promptTokens
            else entries.sumOf { it.tokenEstimate() },
        )
      tokenCount.addAndGet(estimateRemoteTokens(fullText.toString()))

      if (!toolCallAccumulator.isEmpty() || finishReason == "tool_calls") {
        val calls = toolCallAccumulator.toOpenAiArray()
        if (calls.size() > 0) {
          val assistantEntry =
            OpenAiChatEntry(role = "assistant", content = fullText.toString(), toolCalls = calls)
          val toolEntries = mutableListOf<OpenAiChatEntry>()
          for (executed in RemoteToolBridge.executeToolCalls(calls, tools)) {
            toolEntries.add(executed)
          }
          return StreamOutcome.ToolCalls(assistantEntry = assistantEntry, toolEntries = toolEntries)
        }
      }

      entriesToAdd.add(OpenAiChatEntry(role = "assistant", content = fullText.toString()))
      return StreamOutcome.Finished(entriesToAdd)
    } catch (e: Exception) {
      if (cancelled.get()) {
        // Stopped by the user; keep whatever the model produced so far in the history.
        if (fullText.isNotEmpty()) {
          entriesToAdd.add(OpenAiChatEntry(role = "assistant", content = fullText.toString()))
          return StreamOutcome.Finished(entriesToAdd)
        }
        // Match the on-device runtimes: a cancelled turn still ends the streaming session.
        resultListener("", true, null)
        return StreamOutcome.Failed("cancelled")
      }
      Log.e(TAG, "Streaming failed", e)
      val message = e.message ?: "connection failed"
      onError("Remote server connection failed: $message")
      return StreamOutcome.Failed(message)
    } finally {
      activeConnection = null
      connection.disconnect()
    }
  }

  /** Non-streaming single completion used for benchmark probes and compaction. */
  internal suspend fun complete(
    parts: JsonArray,
    maxTokensOverride: Int?,
  ): Pair<String, RemoteTurnStats?> {
    val request = buildChatCompletionRequest(emptyList(), stream = false, maxTokensOverride = maxTokensOverride)
    // Prepend a single user part.
    val messages = request.messages
    messages.add(
      JsonObject().apply {
        addProperty("role", "user")
        add("content", parts)
      }
    )
    val connection = openConnection(request.json)
    try {
      connection.connect()
      val code = connection.responseCode
      if (code !in 200..299) {
        val errorBody =
          try {
            connection.errorStream?.use { it.readBytes().decodeToString() } ?: ""
          } catch (_: Exception) {
            ""
          }
        throw IOException(extractErrorMessage(errorBody) ?: "HTTP $code")
      }
      val body = connection.inputStream.use { it.readBytes().decodeToString() }
      val root = JsonParser.parseString(body).asJsonObject
      val content =
        root.getAsJsonArray("choices")?.get(0)?.asJsonObject
          ?.getAsJsonObject("message")
          ?.get("content")?.asString ?: ""
      return Pair(content, null)
    } finally {
      connection.disconnect()
    }
  }

  fun stop() {
    cancelled.set(true)
    try {
      activeConnection?.disconnect()
    } catch (_: Exception) {}
    activeJob?.cancel()
  }
  private fun openConnection(requestBody: JsonObject): HttpURLConnection {
    val url = URL("${instance.baseUrl}/chat/completions")
    val connection = (url.openConnection() as HttpURLConnection).apply {
      connectTimeout = CONNECT_TIMEOUT_MS
      readTimeout = READ_TIMEOUT_MS
      requestMethod = "POST"
      doOutput = true
      setRequestProperty("Content-Type", "application/json")
      setRequestProperty("User-Agent", USER_AGENT)
      if (instance.apiKey.isNotBlank()) {
        setRequestProperty("Authorization", "Bearer ${instance.apiKey}")
      }
    }
    connection.outputStream.use { output ->
      output.write(requestBody.toString().encodeToByteArray())
      output.flush()
    }
    return connection
  }

  private fun buildChatCompletionRequest(
    entries: List<OpenAiChatEntry>,
    stream: Boolean,
    maxTokensOverride: Int?,
  ): ChatCompletionRequest {
    val messages = JsonArray()
    for (entry in entries) {
      messages.add(entry.toMessageJson())
    }
    val body =
      JsonObject().apply {
        addProperty("model", instance.modelId)
        add("messages", messages)
        addProperty("stream", stream)
      }
    // OpenAI tools array for this conversation (built once from the app's ToolProviders).
    if (toolsJson != null) {
      body.add("tools", toolsJson)
    }
    val effectiveMaxTokens = maxTokensOverride ?: instance.maxTokens
    if (effectiveMaxTokens > 0) {
      body.addProperty("max_tokens", effectiveMaxTokens)
    }
    if (instance.temperature > 0f) {
      body.addProperty("temperature", instance.temperature)
    }
    if (instance.topP > 0f && instance.topP < 1f) {
      body.addProperty("top_p", instance.topP)
    }
    return ChatCompletionRequest(json = body, messages = messages, promptCharCount = entries.sumOf { it.content.length })
  }

  private data class ChatCompletionRequest(
    val json: JsonObject,
    val messages: JsonArray,
    val promptCharCount: Int,
  )

  private fun OpenAiChatEntry.toMessageJson(): JsonObject =
    JsonObject().apply {
      addProperty("role", role)
      if (toolCallId.isNotEmpty()) {
        addProperty("tool_call_id", toolCallId)
      }
      if (toolCalls != null && toolCalls.size() > 0) {
        add("tool_calls", toolCalls)
      }
      if (imageDataUrls.isNotEmpty() && role == "user") {
        val parts = JsonArray()
        for (dataUrl in imageDataUrls) {
          parts.add(
            JsonObject().apply {
              addProperty("type", "image_url")
              add(
                "image_url",
                JsonObject().apply { addProperty("url", dataUrl) },
              )
            }
          )
        }
        if (content.isNotBlank()) {
          parts.add(
            JsonObject().apply {
              addProperty("type", "text")
              addProperty("text", content)
            }
          )
        }
        add("content", parts)
      } else {
        addProperty("content", content)
      }
    }

  private fun bitmapToDataUrl(bitmap: Bitmap): String {
    val output = java.io.ByteArrayOutputStream()
    bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
    val base64 = Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP)
    return "data:image/png;base64,$base64"
  }

  private fun extractErrorMessage(errorBody: String): String? =
    try {
      if (errorBody.isNotBlank()) {
        val root = JsonParser.parseString(errorBody)
        val message =
          root.asJsonObject?.getAsJsonObject("error")?.get("message")?.asString
            ?: root.asJsonObject?.get("message")?.asString
            ?: root.asJsonObject?.get("error")?.asString
        message?.takeIf { it.isNotBlank() }
      } else {
        null
      }
    } catch (_: Exception) {
      null
    }
}

/** Accumulates streamed tool_call deltas into complete OpenAI tool call objects. */
private class ToolCallAccumulator {
  private val calls = mutableListOf<JsonObject>()

  fun ingestDeltas(deltas: JsonArray) {
    for (deltaElement in deltas) {
      val delta = deltaElement.asJsonObject
      val index = delta.get("index")?.takeIf { it.isJsonPrimitive }?.asInt ?: calls.size
      while (calls.size <= index) {
        calls.add(JsonObject())
      }
      val call = calls[index]
      delta.get("id")?.takeIf { it.isJsonPrimitive }?.asString?.let { id ->
        if (id.isNotEmpty() || !call.has("id")) {
          call.addProperty("id", id)
        }
      }
      if (!call.has("type")) {
        call.addProperty("type", "function")
      }
      val function =
        call.getAsJsonObject("function")
          ?: JsonObject().also { call.add("function", it) }
      delta.getAsJsonObject("function")?.let { functionDelta ->
        functionDelta.get("name")?.takeIf { it.isJsonPrimitive }?.asString?.let { name ->
          if (name.isNotEmpty() || !function.has("name")) {
            function.addProperty("name", name)
          }
        }
        functionDelta.get("arguments")?.takeIf { it.isJsonPrimitive }?.asString?.let { args ->
          function.addProperty("arguments", (function.get("arguments")?.asString ?: "") + args)
        }
      }
    }
  }

  fun isEmpty(): Boolean = calls.isEmpty()

  fun toOpenAiArray(): JsonArray = JsonArray().apply { calls.forEach { add(it) } }
}

/**
 * OpenEdge Gallery fork runtime: talks to any OpenAI-compatible server (llama.cpp server,
 * LM Studio, Ollama, vLLM, OpenRouter, ...) using the phone's local network connection.
 * Implements the same [LlmModelHelper] contract as the on-device runtimes, so every task
 * (AI Chat, Prompt Lab, Ask Image, benchmark, experimental agent tools) works unchanged.
 */
object OpenAiCompatModelHelper : LlmModelHelper {

  private val cleanUpListeners: MutableMap<String, CleanUpListener> = mutableMapOf()

  internal var ioDispatcher: CoroutineDispatcher = Dispatchers.IO

  override fun initialize(
    context: Context,
    model: com.google.ai.edge.gallery.data.Model,
    taskId: String,
    supportImage: Boolean,
    supportAudio: Boolean,
    onDone: (String) -> Unit,
    systemInstruction: Contents?,
    tools: List<ToolProvider>,
    enableConversationConstrainedDecoding: Boolean,
    initialMessages: List<Message>,
    coroutineScope: CoroutineScope?,
    enableResponseFormat: Boolean,
  ) {
    if (model.instance != null) {
      model.markInitialized()
      onDone("")
      return
    }
    val error = loadInstance(context = context, model = model, taskId = taskId)
    if (error == null) {
      createConversation(
        model = model,
        systemInstruction = systemInstruction,
        tools = tools,
        initialMessages = initialMessages,
        toolsEnabled = RemoteToolBridge.toolsFlagFromModel(model),
      )
    }
    onDone(error ?: "")
  }

  override suspend fun loadModel(
    context: Context,
    model: com.google.ai.edge.gallery.data.Model,
    taskId: String,
    supportImage: Boolean,
    supportAudio: Boolean,
    onProgress: (String) -> Unit,
  ): String? =
    withIoContext { loadInstance(context = context, model = model, taskId = taskId) }

  private suspend fun withIoContext(block: () -> String?): String? =
    kotlinx.coroutines.withContext(ioDispatcher) { block() }

  /**
   * "Loading" a remote model means validating the connection settings; no weights are read.
   * Returns null on success or an error message.
   */
  private fun loadInstance(
    context: Context,
    model: com.google.ai.edge.gallery.data.Model,
    taskId: String,
  ): String? {
    model.markInitializationStarted()
    val baseUrl = model.remoteBaseUrl()
    if (baseUrl.isBlank()) {
      val message = context.getString(com.google.ai.edge.gallery.R.string.remote_error_not_configured)
      model.markInitializationFailed(message)
      return message
    }
    val modelId = model.remoteModelId()
    if (modelId.isBlank()) {
      val message = context.getString(com.google.ai.edge.gallery.R.string.remote_error_no_active_model)
      model.markInitializationFailed(message)
      return message
    }
    val metricsTracker =
      MetricsTracker.create(context = context, model = model, taskId = taskId, ioDispatcher = ioDispatcher)
    metricsTracker.onModelInitialized()
    model.markInitialized(
      RemoteModelInstance(
        baseUrl = baseUrl,
        apiKey = model.remoteApiKey(),
        modelId = modelId,
        // 0 means "let the server decide"; the factory omits a MAX_TOKENS config for remote models.
        maxTokens = model.getIntConfigValue(ConfigKeys.MAX_TOKENS, 0),
        temperature = model.getFloatConfigValue(ConfigKeys.TEMPERATURE, DEFAULT_TEMPERATURE),
        topP = model.getFloatConfigValue(ConfigKeys.TOPP, DEFAULT_TOPP),
        metricsTracker = metricsTracker,
      )
    )
    return null
  }

  override fun resetConversation(
    model: com.google.ai.edge.gallery.data.Model,
    supportImage: Boolean,
    supportAudio: Boolean,
    systemInstruction: Contents?,
    tools: List<ToolProvider>,
    enableConversationConstrainedDecoding: Boolean,
    initialMessages: List<Message>,
    enableResponseFormat: Boolean,
  ) {
    if (model.instance == null) {
      return
    }
    try {
      resetConversationOrThrow(
        model = model,
        supportImage = supportImage,
        supportAudio = supportAudio,
        systemInstruction = systemInstruction,
        tools = tools,
        enableConversationConstrainedDecoding = enableConversationConstrainedDecoding,
        initialMessages = initialMessages,
        enableResponseFormat = enableResponseFormat,
      )
    } catch (e: Exception) {
      Log.e(TAG, "Failed to reset remote conversation", e)
    }
  }

  override fun resetConversationOrThrow(
    model: com.google.ai.edge.gallery.data.Model,
    supportImage: Boolean,
    supportAudio: Boolean,
    systemInstruction: Contents?,
    tools: List<ToolProvider>,
    enableConversationConstrainedDecoding: Boolean,
    initialMessages: List<Message>,
    enableResponseFormat: Boolean,
  ) {
    val instance =
      checkNotNull(model.instance as? RemoteModelInstance) { "Model '${model.name}' is not loaded." }
    instance.conversation =
      OpenAiConversation(
        instance = instance,
        systemInstructionText = systemInstruction?.toString(),
        initialMessages = initialMessages,
        tools = tools,
        toolsEnabled = RemoteToolBridge.toolsFlagFromModel(model),
        ioDispatcher = ioDispatcher,
      )
  }

  override fun cleanUp(model: com.google.ai.edge.gallery.data.Model, onDone: () -> Unit) {
    val instance = model.instance as? RemoteModelInstance
    if (instance != null) {
      instance.conversation?.stop()
      instance.conversation = null
      instance.metricsTracker?.resetSession()
      instance.metricsTracker?.close()
    }
    cleanUpListeners.remove(model.name)?.invoke()
    model.resetInitialization()
    onDone()
  }

  override fun stopResponse(model: com.google.ai.edge.gallery.data.Model) {
    (model.instance as? RemoteModelInstance)?.conversation?.stop()
  }

  override suspend fun countTokens(
    model: com.google.ai.edge.gallery.data.Model,
    text: String,
  ): Int? = estimateRemoteTokens(text)

  override suspend fun countInputTokens(
    model: com.google.ai.edge.gallery.data.Model,
    input: String,
  ): Int? {
    val instance = model.instance as? RemoteModelInstance ?: return estimateRemoteTokens(input)
    val historyTokens =
      instance.conversation?.let { conversation ->
        conversationHistoryEstimate(conversation)
      } ?: 0
    return historyTokens + estimateRemoteTokens(input)
  }

  private fun conversationHistoryEstimate(conversation: OpenAiConversation): Int =
    conversation.getTokenCount()

  override fun runInference(
    model: com.google.ai.edge.gallery.data.Model,
    input: String,
    resultListener: ResultListener,
    cleanUpListener: CleanUpListener,
    onError: (message: String) -> Unit,
    images: List<Bitmap>,
    audioClips: List<ByteArray>,
    coroutineScope: CoroutineScope?,
    extraContext: Map<String, String>,
    responseJsonSchema: String?,
  ) {
    val instance = model.instance as? RemoteModelInstance
    if (instance == null) {
      onError("Remote model is not initialized.")
      return
    }
    val conversation =
      instance.conversation
        ?: run {
          onError("No active conversation. Reset the conversation before running inference.")
          return
        }
    if (!cleanUpListeners.containsKey(model.name)) {
      cleanUpListeners[model.name] = cleanUpListener
    }

    val maxTokensOverride = extraContext[EXTRA_CONTEXT_MAX_OUTPUT_TOKENS]?.toIntOrNull()?.takeIf { it > 0 }

    instance.metricsTracker?.startTurn(conversation.asSession())
    conversation.runInferenceAsync(
      input = input,
      images = images,
      resultListener = { partial, done, thinking ->
        if (!done && partial.isNotEmpty()) {
          instance.metricsTracker?.onNewToken(tokenText = partial, thinkingText = thinking)
        }
        if (done) {
          instance.metricsTracker?.endTurn(statusCode = InferenceStatus.Code.SUCCESS, errorMessage = null)
        }
        resultListener(partial, done, thinking)
      },
      onError = { message ->
        instance.metricsTracker?.endTurn(statusCode = InferenceStatus.Code.ERROR, errorMessage = message)
        onError(message)
      },
      maxTokensOverride = maxTokensOverride,
      coroutineScope = coroutineScope,
    )
  }
}

private fun createConversation(
  model: com.google.ai.edge.gallery.data.Model,
  systemInstruction: Contents?,
  tools: List<ToolProvider>,
  initialMessages: List<Message>,
  toolsEnabled: Boolean,
) {
  val instance = checkNotNull(model.instance as? RemoteModelInstance)
  instance.conversation =
    OpenAiConversation(
      instance = instance,
      systemInstructionText = systemInstruction?.toString(),
      initialMessages = initialMessages,
      tools = tools,
      toolsEnabled = toolsEnabled,
      ioDispatcher = OpenAiCompatModelHelper.ioDispatcher,
    )
}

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

import android.util.Log
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

private const val TAG = "RemoteBenchmark"

/**
 * Measures one benchmark turn against the remote server over streaming, mirroring what the LiteRT-LM
 * native `benchmark()` reports for on-device models: time to first token, decode throughput, and
 * an estimated prefill throughput (prompt tokens / time-to-first-token).
 */
object RemoteBenchmarkRunner {

  data class TurnResult(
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

  private const val BENCHMARK_PROMPT =
    "Write a short, steady paragraph about the four seasons. Keep going for a while so the " +
      "streaming throughput can be measured accurately."

  /**
   * Runs one streaming completion and reports timings. [decodeTokens] caps the response length,
   * mirroring the on-device benchmark's decode-token knob.
   */
  suspend fun runTurn(
    baseUrl: String,
    apiKey: String,
    modelId: String,
    decodeTokens: Int,
  ): TurnResult {
    val messages = JsonArray()
    messages.add(
      JsonObject().apply {
        addProperty("role", "user")
        addProperty("content", BENCHMARK_PROMPT)
      }
    )
    val body =
      JsonObject().apply {
        addProperty("model", modelId)
        add("messages", messages)
        addProperty("stream", true)
        addProperty("max_tokens", decodeTokens.coerceIn(16, 1024))
      }

    val url = URL("${normalizeBaseUrl(baseUrl)}/chat/completions")
    val startedAt = System.currentTimeMillis()
    var firstTokenAtMs = -1L
    var lastTokenAtMs = startedAt
    var deltaCount = 0
    var promptTokens = 0
    var connection: HttpURLConnection? = null
    try {
      connection = (url.openConnection() as HttpURLConnection).apply {
        connectTimeout = 6_000
        readTimeout = 120_000
        requestMethod = "POST"
        doOutput = true
        setRequestProperty("Content-Type", "application/json")
        setRequestProperty("User-Agent", "OpenEdgeGallery/1.0 (Android)")
        if (apiKey.isNotBlank()) {
          setRequestProperty("Authorization", "Bearer $apiKey")
        }
      }
      connection.outputStream.use { output ->
        output.write(body.toString().encodeToByteArray())
        output.flush()
      }
      val code = connection.responseCode
      if (code !in 200..299) {
        throw java.io.IOException("Benchmark request failed with HTTP $code")
      }
      val reader = BufferedReader(InputStreamReader(connection.inputStream, Charsets.UTF_8))
      while (true) {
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
        val delta = choices[0].asJsonObject.getAsJsonObject("delta") ?: continue
        delta.get("content")?.takeIf { it.isJsonPrimitive }?.asString?.let { text ->
          if (text.isNotEmpty()) {
            if (firstTokenAtMs < 0) {
              firstTokenAtMs = System.currentTimeMillis()
            }
            lastTokenAtMs = System.currentTimeMillis()
            deltaCount++
          }
        }
      }
    } finally {
      connection?.disconnect()
    }

    val ttftMs = (if (firstTokenAtMs > 0) firstTokenAtMs else startedAt) - startedAt
    val result =
      TurnResult(
        timeToFirstTokenMs = ttftMs,
        decodeDurationMs = if (firstTokenAtMs > 0) lastTokenAtMs - firstTokenAtMs else 0,
        outputTokenCount = if (deltaCount > 0) deltaCount else 1,
        promptTokenCount = promptTokens,
      )
    Log.d(TAG, "Benchmark turn: ttft=${result.timeToFirstTokenMs}ms tps=${result.decodeTokensPerSecond}")
    return result
  }
}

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
import com.google.ai.edge.litertlm.InternalJsonTool
import com.google.ai.edge.litertlm.ToolProvider
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser

private const val TAG = "RemoteToolBridge"

/**
 * Bridges the app's LiteRT-LM [ToolProvider] objects into OpenAI function-calling JSON so that
 * skills and MCP tools work with PC-hosted models (experimental, behind a feature flag).
 *
 * The LiteRT-LM SDK builds its tool descriptors with OpenAI-compatible JSON internally
 * (`InternalJsonTool.getToolDescription()` and `ToolCall.toJson()` both emit
 * `{"type":"function","function":{...}}` shapes), so the descriptors are reused verbatim.
 * `provideTools()` is internal to the SDK, so it is reached via reflection with a tolerant
 * method lookup; when reflection fails, tools are silently unavailable and chat continues
 * to work normally.
 */
object RemoteToolBridge {

  /** Extracts the SDK's internal name → [InternalJsonTool] map from a [ToolProvider]. */
  private fun provideTools(provider: ToolProvider): Map<String, InternalJsonTool>? =
    try {
      val method =
        provider.javaClass.methods.firstOrNull { method ->
          method.name.startsWith("provideTools") &&
            method.parameterCount == 0 &&
            Map::class.java.isAssignableFrom(method.returnType)
        } ?: return null
      @Suppress("UNCHECKED_CAST")
      method.invoke(provider) as? Map<String, InternalJsonTool>
    } catch (e: Exception) {
      Log.w(TAG, "Failed to read tools from provider: ${e.message}")
      null
    }

  /** Builds the OpenAI `tools` request array from the given providers, or null when empty. */
  fun toolsToJsonArray(tools: List<ToolProvider>): JsonArray? {
    val array = JsonArray()
    for (provider in tools) {
      val toolMap = provideTools(provider) ?: continue
      for ((_, jsonTool) in toolMap) {
        try {
          // InternalJsonTool declares getToolDescription() as a plain function (not a val), so
          // Kotlin property syntax does not apply — call the getter directly.
          val descriptor = jsonTool.getToolDescription()
          when {
            descriptor == null -> continue
            descriptor.has("function") -> array.add(descriptor)
            else ->
              array.add(
                JsonObject().apply {
                  addProperty("type", "function")
                  add("function", descriptor)
                }
              )
          }
        } catch (e: Exception) {
          Log.w(TAG, "Failed to serialize tool descriptor", e)
        }
      }
    }
    return if (array.size() > 0) array else null
  }

  /**
   * Executes streamed tool calls and returns one `role="tool"` entry per call. Failures are
   * returned to the model as error text, mirroring how the on-device tool loop behaves.
   */
  fun executeToolCalls(calls: JsonArray, tools: List<ToolProvider>): List<OpenAiChatEntry> {
    val entries = mutableListOf<OpenAiChatEntry>()
    val toolMap = mutableMapOf<String, InternalJsonTool>()
    for (provider in tools) {
      provideTools(provider)?.let { toolMap.putAll(it) }
    }
    for (callElement in calls) {
      val call = callElement.asJsonObject
      val callId = call.get("id")?.asString ?: ""
      val function = call.getAsJsonObject("function")
      val name = function?.get("name")?.asString ?: ""
      val argumentsRaw = function?.get("arguments")?.asString ?: "{}"
      if (name.isBlank()) {
        continue
      }
      val tool = toolMap[name]
      val resultContent =
        when {
          tool == null ->
            "Error: tool '$name' is not available on this device."
          else ->
            try {
              val args = JsonParser.parseString(if (argumentsRaw.isBlank()) "{}" else argumentsRaw)
              val params =
                if (args.isJsonObject) {
                  args.asJsonObject
                } else {
                  JsonObject()
                }
              val result = tool.execute(params)
              when (result) {
                null -> "ok"
                is String -> result
                else -> result.toString()
              }
            } catch (e: Exception) {
              Log.w(TAG, "Tool '$name' failed", e)
              "Error running tool '$name': ${e.message}"
            }
        }
      entries.add(
        OpenAiChatEntry(role = "tool", content = resultContent, toolCallId = callId.ifBlank { name })
      )
    }
    return entries
  }

  /** Reads the experimental tools flag stamped on the remote model by the factory. */
  fun toolsFlagFromModel(model: com.google.ai.edge.gallery.data.Model): Boolean =
    model.configValues[RemoteConfigKeys.TOOLS_ENABLED.label] as? Boolean ?: false
}

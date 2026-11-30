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

import com.google.ai.edge.gallery.data.ConfigKey
import com.google.ai.edge.gallery.data.Model
import com.google.ai.edge.gallery.data.RuntimeType
import kotlinx.serialization.Serializable

/**
 * OpenEdge Gallery fork: BYOK (bring-your-own-key) support for models hosted by an
 * OpenAI-compatible server (llama.cpp server, LM Studio, Ollama, vLLM, OpenRouter, ...) running
 * on a PC in the same local network as the phone.
 *
 * This file is self-contained on purpose: connection details are stamped onto each remote
 * [Model]'s config values so the runtime helper needs no dependency injection, keeping the diff
 * against upstream minimal and future upstream merges trivial.
 */

/** One saved server connection. Multi-profile ready: v1 always uses a single "default" profile. */
@Serializable
data class RemoteServerProfile(
  val id: String = DEFAULT_PROFILE_ID,
  val name: String = "My PC",
  /** e.g. "http://192.168.1.20:8080/v1". Normalized by [normalizeBaseUrl]. */
  val baseUrl: String = "",
  /** Sent as `Authorization: Bearer <key>` when non-empty. */
  val apiKey: String = "",
  /** Model ids discovered from `GET /v1/models`, most recent probe first. */
  val modelIds: List<String> = emptyList(),
  /** The model id remote chat requests are sent with. */
  val activeModelId: String = "",
  /** Experimental: expose skills + MCP tools via OpenAI function calling. */
  val toolsEnabled: Boolean = false,
  /** Probe the server periodically and auto-refresh the detected model list. */
  val autoConnect: Boolean = true,
) {
  val isConfigured: Boolean
    get() = baseUrl.isNotBlank()
}

/** Root state persisted to disk. The list shape keeps a future multi-server UI migration-free. */
@Serializable
data class RemoteServerState(
  val profiles: List<RemoteServerProfile> = listOf(RemoteServerProfile()),
  val activeProfileId: String = DEFAULT_PROFILE_ID,
) {
  val activeProfile: RemoteServerProfile
    get() = profiles.firstOrNull { it.id == activeProfileId } ?: profiles.firstOrNull()
      ?: RemoteServerProfile()
}

const val DEFAULT_PROFILE_ID = "default"

/**
 * Normalizes user-entered base URLs:
 *  - trims whitespace and trailing slashes
 *  - adds an http:// scheme when missing
 *  - drops a trailing "/chat/completions" or "/completions" segment
 *  - appends the "v1" path segment when absent (llama.cpp server, LM Studio, Ollama and vLLM all
 *    expose the OpenAI protocol under /v1)
 */
fun normalizeBaseUrl(input: String): String {
  var url = input.trim()
  if (url.isEmpty()) {
    return ""
  }
  if (!url.startsWith("http://") && !url.startsWith("https://")) {
    url = "http://$url"
  }
  url = url.trimEnd('/')
  for (suffix in listOf("/chat/completions", "/completions")) {
    if (url.endsWith(suffix)) {
      url = url.removeSuffix(suffix)
    }
  }
  url = url.trimEnd('/')
  if (!url.endsWith("/v1")) {
    url = "$url/v1"
  }
  return url
}

/** Config keys stamped onto remote [Model] instances so the runtime can read them without DI. */
object RemoteConfigKeys {
  val BASE_URL = ConfigKey("remote_base_url", "Base URL", 0)
  val API_KEY = ConfigKey("remote_api_key", "API key", 0)
  val MODEL_ID = ConfigKey("remote_model_id", "Model ID", 0)
  val TOOLS_ENABLED = ConfigKey("remote_tools_enabled", "Agent tools (experimental)", 0)
}

fun Model.remoteBaseUrl(): String = configValues[RemoteConfigKeys.BASE_URL.label] as? String ?: ""

fun Model.remoteApiKey(): String = configValues[RemoteConfigKeys.API_KEY.label] as? String ?: ""

fun Model.remoteModelId(): String = configValues[RemoteConfigKeys.MODEL_ID.label] as? String ?: ""

fun Model.remoteToolsEnabled(): Boolean =
  configValues[RemoteConfigKeys.TOOLS_ENABLED.label] as? Boolean ?: false

/** Cheap heuristic token estimate (~3.5 chars/token) for context accounting on remote models. */
fun estimateRemoteTokens(text: String): Int = Math.ceil(text.length / 3.5).toInt()

/** Marker used by the model factory; safe to import without pulling in runtime code. */
val RuntimeType.isRemoteOpenAiRuntime: Boolean
  get() = this == RuntimeType.REMOTE_OPENAI

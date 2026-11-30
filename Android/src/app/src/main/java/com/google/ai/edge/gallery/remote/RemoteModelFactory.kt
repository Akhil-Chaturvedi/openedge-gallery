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

import com.google.ai.edge.gallery.data.Accelerator
import com.google.ai.edge.gallery.data.BackendSpec
import com.google.ai.edge.gallery.data.BuiltInTaskId
import com.google.ai.edge.gallery.data.LlmProfile
import com.google.ai.edge.gallery.data.Model
import com.google.ai.edge.gallery.data.ModelDownloadStatus
import com.google.ai.edge.gallery.data.ModelDownloadStatusType
import com.google.ai.edge.gallery.data.NumberSliderConfig
import com.google.ai.edge.gallery.data.RuntimeType
import com.google.ai.edge.gallery.data.ValueType

/**
 * Builds [Model] entries for the remote (BYOK) server so its models appear in the app's native
 * model lists and can be switched with the existing model picker UI.
 */
object RemoteModelFactory {

  /** Prefix for remote model names; used to identify remote entries at refresh time. */
  const val REMOTE_MODEL_NAME_PREFIX = "remote_"

  /** Name of the always-present entry that guides users to the connection settings. */
  const val PLACEHOLDER_MODEL_NAME = "${REMOTE_MODEL_NAME_PREFIX}connect"

  /** Tasks the placeholder entry is injected into so the settings are always reachable. */
  val placeholderTaskIds =
    listOf(BuiltInTaskId.LLM_CHAT, BuiltInTaskId.LLM_PROMPT_LAB)

  /** Tasks detected remote models are injected into. */
  val modelTaskIds =
    listOf(BuiltInTaskId.LLM_CHAT, BuiltInTaskId.LLM_PROMPT_LAB)

  /** Tasks remote models are additionally injected into when the experimental tools flag is on. */
  val toolsTaskIds = listOf(BuiltInTaskId.LLM_AGENT_CHAT)

  fun isRemoteModelName(name: String): Boolean = name.startsWith(REMOTE_MODEL_NAME_PREFIX)

  /**
   * The always-present "Connect to a remote server" entry. Initializing it fails with a helpful
   * error until the user configures a server, mirroring how un-downloaded on-device models
   * surface a download panel.
   */
  fun createPlaceholderModel(): Model {
    val model =
      Model(
        name = PLACEHOLDER_MODEL_NAME,
        displayName = "Remote models",
        info =
          "**Remote models.** Point the app at any OpenAI-compatible server — llama.cpp " +
            "server, LM Studio, Ollama or vLLM on your network, or an OpenAI-compatible API " +
            "provider (OpenRouter, ...) with your own API key — and the models it hosts appear " +
            "here, ready to chat, benchmark, and (experimentally) use agent tools.\n\nOpen the " +
            "**Remote models** settings from this model's top bar to enter the base URL and " +
            "(optional) API key.",
        // The gear button in the model page top bar requires non-empty configs; sliders keep it
        // visible for the placeholder entry too.
        configs =
          listOf(
            createTopPSliderConfig(defaultValue = 0.95f),
            createTemperatureSliderConfig(defaultValue = 0.8f),
          ),
        llmProfile = LlmProfile(maxTokens = 8192),
        backendSpec =
          BackendSpec(runtimeType = RuntimeType.REMOTE_OPENAI, accelerators = listOf(Accelerator.CPU)),
        supportImage = false,
        supportAudio = false,
      )
    model.preProcess()
    stampConnection(model = model, profile = RemoteServerProfile())
    return model
  }

  /** One chat-ready entry per model id discovered on the server. */
  fun createModelForServerModel(profile: RemoteServerProfile, modelId: String): Model {
    val configs =
      listOf(
        createTopPSliderConfig(defaultValue = 0.95f),
        createTemperatureSliderConfig(defaultValue = 0.8f),
      )
    val model =
      Model(
        name = remoteModelName(modelId),
        displayName = modelId,
        info =
          "Served by **${profile.name}**.\n\n" +
            "- Server: `${profile.baseUrl}`\n" +
            "- Model id: `$modelId`\n\n" +
            "Use the **Remote models** settings in the top bar to switch servers, refresh " +
            "the detected model list, or toggle the experimental agent-tools support.",
        configs = configs,
        llmProfile = LlmProfile(maxTokens = 8192),
        backendSpec =
          BackendSpec(runtimeType = RuntimeType.REMOTE_OPENAI, accelerators = listOf(Accelerator.CPU)),
        supportImage = false,
        supportAudio = false,
        showRunAgainButton = true,
      )
    model.preProcess()
    stampConnection(model = model, profile = profile.copy(activeModelId = modelId))
    return model
  }

  /** Unique, stable model name for a server-side model id ("gemma:latest" → "remote_gemma_latest"). */
  fun remoteModelName(modelId: String): String {
    val sanitized = modelId.replace(Regex("[^a-zA-Z0-9_-]"), "_")
    return "$REMOTE_MODEL_NAME_PREFIX$sanitized"
  }

  /** Stamps the connection details onto the model so the runtime helper needs no DI. */
  private fun stampConnection(model: Model, profile: RemoteServerProfile) {
    model.configValues =
      model.configValues +
        mapOf(
          RemoteConfigKeys.BASE_URL.label to normalizeBaseUrl(profile.baseUrl),
          RemoteConfigKeys.API_KEY.label to profile.apiKey,
          RemoteConfigKeys.MODEL_ID.label to profile.activeModelId,
          RemoteConfigKeys.TOOLS_ENABLED.label to profile.toolsEnabled,
        )
  }

  /** Download status for remote entries: always "ready", mirroring system-managed runtimes. */
  fun readyDownloadStatus(): ModelDownloadStatus =
    ModelDownloadStatus(status = ModelDownloadStatusType.SUCCEEDED)

  // ---------------------------------------------------------------------------
  // Slider configs. Upstream's createTemperatureSliderConfig/createTopPSliderConfig in
  // data/Config.kt are file-private, so the fork carries byte-identical local copies here
  // (same keys, bounds and value types) to keep the sampling sliders consistent with the
  // native models' UI.
  // ---------------------------------------------------------------------------

  private const val MIN_TOPP = 0.0f
  private const val MAX_TOPP = 1.0f
  private const val MIN_TEMPERATURE = 0.0f
  private const val MAX_TEMPERATURE = 2.0f

  private fun createTopPSliderConfig(
    key: com.google.ai.edge.gallery.data.ConfigKey = com.google.ai.edge.gallery.data.ConfigKeys.TOPP,
    defaultValue: Float = com.google.ai.edge.gallery.data.DEFAULT_TOPP,
  ): NumberSliderConfig =
    NumberSliderConfig(
      key = key,
      sliderMin = MIN_TOPP,
      sliderMax = MAX_TOPP,
      defaultValue = defaultValue,
      valueType = ValueType.FLOAT,
    )

  private fun createTemperatureSliderConfig(
    key: com.google.ai.edge.gallery.data.ConfigKey =
      com.google.ai.edge.gallery.data.ConfigKeys.TEMPERATURE,
    sliderMax: Float = MAX_TEMPERATURE,
    defaultValue: Float = com.google.ai.edge.gallery.data.DEFAULT_TEMPERATURE,
  ): NumberSliderConfig =
    NumberSliderConfig(
      key = key,
      sliderMin = MIN_TEMPERATURE,
      sliderMax = sliderMax,
      defaultValue = defaultValue,
      valueType = ValueType.FLOAT,
    )
}

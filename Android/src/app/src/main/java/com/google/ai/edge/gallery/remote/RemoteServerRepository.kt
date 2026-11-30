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
import android.util.Log
import androidx.datastore.core.DataStore
import com.google.ai.edge.gallery.di.IoDispatcher
import com.google.gson.JsonParser
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAG = "RemoteServerRepo"
private const val CONNECT_TIMEOUT_MS = 4_000
private const val READ_TIMEOUT_MS = 8_000
private const val PROBE_INTERVAL_MS = 15_000L

/** Reachability of the configured server, surfaced as a health dot in the UI. */
data class RemoteServerHealth(
  val state: State = State.UNCONFIGURED,
  val latencyMs: Long? = null,
  val message: String? = null,
  val checkedAtMs: Long = 0L,
) {
  enum class State { UNCONFIGURED, CHECKING, UP, DOWN }
}

/**
 * Persists the BYOK server profile, probes reachability for the health dot, and discovers the
 * models the server exposes via `GET /v1/models` (spoken by llama.cpp server, LM Studio, Ollama,
 * vLLM, OpenAI, OpenRouter, ...).
 */
@Singleton
class RemoteServerRepository
@Inject
constructor(
  @ApplicationContext private val appContext: Context,
  private val remoteServerDataStore: DataStore<RemoteServerState>,
  @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {

  private val _settings = MutableStateFlow(RemoteServerState())
  val settings: StateFlow<RemoteServerState> = _settings.asStateFlow()

  private val _health = MutableStateFlow(RemoteServerHealth())
  val health: StateFlow<RemoteServerHealth> = _health.asStateFlow()

  private val _detectedModels = MutableStateFlow<List<String>>(emptyList())
  val detectedModels: StateFlow<List<String>> = _detectedModels.asStateFlow()

  private val probeScope = CoroutineScope(SupervisorJob() + ioDispatcher)

  init {
    // Hydrate from disk, then start the health probe loop.
    probeScope.launch {
      _settings.value = remoteServerDataStore.data.first()
      _detectedModels.value = _settings.value.activeProfile.modelIds
      startProbeLoop()
    }
  }

  /** The active profile (v1: a single "default" profile; the schema is multi-profile ready). */
  fun activeProfile(): RemoteServerProfile = _settings.value.activeProfile

  /**
   * Saves the server connection settings, re-probes immediately, and refreshes the detected
   * model list. Invoked by the settings dialog after the user edits and saves.
   */
  suspend fun saveSettings(update: (RemoteServerProfile) -> RemoteServerProfile) {
    withContext(ioDispatcher) {
      val newState =
        remoteServerDataStore.updateData { state ->
          state.copy(profiles = state.profiles.map { profile -> update(profile) })
        }
      _settings.value = newState
      val profile = newState.activeProfile
      _detectedModels.value = profile.modelIds
      refreshHealthAndModels(profile, notifyOnModelChange = true)
    }
  }

  /** Immediate reachability check + model discovery; returns the detected model ids. */
  suspend fun probeNow(): List<String> =
    withContext(ioDispatcher) {
      val profile = _settings.value.activeProfile
      refreshHealthAndModels(profile, notifyOnModelChange = true)
      _detectedModels.value
    }

  private fun startProbeLoop() {
    probeScope.launch {
      while (isActive) {
        delay(PROBE_INTERVAL_MS)
        val profile = _settings.value.activeProfile
        if (!profile.isConfigured || !profile.autoConnect) {
          if (!profile.isConfigured) {
            _health.value =
              RemoteServerHealth(state = RemoteServerHealth.State.UNCONFIGURED, checkedAtMs = now())
          }
          continue
        }
        try {
          refreshHealthAndModels(profile, notifyOnModelChange = true)
        } catch (e: Exception) {
          Log.w(TAG, "Probe failed: ${e.message}")
        }
      }
    }
  }

  private suspend fun refreshHealthAndModels(
    profile: RemoteServerProfile,
    notifyOnModelChange: Boolean,
  ) {
    if (!profile.isConfigured) {
      _health.value =
        RemoteServerHealth(state = RemoteServerHealth.State.UNCONFIGURED, checkedAtMs = now())
      return
    }
    _health.update { it.copy(state = RemoteServerHealth.State.CHECKING) }
    try {
      val (latencyMs, modelIds) = fetchModelsWithLatency(baseUrl = profile.baseUrl, apiKey = profile.apiKey)
      _health.value =
        RemoteServerHealth(
          state = RemoteServerHealth.State.UP,
          latencyMs = latencyMs,
          message = null,
          checkedAtMs = now(),
        )
      val changed = modelIds != profile.modelIds
      _detectedModels.value = modelIds
      if (changed && notifyOnModelChange) {
        // Persist the discovered list; keep the active model if it is still present.
        remoteServerDataStore.updateData { state ->
          state.copy(
            profiles =
              state.profiles.map { current ->
                if (current.id == profile.id) {
                  current.copy(
                    modelIds = modelIds,
                    activeModelId =
                      if (modelIds.contains(current.activeModelId)) current.activeModelId
                      else modelIds.firstOrNull() ?: "",
                  )
                } else {
                  current
                }
              },
          )
        }
        _settings.value = remoteServerDataStore.data.first()
      }
    } catch (e: Exception) {
      Log.d(TAG, "Server unreachable: ${e.message}")
      _health.value =
        RemoteServerHealth(
          state = RemoteServerHealth.State.DOWN,
          latencyMs = null,
          message = e.message ?: "unreachable",
          checkedAtMs = now(),
        )
    }
  }

  /** GET /models → parsed model ids. Public for the settings dialog's "Detect models" button. */
  suspend fun fetchModels(baseUrl: String, apiKey: String): List<String> =
    withContext(ioDispatcher) { fetchModelsWithLatency(baseUrl, apiKey).second }

  private fun fetchModelsWithLatency(
    baseUrl: String,
    apiKey: String,
  ): Pair<Long, List<String>> {
    val url = URL("${normalizeBaseUrl(baseUrl)}/models")
    val startedAt = System.currentTimeMillis()
    var connection: HttpURLConnection? = null
    try {
      connection = (url.openConnection() as HttpURLConnection).apply {
        connectTimeout = CONNECT_TIMEOUT_MS
        readTimeout = READ_TIMEOUT_MS
        requestMethod = "GET"
        if (apiKey.isNotBlank()) {
          setRequestProperty("Authorization", "Bearer $apiKey")
        }
        setRequestProperty("Accept", "application/json")
      }
      val code = connection.responseCode
      if (code !in 200..299) {
        throw IOException("HTTP $code")
      }
      val body = connection.inputStream.use { it.readBytes().decodeToString() }
      val latencyMs = System.currentTimeMillis() - startedAt
      return Pair(latencyMs, parseModelsResponse(body))
    } finally {
      connection?.disconnect()
    }
  }

  /**
   * Parses an OpenAI-style `{"data":[{"id":"..."}]}` response. Tolerates servers that return a
   * bare array or Ollama's native `{"models":[...]}` shape.
   */
  internal fun parseModelsResponse(body: String): List<String> {
    return try {
      val root = JsonParser.parseString(body)
      val ids = mutableListOf<String>()
      when {
        root.isJsonObject && root.asJsonObject.has("data") ->
          root.asJsonObject
            .getAsJsonArray("data")
            .forEach { element ->
              val id = element.asJsonObject?.get("id")?.asString
              if (!id.isNullOrBlank()) {
                ids.add(id)
              }
            }
        root.isJsonObject && root.asJsonObject.has("models") ->
          root.asJsonObject
            .getAsJsonArray("models")
            .forEach { element ->
              val obj = element.asJsonObject
              val id =
                obj?.get("id")?.asString ?: obj?.get("name")?.asString ?: obj?.get("model")?.asString
              if (!id.isNullOrBlank()) {
                ids.add(id)
              }
            }
        root.isJsonArray ->
          root.asJsonArray.forEach { element ->
            val id =
              element.asJsonObject?.get("id")?.asString ?: element.asJsonObject?.get("name")?.asString
            if (!id.isNullOrBlank()) {
              ids.add(id)
            }
          }
      }
      ids.distinct()
    } catch (e: Exception) {
      Log.w(TAG, "Failed to parse /models response", e)
      emptyList()
    }
  }

  private fun now(): Long = System.currentTimeMillis()

  companion object {
    /**
     * Minimal unconfigured instance for construction paths that bypass Hilt (upstream's
     * secondary [com.google.ai.edge.gallery.ui.modelmanager.ModelManagerViewModel] constructors
     * used by tests and previews). Backed by an in-memory store; never touches disk.
     */
    fun createUnconfiguredFallback(@ApplicationContext context: Context): RemoteServerRepository =
      RemoteServerRepository(
        appContext = context,
        remoteServerDataStore = InMemoryDataStore(RemoteServerState()),
        ioDispatcher = kotlinx.coroutines.Dispatchers.Unconfined,
      )
  }
}

/** Tiny in-memory [DataStore] used by [RemoteServerRepository.createUnconfiguredFallback]. */
private class InMemoryDataStore<T>(initial: T) : DataStore<T> {
  private val state = MutableStateFlow(initial)

  override val data: kotlinx.coroutines.flow.Flow<T>
    get() = state

  override suspend fun updateData(transform: suspend (t: T) -> T): T {
    while (true) {
      val current = state.value
      val next = transform(current)
      if (state.compareAndSet(current, next)) {
        return next
      }
    }
  }
}

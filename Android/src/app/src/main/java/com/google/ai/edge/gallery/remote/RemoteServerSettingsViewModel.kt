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

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** Backs the PC server (BYOK) settings dialog. */
@HiltViewModel
class RemoteServerSettingsViewModel
@Inject
constructor(private val repository: RemoteServerRepository) : ViewModel() {

  val settings: StateFlow<RemoteServerState> = repository.settings

  val health: StateFlow<RemoteServerHealth> = repository.health

  val detectedModels: StateFlow<List<String>> = repository.detectedModels

  private val _probing = MutableStateFlow(false)
  val probing: StateFlow<Boolean> = _probing.asStateFlow()

  private val _probeError = MutableStateFlow("")
  val probeError: StateFlow<String> = _probeError.asStateFlow()

  /** Non-persisted result of the latest "Detect models" action (shown before saving). */
  private val _liveModels = MutableStateFlow<List<String>>(emptyList())
  val liveModels: StateFlow<List<String>> = _liveModels.asStateFlow()

  fun save(
    baseUrl: String,
    apiKey: String,
    activeModelId: String,
    toolsEnabled: Boolean,
    onSaved: () -> Unit,
  ) {
    viewModelScope.launch {
      repository.saveSettings { profile ->
        profile.copy(
          baseUrl = normalizeBaseUrl(baseUrl),
          apiKey = apiKey.trim(),
          activeModelId = activeModelId,
          toolsEnabled = toolsEnabled,
        )
      }
      onSaved()
    }
  }

  /** Runs the "Detect models" action: immediate reachability check + /v1/models discovery. */
  fun detectModels(baseUrlInput: String, apiKeyInput: String) {
    val baseUrl = normalizeBaseUrl(baseUrlInput)
    if (baseUrl.isBlank()) {
      _probeError.value = "Enter a base URL first."
      return
    }
    _probing.value = true
    _probeError.value = ""
    viewModelScope.launch {
      try {
        // Probe with the typed values so results appear before anything is saved.
        val models = repository.fetchModels(baseUrl = baseUrl, apiKey = apiKeyInput.trim())
        _probeError.value = ""
        _liveModels.value = models
      } catch (e: Exception) {
        _probeError.value = e.message ?: "Server unreachable"
      } finally {
        _probing.value = false
      }
    }
  }

  fun clearProbeError() {
    _probeError.value = ""
  }
}

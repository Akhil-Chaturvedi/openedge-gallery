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

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CloudQueue
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.ai.edge.gallery.R

/**
 * PC server (BYOK) settings dialog. Mirrors the app's existing settings-dialog design language
 * (see `ui/home/SettingsDialog.kt`): a plain `Dialog` with labeled text fields, switches, radio
 * rows, and theme-aware status colors.
 *
 * Reachability of the configured server is shown as a status dot with a text line; model ids
 * discovered via `GET /v1/models` are selectable radio rows and map to the model entries injected
 * into the app's native model lists.
 */
@Composable
fun RemoteServerSettingsDialog(
  onDismissed: () -> Unit,
  onSaved: () -> Unit,
  onOpenSamplingParams: () -> Unit,
  viewModel: RemoteServerSettingsViewModel = hiltViewModel(),
) {
  val settings by viewModel.settings.collectAsStateWithLifecycle()
  val health by viewModel.health.collectAsStateWithLifecycle()
  val detectedModels by viewModel.detectedModels.collectAsStateWithLifecycle()
  val liveModels by viewModel.liveModels.collectAsStateWithLifecycle()
  val probing by viewModel.probing.collectAsStateWithLifecycle()
  val probeError by viewModel.probeError.collectAsStateWithLifecycle()

  val profile = settings.activeProfile
  var baseUrlInput by remember { mutableStateOf(profile.baseUrl) }
  var apiKeyInput by remember { mutableStateOf(profile.apiKey) }
  var selectedModelId by remember { mutableStateOf(profile.activeModelId) }
  var toolsEnabled by remember { mutableStateOf(profile.toolsEnabled) }

  // Keep inputs in sync when the saved profile changes underneath (e.g. background discovery).
  LaunchedEffect(profile.baseUrl, profile.apiKey, profile.activeModelId, profile.toolsEnabled) {
    if (!baseUrlInput.startsWith("http")) {
      baseUrlInput = profile.baseUrl
    }
  }

  val modelsToShow = if (liveModels.isNotEmpty()) liveModels else detectedModels

  fun onDetectClicked() {
    // Probe with the typed values so results appear before anything is saved.
    viewModel.detectModels(baseUrl = baseUrlInput, apiKey = apiKeyInput)
  }

  AlertDialog(
    onDismissRequest = onDismissed,
    icon = { Icon(imageVector = Icons.Rounded.CloudQueue, contentDescription = null) },
    title = {
      Row(verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.remote_settings_title))
        Spacer(modifier = Modifier.width(10.dp))
        RemoteServerStatusDot(health = health)
      }
    },
    text = {
      Column(
        modifier = Modifier.verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(10.dp),
      ) {
        Text(
          text = stringResource(R.string.remote_settings_desc),
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        RemoteServerStatusLine(health = health)

        OutlinedTextField(
          value = baseUrlInput,
          onValueChange = { baseUrlInput = it },
          label = { Text(stringResource(R.string.remote_settings_base_url_label)) },
          singleLine = true,
          modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
          value = apiKeyInput,
          onValueChange = { apiKeyInput = it },
          label = { Text(stringResource(R.string.remote_settings_api_key_label)) },
          singleLine = true,
          modifier = Modifier.fillMaxWidth(),
        )

        Row(verticalAlignment = Alignment.CenterVertically) {
          OutlinedButton(
            onClick = { onDetectClicked() },
            enabled = !probing && baseUrlInput.isNotBlank(),
          ) {
            Text(stringResource(R.string.remote_settings_fetch_models))
          }
          if (probing) {
            Spacer(modifier = Modifier.width(10.dp))
            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
          }
        }
        if (probeError.isNotBlank()) {
          Text(
            text = probeError,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
          )
        }

        if (modelsToShow.isNotEmpty()) {
          Text(
            text = stringResource(R.string.remote_models_chip_n, modelsToShow.size),
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
          )
          Column(modifier = Modifier.height(180.dp)) {
            modelsToShow.take(24).forEach { modelId ->
              Row(
                modifier =
                  Modifier.fillMaxWidth().padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
              ) {
                RadioButton(
                  selected = modelId == selectedModelId,
                  onClick = { selectedModelId = modelId },
                )
                Text(
                  text = modelId,
                  style = MaterialTheme.typography.bodyMedium,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis,
                )
              }
            }
          }
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
          Column(modifier = Modifier.weight(1f)) {
            Text(stringResource(R.string.remote_settings_tools_label))
            Text(
              text = stringResource(R.string.remote_settings_tools_desc),
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
          Switch(checked = toolsEnabled, onCheckedChange = { toolsEnabled = it })
        }

        TextButton(onClick = onOpenSamplingParams) {
          Text(stringResource(R.string.remote_settings_open_sampling))
        }
      }
    },
    confirmButton = {
      Button(
        onClick = {
          viewModel.save(
            baseUrl = baseUrlInput,
            apiKey = apiKeyInput,
            activeModelId = selectedModelId,
            toolsEnabled = toolsEnabled,
          ) {
            onSaved()
          }
          onDismissed()
        },
        enabled = baseUrlInput.isNotBlank(),
      ) {
        Text(stringResource(R.string.remote_settings_save))
      }
    },
    dismissButton = {
      TextButton(onClick = onDismissed) {
        Text(stringResource(R.string.remote_settings_close))
      }
    },
  )
}

/** Theme-aware reachability dot: green when up, red when down, pulsing while checking. */
@Composable
fun RemoteServerStatusDot(health: RemoteServerHealth, modifier: Modifier = Modifier) {
  val color =
    when (health.state) {
      RemoteServerHealth.State.UP -> Color(0xFF2E9E5B)
      RemoteServerHealth.State.DOWN -> MaterialTheme.colorScheme.error
      RemoteServerHealth.State.CHECKING -> MaterialTheme.colorScheme.tertiary
      RemoteServerHealth.State.UNCONFIGURED -> MaterialTheme.colorScheme.onSurfaceVariant
    }
  var pulsing = health.state == RemoteServerHealth.State.CHECKING
  val alpha: Float =
    if (pulsing) {
      val transition = rememberInfiniteTransition(label = "remoteStatusDot")
      val animated by
        transition.animateFloat(
          initialValue = 0.35f,
          targetValue = 1f,
          animationSpec =
            infiniteRepeatable(
              animation = tween(durationMillis = 700, easing = LinearEasing),
              repeatMode = RepeatMode.Reverse,
            ),
          label = "remoteStatusDotAlpha",
        )
      animated
    } else {
      1f
    }
  Box(
    modifier =
      modifier
        .size(10.dp)
        .alpha(alpha)
        .background(color = color, shape = CircleShape)
  )
}

@Composable
private fun RemoteServerStatusLine(health: RemoteServerHealth) {
  val text =
    when (health.state) {
      RemoteServerHealth.State.UP ->
        health.latencyMs?.let { stringResource(R.string.remote_status_up, it.toInt()) }
            ?: stringResource(R.string.remote_status_checking)
      RemoteServerHealth.State.DOWN ->
        stringResource(R.string.remote_status_down, health.message ?: "unreachable")
      RemoteServerHealth.State.CHECKING -> stringResource(R.string.remote_status_checking)
      RemoteServerHealth.State.UNCONFIGURED -> stringResource(R.string.remote_status_unconfigured)
    }
  Row(verticalAlignment = Alignment.CenterVertically) {
    RemoteServerStatusDot(health = health)
    Spacer(modifier = Modifier.width(8.dp))
    Text(text = text, style = MaterialTheme.typography.bodySmall)
  }
}

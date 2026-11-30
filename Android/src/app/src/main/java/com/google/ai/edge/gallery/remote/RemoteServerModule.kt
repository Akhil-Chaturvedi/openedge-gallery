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
import androidx.datastore.core.DataStore
import androidx.datastore.core.DataStoreFactory
import androidx.datastore.core.Serializer
import android.util.Log
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import javax.inject.Singleton
import kotlinx.serialization.json.Json

private const val TAG = "RemoteServerModule"
private const val STORE_FILE_NAME = "remote_server_state.json"

/** Single-line JSON serializer for the multi-ready [RemoteServerState] DataStore. */
private class RemoteServerStateSerializer : Serializer<RemoteServerState> {
  private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

  override val defaultValue: RemoteServerState = RemoteServerState()

  override suspend fun readFrom(input: InputStream): RemoteServerState =
    try {
      json.decodeFromString(RemoteServerState.serializer(), input.readBytes().decodeToString())
    } catch (e: Exception) {
      Log.w(TAG, "Failed to read remote server state, using default", e)
      defaultValue
    }

  override suspend fun writeTo(t: RemoteServerState, output: OutputStream) {
    output.write(json.encodeToString(RemoteServerState.serializer(), t).encodeToByteArray())
  }
}

/** Hilt wiring for the BYOK remote-server stack. Entirely additive to upstream. */
@Module
@InstallIn(SingletonComponent::class)
object RemoteServerModule {

  @Provides
  @Singleton
  fun provideRemoteServerDataStore(
    @ApplicationContext context: Context,
  ): DataStore<RemoteServerState> =
    DataStoreFactory.create(
      serializer = RemoteServerStateSerializer(),
      produceFile = { File(context.filesDir, STORE_FILE_NAME) },
    )
}

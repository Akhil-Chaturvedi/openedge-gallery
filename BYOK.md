# OpenEdge Gallery — BYOK (bring your own key) fork of google-ai-edge/gallery

This fork adds **remote models** to the AI Edge Gallery app. Point it at any
**OpenAI-compatible server** (llama.cpp `llama-server`, LM Studio, Ollama, vLLM, OpenRouter, ...)
— self-hosted on a PC in your network or a hosted API provider — enter the base URL + API key,
and the models that server hosts appear in the app's native model lists — ready for chat,
Prompt Lab, benchmarking and (experimentally) agent tools with skills and MCP.

On-device LiteRT-LM models keep working exactly as upstream. Nothing was removed.

---

## Quick start

### 1. Host a model on your PC

**llama.cpp server** (what this fork was tested against):

```bash
llama-server -m /path/to/model.gguf --host 0.0.0.0 --port 8080 --jinja
```

- `--host 0.0.0.0` is required so the phone can reach the PC (not just localhost).
- `--jinja` enables the OpenAI tool-calling endpoint used by the experimental agent tools.
- Add `--reasoning-format deepseek` (or `auto`) to stream thinking into the app's thinking UI.

**Ollama**: `OLLAMA_HOST=0.0.0.0 ollama serve` (endpoint `http://<pc-ip>:11434/v1`)

**LM Studio**: enable the local server and "serve on network" (endpoint `http://<pc-ip>:1234/v1`)

### 2. Connect the phone

1. Phone and PC on the same Wi-Fi/router (same subnet).
2. Open the app → pick the **Remote models** entry in AI Chat.
3. Tap the gear (top right) → **Remote models** dialog opens.
4. Enter `http://<pc-ip>:8080/v1` (API key only if your server requires one).
5. Tap **Detect models** → pick a model → **Save**.

One model entry appears per detected model, so you can **switch between them with the app's
existing model picker**, exactly like switching Gemma variants. The dot next to the model name is
the live reachability indicator (green = reachable, pulsing = checking, red = offline), refreshed
every 15 seconds and re-probed on save.

### 3. Firewall note (Windows)

The first time llama-server opens a port, Windows Defender asks for permission — allow it on
**private networks**. Linux users: `sudo ufw allow 8080/tcp` if ufw is enabled.

## Naming (deliberate choice)

The app UI consistently says **Remote models** — intentionally vague about where the server
runs. A "remote model" can be served by your own hardware (llama.cpp, Ollama, LM Studio or
vLLM on the same router) **or** by a hosted OpenAI-compatible API provider behind your own
API key (OpenRouter, Together, ...) — both are first-class and the UI never prefers one
wording over the other. "BYOK" (bring your own key / server) appears only in this document
and in code comments as the internal shorthand; users never see it.

## Features

| Feature | Status |
| --- | --- |
| Chat + Prompt Lab against any OpenAI-compatible endpoint | stable |
| `/v1/models` auto-detection + per-model entries | stable |
| Streaming with stop button, image attachments (vision servers) | stable |
| Reachability health dot + auto re-probe | stable |
| Benchmark: TTFT, decode tok/s, prefill tok/s over N network runs | stable |
| `reasoning_content` → thinking channel (llama.cpp/vLLM) | stable |
| Agent Chat (skills + MCP tools) over the network via OpenAI function calling | experimental flag |

## Get the APK

GitHub Actions builds the app — no local build needed. The repo's **Releases** page has a
rolling `latest-debug` release with the APK, replaced on every successful
`bootstrap-fork-branch` run:
`openedge-gallery-latest-arm64-v8a-debug.apk` (any 64-bit ARM phone, i.e. all devices
from roughly 2019 onward). The app is arm64-v8a only, matching upstream: its native
libraries ship 64-bit ARM only and Google's official releases are per-SoC arm64 builds.
The APK also appears under each run's **Artifacts**. Running `build-release-apks` with a
version input additionally creates a tagged GitHub Release. APKs are debug-signed; the
sideload install warning Android shows is expected for self-built apps.

## Build locally

Optional — same as upstream (Android Studio, JDK 21): open `Android/src`, let Gradle
sync, run the `app` configuration. Requires no extra SDK keys (Firebase/google-services
is `apply false` upstream). Local builds are not ABI-split; CI builds are.

## Architecture (kept deliberately fork-friendly)

Every change is either a **new file** or a **few clearly-marked lines** in an upstream file, so
future upstream commits merge with minimal conflicts:

**New (all in `app/src/main/java/com/google/ai/edge/gallery/remote/`):**
- `RemoteServerSettings.kt` — profile/state DTOs (multi-server-ready), URL normalization, config keys
- `RemoteServerModule.kt` — Hilt wiring for the settings DataStore
- `RemoteServerRepository.kt` — persistence, health probing, `GET /v1/models` discovery
- `OpenAiCompatModelHelper.kt` — the runtime: SSE streaming, client-side history, tool-call loop,
  token accounting; implements the same `LlmModelHelper` interface as the on-device runtimes
- `RemoteToolBridge.kt` — converts LiteRT-LM `ToolProvider`s to OpenAI `tools` JSON and executes
  tool calls (uses the SDK's own OpenAI-shaped descriptors via reflection)
- `RemoteModelFactory.kt` — builds one `Model` entry per detected server model
- `RemoteBenchmarkRunner.kt` — one streaming turn measured like the native benchmark
- `RemoteServerSettingsViewModel.kt`, `RemoteServerSettingsDialog.kt` — settings UI

**Modified (small additive edits, all tagged `OpenEdge Gallery fork`):**
- `data/ModelEnums.kt` — `RuntimeType.REMOTE_OPENAI` entry
- `data/BackendSpec.kt` + `data/Model.kt` — `isRemoteOpenAi`, benchmark support
- `runtime/ModelHelperExt.kt` — runtime routing (one branch)
- `ui/modelmanager/ModelManagerViewModel.kt` — inject remote entries (mirrors imported models)
- `ui/common/ModelPageAppBar.kt` — settings dialog + health dot for remote models
- `ui/benchmark/BenchmarkViewModel.kt` — network benchmark branch
- `AndroidManifest.xml` — launcher name, cleartext config for LAN HTTP

## Pulling upstream updates

Automatic: run the `sync-upstream` workflow (Actions tab → sync-upstream → Run workflow;
also runs weekly). A clean merge is pushed to `byok-remote-models` automatically; on
conflict the workflow aborts and lists the conflicted files in its summary, pushing
nothing.

Manual equivalent:

```bash
git remote add upstream https://github.com/google-ai-edge/gallery.git
git fetch upstream
git checkout byok-remote-models
git merge upstream/main
# resolve conflicts only in the 8 tagged files above; new files never conflict
```

## Security notes

- `network_security_config.xml` permits cleartext HTTP so LAN IPs work. That is required for
  `http://192.168.x.x` endpoints (Android blocks cleartext by default and the config format
  cannot whitelist arbitrary LAN IPs). Use HTTPS/Tailscale endpoints when exposing anything
  beyond your home network.
- API keys are stored in the app's private storage; requests are sent only to the base URL you
  configure.

## License

Apache 2.0, same as upstream. Upstream project: https://github.com/google-ai-edge/gallery

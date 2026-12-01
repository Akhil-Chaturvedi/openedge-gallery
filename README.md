# OpenEdge Gallery

A fork of [google-ai-edge/gallery](https://github.com/google-ai-edge/gallery) that adds
**remote models**: chat, Prompt Lab, benchmarking and (experimentally) agent tools can run
against any OpenAI-compatible server — llama.cpp `llama-server`, LM Studio, Ollama, vLLM,
or hosted providers like OpenRouter — by entering a base URL and API key. Models hosted on
a PC on the same network and models behind a hosted API both work; the app deliberately
calls both "Remote models" without distinguishing them.

Upstream functionality is unchanged: on-device LiteRT-LM models (.litertlm downloads,
AI Chat, Ask Image, AI Video, benchmarks) work exactly as in the upstream app.

- Setup and daily use: see [BYOK.md](BYOK.md)
- Upstream project: https://github.com/google-ai-edge/gallery (Apache 2.0; all upstream
  copyright headers intact, applicationId unchanged)

## What changed vs upstream

The entire fork is +2,700 / -5 lines over 20 files. All logic lives in a new
`remote/` package; upstream files are touched only with small additive edits, each
tagged `OpenEdge Gallery fork` in a comment. The only deleted upstream lines are the app
label (renamed Edge Gallery → OpenEdge Gallery) and two logic lines refactored to add a
remote-model branch. Git history is upstream's full history plus this fork's commits on
top of upstream commit `e4624eb`, so `git merge upstream/main` works normally.

| Change | Where |
| --- | --- |
| `RuntimeType.REMOTE_OPENAI` with all download flags off | `data/ModelEnums.kt`, `data/BackendSpec.kt`, `data/Model.kt` |
| Runtime routing (one branch) | `runtime/ModelHelperExt.kt` |
| OpenAI-compatible SSE streaming client, client-side history, tool-call loop | `remote/OpenAiCompatModelHelper.kt` (new) |
| Server profile persistence, health probing, `GET /v1/models` discovery | `remote/RemoteServerRepository.kt` (new) |
| OpenAI `tools` JSON bridge over LiteRT-LM `ToolProvider` descriptors | `remote/RemoteToolBridge.kt` (new) |
| One model entry per detected server model, injected into existing lists | `remote/RemoteModelFactory.kt` (new), `ui/modelmanager/ModelManagerViewModel.kt` |
| Network benchmark (TTFT, decode tok/s, prefill tok/s) | `remote/RemoteBenchmarkRunner.kt` (new), `ui/benchmark/BenchmarkViewModel.kt` |
| Settings dialog + reachability dot | `remote/RemoteServerSettingsDialog.kt`, `RemoteServerSettingsViewModel.kt` (new), `ui/common/ModelPageAppBar.kt` |
| Launcher name, cleartext HTTP for LAN endpoints | `AndroidManifest.xml`, `network_security_config.xml` |

## Feature status

| Feature | Status |
| --- | --- |
| Chat + Prompt Lab against any OpenAI-compatible endpoint | stable |
| `/v1/models` auto-detection + per-model entries with in-app switching | stable |
| Streaming with stop button, image attachments (vision servers) | stable |
| Reachability health dot + auto re-probe (15 s) | stable |
| Benchmark: TTFT, decode tok/s, prefill tok/s over N network runs | stable |
| `reasoning_content` → thinking channel (llama.cpp/vLLM) | stable |
| Agent Chat (skills + MCP tools) over the network via OpenAI function calling | experimental flag |

"Stable" means it compiles, the code paths are complete, and the build was verified
end-to-end; it does not mean it was tested against every server implementation.
Tested against: llama.cpp `llama-server`. Agent tools additionally require the server to
support OpenAI tool calling (llama.cpp needs `--jinja`).

## Known limitations

- APKs from this repo are **debug-signed**. Android will show an install warning on
  sideload; that is expected for self-built apps. No release keystore is used.
- **64-bit ARM phones only.** The app's native libraries (LiteRT-LM, ML Kit tasks) ship
  64-bit ARM only, and Google's official Gallery releases are per-SoC arm64 builds —
  there is no x86_64 or armeabi-v7a variant anywhere upstream. An APK built for other
  ABIs would be rejected at install time (`INSTALL_FAILED_NO_MATCHING_ABIS`), and
  32-bit address space additionally cannot memory-map large LLM weight files.
- LAN endpoints require cleartext HTTP, which is permitted in
  `network_security_config.xml` (Android blocks cleartext by default and that config
  format cannot whitelist arbitrary LAN IPs). Do not expose the server beyond your
  network, or use HTTPS/Tailscale endpoints.
- API keys are stored in app-private storage and sent only to the configured base URL.
- Agent tools are behind an experimental flag; the tool-call loop is client-side and
  less battle-tested than the chat path.
- The benchmark numbers for remote models are wall-clock network measurements (TTFT,
  tok/s from SSE timings), not the on-device kernel benchmark; they measure the network
  path as well as the model.

## Getting an APK

No local build is needed. GitHub Actions builds the app on GitHub's machines.

- **Releases page**: a rolling `latest-debug` release holds the APK and is replaced on
  every successful `bootstrap-fork-branch` run:
  - `openedge-gallery-latest-arm64-v8a-debug.apk` — for any 64-bit ARM phone (all
    devices from roughly 2019 onward)

The app is built for **arm64-v8a only**, matching upstream: its native libraries
(LiteRT-LM, ML Kit tasks) ship 64-bit ARM only, and Google's official releases are
per-SoC arm64 builds with no x86_64 or armeabi-v7a variants. See "Known limitations".
- **Actions artifacts**: after any `build-debug-apks` run, the same two APKs are under
  **Artifacts**.

Versioned releases: Actions tab → `build-release-apks` → **Run workflow** with a version
input (e.g. `v1.0.24-fork.1`). It builds both APKs, creates the tag, and attaches them to
a GitHub Release.

## Building locally (optional)

Same as upstream: open `Android/src` in Android Studio (JDK 21), run the `app`
configuration. No extra credentials are needed (google-services is `apply false`
upstream). Local builds are not ABI-split; CI builds are.

## Pulling upstream updates

Two ways:

- **Automatic**: run the `sync-upstream` workflow (Actions tab → sync-upstream →
  Run workflow). It merges `upstream/main` into `byok-remote-models` and pushes if the
  merge is clean. If there are conflicts, the workflow aborts and lists the conflicted
  files in its summary; nothing is pushed. It also runs weekly on a schedule.
- **Manual**:
  ```bash
  git remote add upstream https://github.com/google-ai-edge/gallery.git
  git fetch upstream
  git checkout byok-remote-models
  git merge upstream/main
  ```

Conflicts, when they occur, are confined to the files listed in the table above — the
`remote/` package and workflows are fork-only files and never conflict.

## Repo layout (this branch)

The default branch of this repo is intentionally small: it contains only `patches/`
(the fork as a `git am`-able patch series), `.github/workflows/`, and the docs. The full
source lives on the `byok-remote-models` branch, reconstructed by the
`bootstrap-fork-branch` workflow from upstream `e4624eb` + `patches/*.patch`; that
workflow also builds both ABI APKs. To rebuild the branch, re-run the workflow — it is
safe to re-run (it force-pushes a fresh reconstruction).

The fork branch carries **no** `.github/workflows` files by design: GitHub's default
`GITHUB_TOKEN` is not permitted to create or update workflow files, so a push containing
them would be rejected. All CI therefore lives on this default branch and runs on
dispatch (`build-debug-apks`, `build-release-apks`, `sync-upstream`) or pull request
(`build-debug-apks`). If a `sync-upstream` merge brings upstream workflow files back,
the workflow removes them before pushing.

## License

Apache 2.0, same as upstream. See `LICENSE` on the `byok-remote-models` branch.

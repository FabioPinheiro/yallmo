# Code tools and WASM Apps

## BloodCode (`bloodcode`)

The agent supplies Blood source. The operator sets `bloodcodeExecution` per agent: `native` runs a Linux program; `wasm` builds an interactive Blood UI **without running it**. Omit the setting to disable the tool. There is no target fallback.

```text
ToolCall(code) → BloodCodeTool → isolated compiler
                                  ├─ failure → diagnostics
                                  ├─ native  → separate sandbox → program output
                                  └─ wasm    → store blob → publish build reference
```

`BloodCodeOutput` is a tool result, not a user attachment. The model receives the result text, not the manifest or bytes. `artifact = None` can mean a successful native run or a failure.

```text
ToolOutput → BloodCodeOutput
              ├─ callId ─────────────→ original ToolCall (source)
              ├─ workspace, output
              └─ artifact (optional) → WasmArtifact → WasmFile.blobId → stored bytes
```

[Server setup](../../../server/README-SERVER.md#bloodcode) · [Switches example](../../../docker/yallmo-sandbox/kit-blood/examples/preview/switches.blood)

## Scala code (Scalamode, `scalamode`)

`scalamodeExecution` selects checked JVM (`jvm`, default), checked Scala.js on Node (`js-node`), or `jvm-unrestricted`. The last runs with the server OS user's authority. **Node execution does not produce a browser app.**

```text
ToolCall(code) → compile and run on backend → ScalaModeOutput
                                              ├─ result: Executed | CompilationError | TimedOut
                                              └─ logs, exit code, timings, environment
```

| Feature | BloodCode | Scalamode |
|---|---|---|
| Backend execution | Native Linux | JVM or Node |
| Diagnostics | Result text | Typed result and logs |
| Exit code and timings | No dedicated fields | Structured fields |
| Browser application | `wasm` target | Not implemented |

[Scalamode execution environments](../../../scalamode/README.md) · [Output types](../../../model/shared/src/main/scala/fmgp/yallmo/tool/FunctionCall.scala)

## WebAssembly (WASM Apps)

A `WasmArtifact` describes **one immutable build**. `producer` identifies what built it; `runtime` tells the browser how to run it. Today `blood-ui-v1` requires one `surface.wasm` file (≤ 8 MiB). `entryPoint` names the **file**, not an exported function.

```text
Switches (producer: blood, runtime: blood-ui-v1)
└─ surface.wasm
   ├─ open_surface()  → create the UI
   ├─ step_surface()  → process a frame
   └─ close_surface() → release the UI
```

One module can export many functions. Multiple files or independently launchable apps per artifact are not supported.

```text
ToolCall #100 (source v1) → ToolOutput #101 → Blob A → #/wasm/101
ToolCall #104 (source v2) → ToolOutput #105 → Blob B → #/wasm/105
```

IDs above are illustrative. The result `MessageId` selects the exact build, even across branches. Opening it does not run it. Anyone who can view the build, including a Viewer, can choose **Run**. Interaction, state and logs stay in the browser; **Restart** and **Stop** create no chat messages.

[Artifact model](../../../model/shared/src/main/scala/fmgp/yallmo/tool/WasmArtifact.scala) · [WASM Apps](../../../web-harness/README-WEB-HARNESS.md#wasm-apps)

# Goal: choose the best local ASR engine for Yallmo dictation

**Status: draft proposal — awaiting Fábio's review. No implementation or model switch is approved by this document.**

## User intention

Compare Yallmo's current Nemotron 3.5 ASR engine with NVIDIA Parakeet TDT 0.6B v3, using actual dictation needs rather than assuming published benchmark results predict local quality.

Working assumption to confirm: the primary experience is Yallmo Buddy's **press, speak, release, automatically insert completed text** workflow. Live partial text remains useful, but final accuracy and release-to-insertion delay are the main decision criteria. Any wider Yallmo streaming-client requirements must be assessed separately before changing the shared default.

## Measurable outcome

Produce a reproducible comparison on Fábio's target Mac, with a recommendation to:

- retain Nemotron;
- offer Parakeet as an opt-in alternative; or
- propose changing the default, subject to explicit approval.

Success means a justified decision, not necessarily a migration. A candidate that cannot meet local resource, correctness or latency requirements is a valid negative result.

## Historical baseline (before Unified)

The observations below describe the original streaming deployment. [Nemotron Unified offline](../../docker/sherpa-onnx/README-SHERPA-ONNX-DOCKER.md) now defaults to `6006`; Nemotron 3.5 streaming is deprecated and opt-in on `6007`. Revisit the comparison before implementing this draft.

- `docker/sherpa-onnx/compose.yaml` defaults to `nemotron-multilingual`, with 2 CPUs and a 2 GiB container limit. This is a provisional deployment budget, not measured headroom.
- The pinned model is `sherpa-onnx-nemotron-3.5-asr-streaming-0.6b-560ms-int8-2026-06-11`.
- `docker/sherpa-onnx/server.py` uses a CPU `OnlineRecognizer`; allowed multilingual request languages are `en`, `pt-PT` and `auto`.
- Model selection currently supports Nemotron and English Zipformer, not Parakeet.
- Version-1 clients send 16 kHz mono PCM16, wait for Ready, send Finish, then wait for explicit Completed. Disconnect means cancellation, not successful completion.
- The server currently caps audio at 960,000 bytes: 30 seconds at the required PCM format.
- Buddy inserts completed text once; incomplete, cancelled and failed recordings must not trigger automatic insertion or clipboard copying.
- Runtime identity and actual resource use must be verified during evaluation. Repository defaults alone do not prove which model is deployed.

## Proposed evaluation scope

### Local quality evidence

Use a small, consented corpus of Fábio's own speech: proposed starting size **30 clips**, divided equally between English, European Portuguese and mixed Portuguese/English technical dictation. Include short commands and longer sentences within the current recording limit, names, engineering terminology, natural pauses and representative background noise.

Both engines receive the exact same original audio and capture conversion. References are corrected by a human and fixed before inspecting candidate results. Do not select only examples where a candidate wins.

Report results separately by language group and duration, as well as overall. Include:

| Measure | Purpose |
| --- | --- |
| Normalized word error rate (WER) | Compare lexical transcription errors with documented, identical normalization. |
| Punctuation, capitalization and number formatting | Capture visible quality that normalized WER can hide. |
| Human edits / usability judgement | Show whether the result can actually be inserted without correction. |
| Names and technical-term errors | Expose failures important to daily engineering dictation. |
| Mixed-language errors | Test code-switching directly; automatic language detection is not a guarantee of it. |
| Empty/silent input behaviour | Identify spurious output and unsafe completion behaviour. |

Use automatic language detection for an equivalent common-mode comparison. Evaluate Nemotron's explicit English/Portuguese selection separately. Parakeet's automatic language detection must not be presented as equivalent to a forced `pt-PT` control unless the selected runtime actually supports it.

### Responsiveness and resource evidence

Use the actual Mac and native architecture; record Mac/CPU/RAM, macOS, Docker allocation, container limits, engine/runtime versions, model artifact checksums and quantization. Compare within the same resource budget first; explicitly label any larger-budget or native-accelerated experiment as a separate deployment configuration.

Distinguish these measurements:

- **Finish-to-Completed:** finalization time after the client sends Finish.
- **Release-to-insertion:** the user-visible delay, including capture shutdown, engine finalization and native output.
- **Time to first useful partial:** measure only where the candidate genuinely produces partials; unavailable is a result, not a reason to fabricate them.
- **End-to-end correctness:** inserted content matches the completed transcript, exactly once.
- **Resource cost:** peak container memory, CPU demand, initialization time, model/image size and OOM/timeouts.

Record cold start separately from warmed recognition. Use repeated, sequential runs in a varied engine order to reduce thermal/order bias. Report median, p95 and worst observed finalization delay, with sample counts; this small experiment does not establish production tail-latency guarantees. Replay audio at recording pace for streaming measurements rather than uploading it instantaneously. Confirm release-to-insertion with Buddy itself, not just the replay harness.

### RAM budget and acceptance evidence

Treat RAM as a decision gate, not merely an informational metric. Neither engine's actual peak usage on Fábio's Mac has been established by this plan.

Both models have approximately 600 million parameters. The following are rough **weight-only estimates**, in decimal GB, assuming uniform precision; they are not total runtime requirements:

| Weight precision | Approximate weight memory |
| --- | --- |
| INT8 | 0.6 GB |
| FP16 | 1.2 GB |
| FP32 | 2.4 GB |

Runtime RAM also includes intermediate tensors, streaming caches, decoder state, runtime libraries, allocator overhead and any temporary or unpacked weight copies. Artifact/download size does not establish resident memory. NVIDIA's Parakeet card mentions at least 2 GB to load the model, but that is not proof that the selected runtime can complete inference within a 2 GiB container limit. A full, resident FP32 copy of the weights alone exceeds that limit.

Prefer a verified INT8 Parakeet artifact/runtime for the initial comparison with the existing INT8 Nemotron deployment. This preference is conditional on availability and correctness, not a claim that INT8 Parakeet fits within 2 GiB. If another precision is tested, record it explicitly and do not attribute all quality or resource differences to model architecture alone.

Proposed resource policy:

- Run one model at a time under the existing **2 CPU / 2 GiB** container budget first. Keep the Nemotron image/configuration available for rollback without keeping its model loaded alongside Parakeet.
- Measure startup/loading peak, loaded-idle memory, peak memory during the maximum supported **30-second recording**, finalization, and repeated sessions. Check for retained growth, OOM events and restarts; include silent input and cancellation cases.
- Record container-level peak usage and process RSS with their measurement definitions; a single `docker stats --no-stream` snapshot can miss a transient peak. Report CPU and latency alongside memory so a memory-saving configuration does not conceal an unacceptable speed regression.
- Target **at least 25% container-memory headroom**: measured peak at or below **1.5 GiB** under a 2 GiB limit in the acceptance workload. This is a proposed threshold, not a guarantee against all future OOM conditions. Merely staying below the hard limit does not pass this headroom gate.
- Record Docker VM allocation and host memory pressure/swap separately. A 2 GiB container budget is not the engine's total Mac memory cost; Docker's VM and other processes consume additional memory. Label any native-runtime memory results separately rather than comparing process RSS directly with Docker's whole-host footprint.
- If a candidate cannot fit with adequate headroom, report that result. A **4 GiB** experiment is a separately approved budget increase, not an automatic fallback or permission to change deployment limits. Apply the same 25% headroom target to an approved larger budget.
- Do not keep both models loaded in normal use or introduce a dual-model pipeline as part of this evaluation.

## Candidate integration boundary — subject to review

Prefer a bounded, opt-in experimental backend behind the existing engine WebSocket contract, leaving the working Nemotron deployment and default endpoint untouched. An isolated endpoint/image is acceptable for evaluation. This is not a commitment to a generic multi-engine framework.

Before choosing implementation details, verify an available Parakeet v3 artifact/runtime: exact version and checksum, native ARM64 CPU support, quantization, memory needs, license/attribution requirements and cancellation behaviour. Do not assume compatibility with Nemotron's online recognizer or its encoder/decoder/joiner files.

A finish-only candidate may buffer bounded audio and emit final text followed by Completed. Confirm compatibility with current clients and timeouts before relying on that behaviour. Preserve authentication, bounded admission/recording sizes, sequence ordering and failure semantics. A timed-out or cancelled native decode must not release shared model ownership while inference is still running, or deliver a late result for insertion.

Keep the Buddy client unchanged if its existing contract is sufficient. No automatic fallback, dual-engine final-pass pipeline, LLM rewriting, vocabulary-hint feature or new model-selection UI in this evaluation.

## Safety and evidence requirements

- Keep recordings, references and transcripts local and private by default. Audio collection is explicitly opt-in; choose retention/deletion policy before recording. Do not commit personal speech or raw transcripts.
- Ordinary engine diagnostics must not log audio, transcript content or credentials. Evaluation artifacts containing content need a separate explicit local destination and consent.
- Keep Nemotron available for immediate rollback. Evaluation must not silently replace the running image/container or change the default.
- Preserve no-auto-submit behaviour: never synthesize Enter/Send.
- Cover cancel, disconnect, silence, invalid configuration, Busy, timeout, recording limit and repeated recordings; no incomplete/failed result may be inserted.
- Existing mock protocol tests are useful regression checks, not evidence of model accuracy, Mac performance or native insertion acceptance. Both real model inference and real Buddy use are required.

## Proposed decision gates

These are **suggested acceptance thresholds for review**, not previously agreed requirements:

| Gate | Proposed requirement |
| --- | --- |
| Safety/correctness | No duplicate, cancelled or failed-result insertion in the acceptance cases; existing protocol/client regression checks pass. |
| Accuracy benefit | At least 15% relative reduction in aggregate normalized WER, without more than 1 percentage point absolute regression in either English or Portuguese. Report mixed-language and formatting results separately; aggregate WER must not conceal unusable output. |
| Responsiveness | Warm p95 release-to-insertion at most 1.5 seconds and no more than 250 ms slower than Nemotron on the same corpus/hardware. |
| Local practicality | No OOM, unexpected restart or unhandled inference failure at the current 2 CPU / 2 GiB budget; measured peak container memory at or below 1.5 GiB (25% headroom) across loading, maximum-length recordings, finalization and repeated sessions. Record host memory pressure/swap separately. Any required budget increase is a separate user decision. |
| Daily usability | Fábio confirms a real Buddy trial needs fewer corrections and has acceptable delay; loss of live partials, if any, is explicitly accepted. |

Do not change the default based on a tiny numerical win or an aggregate score alone. An accuracy gain with unacceptable delay or resource cost supports an opt-in mode or retaining Nemotron, not an automatic migration. If the corpus is too small to resolve the decision, document uncertainty and expand it before concluding.

## Expected deliverables after approval

- A reproducible local evaluation method and manifest of exact tested artifacts/configurations.
- A private, human-verified corpus with an agreed retention policy.
- A side-by-side results report with errors, timing distributions, startup/idle/peak RAM, repeated-session memory behaviour, container headroom, host memory pressure/swap, CPU measurements and limitations.
- A bounded Parakeet integration only if feasibility warrants it, with regression coverage and an unchanged Nemotron default.
- A recommendation and an explicit approval checkpoint before any default/deployment change. Update current-behaviour documentation only when behaviour actually changes.

This draft deliberately records intent, constraints and acceptance evidence rather than an unreviewed step-by-step implementation schedule. Implementation planning follows review of the scope and decision gates.

## Decisions requested from Fábio

- Is completed dictation accuracy the priority, or is live partial transcription equally important?
- Is Docker/CPU within the existing 2 CPU / 2 GiB budget a hard requirement? Is the proposed 25% memory headroom acceptable, and may a separate 4 GiB or native Apple Silicon experiment be considered if that budget cannot be met?
- Are the proposed 1.5-second p95 delay and accuracy thresholds appropriate?
- May we collect and retain the proposed private speech corpus, and for how long?

## References

- [Nemotron 3.5 ASR model card](https://huggingface.co/nvidia/nemotron-3.5-asr-streaming-0.6b)
- [Parakeet TDT 0.6B v3 model card](https://huggingface.co/nvidia/parakeet-tdt-0.6b-v3)
- [Engine build, limits and protocol](../../docker/sherpa-onnx/README-SHERPA-ONNX-DOCKER.md)
- [Buddy experience and acceptance](../../yallmo-buddy/README-yallmo-buddy.md)

Published benchmarks are motivation for this evaluation, not acceptance results for Yallmo's INT8 ONNX deployment.

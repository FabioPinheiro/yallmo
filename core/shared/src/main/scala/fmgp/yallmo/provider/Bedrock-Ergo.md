# Amazon Bedrock integration: OpenTofu, EU-only inference, and spending controls

## Status and intent

Implementation plan only. No AWS resources, credentials, or provider implementation are created by this document.

The operator wants an Amazon model through Bedrock, initially used by Yallmo running in a Docker sandbox on a laptop. Infrastructure will be managed with **OpenTofu**, using the AWS provider and HCL. Terraform was considered; OpenTofu was preferred because it is open source and offers a similar workflow.

**Naming remains unresolved:** “Amazon Ergo” is the requested name and is retained in this filename. Its exact Bedrock model ID has not been confirmed. Do not silently substitute Amazon Nova or invent an Ergo model ID. Confirm the model, its capabilities, EU availability, and pricing before implementation proceeds to live inference.

The operator originally requested an absolute monetary spending cap. After discussing Bedrock's limitations, they accepted planning around practical spending controls. This does **not** make a guaranteed AWS invoice cap an achievable acceptance criterion.

## 1. Decisions and constraints

| Area | Direction |
| --- | --- |
| Infrastructure as code | OpenTofu with a pinned AWS provider and committed dependency lock file |
| Initial runtime | Laptop/host plus Yallmo in a Docker sandbox; no AWS application hosting required |
| Model | Amazon model only; exact “Ergo” identity must be confirmed |
| Residency | Inference restricted to explicitly approved EU member-state regions |
| Inference interface | `Converse` first; `ConverseStream` after complete-turn integration works |
| Authentication | Temporary AWS credentials, preferably host-side SSO and a restricted assumed role |
| Cost enforcement | Trusted, persistent admission control before AWS requests; AWS billing alerts as a backstop |
| Secrets | No AWS credentials in the sandbox, source control, images, Yallmo configuration, or IaC outputs |
| Fallback | No automatic fallback to another model, region, global profile, or direct AWS access |

Not yet agreed: monthly/daily allowances, billing currency, output-token limits, region, model ID, and permitted inference-profile destinations. The previously discussed EUR 20/month was an example, not an approved budget.

### Non-goals for the first release

- Provisioned Throughput, custom model training, batch jobs, embeddings, image/video generation, or audio.
- `InvokeModel` and `InvokeModelWithResponseStream` unless the confirmed model requires them; that would trigger a plan revision.
- AWS-managed Agents, Knowledge Bases, or a replacement for Yallmo's agent runner.
- AWS hosting, a VPC, PrivateLink, or a general-purpose public inference gateway.
- A broad rewrite of every existing provider or agent.

## 2. Spending guarantees: define them honestly

Bedrock on-demand does not offer a native, guaranteed monetary stop-at-zero cap. AWS Budgets notifications and automated actions can lag. Service quotas constrain throughput, not total expenditure. Advance Pay, where available, and promotional credits must not be treated as balances that necessarily stop inference when exhausted.

The target is therefore a **fail-closed application allowance for requests admitted through the trusted Bedrock module**, not an exact ceiling on the AWS bill.

Residual risks include pricing/accounting errors, other AWS principals, taxes, currency conversion, other AWS services, and requests whose final usage is unknown after interruption. Document these in setup and operational instructions. If an absolute invoice cap becomes mandatory again, stop and reassess the service choice rather than weakening the wording.

### Authoritative admission and accounting

1. Validate the approved model, region/profile, complete request size, output ceiling, and current price schedule.
2. Compute a conservative upper-bound reservation in integer minor units or fixed-precision decimal arithmetic; never use floating-point currency arithmetic.
3. Atomically check and reserve against both daily and monthly allowances before dispatch. Include outstanding reservations, not just settled usage.
4. Persist the reservation before sending the request. Reject if the ledger is unavailable, corrupt, locked beyond its deadline, or the price schedule is missing/unapproved.
5. Set the actual AWS output-token limit to the value used for the reservation. Account for all enabled chargeable token categories; initially disable optional features that the estimator does not understand.
6. Reconcile against returned usage when it is reliable. Retain the conservative reservation for ambiguous outcomes, interrupted streams, or crashes until an explicit, audited reconciliation resolves them.
7. Reject further work when the remaining allowance cannot fund a reservation. No automatic top-up, allowance increase, or reset on process restart.

A character count is not a generally safe token-cost bound. Validate model-specific token counting or an intentionally conservative bound before enabling paid traffic. If `CountTokens` is used, verify model support, permissions, and current billing behavior. Fail closed if a defensible estimate is unavailable.

Retries are physical requests, not free logical retries. Disable hidden inference retries initially; explicitly classify retries and reserve for every potentially billable attempt. Handle uncertain delivery conservatively. Avoid layered SDK/provider/runner retry multiplication.

Start with one in-flight request, a bounded queue, strict input/output limits, and existing run/action limits. Define calendar periods and timezone explicitly, preferably UTC. Keep unresolved reservations across period rollover so in-flight work cannot escape accounting.

### Ledger protection

Use a durable, transactional local ledger, with atomic admission across all processes sharing the allowance. Choose the simplest existing storage mechanism that meets this requirement; a host-private SQLite database is a candidate, not an assumed existing dependency.

The ledger, prices, and allowance settings must not be writable from the sandbox. An operator-controlled audited command can change limits or reconcile uncertain requests. Never automatically release uncertain reservations just because a process restarted or a timeout elapsed.

## 3. Trust and deployment architecture

```text
Laptop / trusted host
  OpenTofu + operator AWS authentication (provisioning only)
  Bedrock gateway / trusted provider module
    temporary, restricted AWS credentials
    approved model/region + price schedule
    authoritative allowance ledger
    AWS SDK for Java v2
            ^                         |
            | narrow authenticated    | signed Converse requests
            | host-service transport  v
  Docker sandbox                  Amazon Bedrock, approved EU destination(s)
    Yallmo provider adapter
    existing agent runner and function execution
    no AWS credentials or ledger write access
```

The gateway is a small trusted part of Yallmo's provider subsystem, not an AWS-managed Agent and not an independent agent program. Its purpose is to keep both credentials and spending enforcement outside code that can run in the sandbox.

A limiter running beside arbitrary sandbox code with accessible AWS credentials is bypassable. Therefore the release path must not quietly fall back to direct SDK access from the sandbox. Any developer-only direct-access diagnostic must be explicit, separately authorized, and documented as bypassing these controls.

### Sandbox transport spike

Inspect `docker/README-DOCKER.md`, the sandbox environment configuration, and `core/jvm/src/main/scala/fmgp/yallmo/provider/SandboxProviderHttpClient.scala` before choosing the host transport.

The repository already has host credential injection/proxy behavior for other providers. **Do not assume it supports AWS Signature Version 4.** Changing a signed request's body, host, or covered headers can invalidate its signature. Prefer constructing and signing AWS requests in the trusted host module after receiving the restricted Yallmo request.

Prove host-service reachability from the actual Docker Sandbox environment. A host loopback listener is not automatically reachable from the sandbox. Restrict access to the intended sandbox, authenticate callers, cap request bodies, validate origins/destinations, and expose no generic URL forwarding or arbitrary AWS operation execution.

Keep TLS verification enabled. Configure SDK trust/proxy behavior explicitly if necessary; the existing ZIO HTTP helper does not automatically configure the AWS SDK's HTTP transport. Prefer AWS TLS originating on the host without an unnecessary intercepting proxy.

## 4. AWS infrastructure through OpenTofu

Bedrock is already managed by AWS; ordinary on-demand use does not require provisioning a model server or GPU endpoint.

Proposed directory: `infra/bedrock/`.

| File | Purpose |
| --- | --- |
| `versions.tf`, `.terraform.lock.hcl` | OpenTofu/AWS provider compatibility and reproducibility |
| `providers.tf`, `variables.tf` | Explicit AWS account, region, model/profile, trusted principal, and alert settings |
| `iam.tf` | Dedicated invocation role/policy with narrowly scoped trust and resources |
| `budgets.tf` | Budget thresholds and notification configuration, explicitly not a hard cap |
| `outputs.tf` | Non-secret role ARN, region, and approved model/profile identifiers |
| `terraform.tfvars.example` | Placeholder values only; no real credentials or private account data |
| `README.md` | Bootstrap, review/apply, onboarding, verification, rollback, and teardown |

### Access policy

- Separate the operator's provisioning permissions from runtime invocation permissions.
- Scope `bedrock:InvokeModel` for `Converse`; add `bedrock:InvokeModelWithResponseStream` when enabling `ConverseStream`.
- Scope resources to the confirmed model/profile and, where required, its underlying models. Validate authorization against the actual regional/profile ARN forms.
- Add token-counting permissions only if the selected workflow needs them and after verifying the current authorization requirements.
- Restrict requested regions, while recognizing that a source-region condition alone does not establish cross-region inference residency.
- Give the runtime no policy-management, infrastructure-provisioning, training, or reserved-capacity purchase permissions.
- Use SSO/temporary role sessions; do not create long-lived IAM access keys for the application.
- Verify the principal has no broader inherited path around the intended policy. A restrictive added allow policy does not cancel other grants.

### EU-only verification

Prefer one EU member-state region with in-region inference for the selected model. Region selection is blocked until model availability is confirmed. Do not treat London or Zurich as EU member-state regions.

If the model requires an inference profile, enumerate and verify every possible destination before allowing it. Reject global profiles. A profile's marketing/geographic label is not sufficient evidence for the required residency policy. Where possible, enforce the destination restrictions in IAM/organization policy as well as application configuration; fail closed if that makes inference unavailable.

Distinguish model-inference residency from broader AWS account, billing, support, and control-plane processing. Confirm the relevant AWS terms before claiming comprehensive EU-only data processing. Keep prompt/response content out of infrastructure state and logs.

### Budgets and state

- Configure actual-spend thresholds, such as 50%, 80%, and 100%, plus forecast alerts where supported.
- Require real alert recipients and verify notification delivery/subscription confirmation.
- Optionally add account-level anomaly detection and broader billing alerts after checking availability and costs.
- Explain attribution limits: shared foundation-model usage may not be distinguishable by application tag. A dedicated account improves isolation but does not create a hard cap.
- Use host-private, ignored local state for a single-operator prototype, or an explicitly configured protected remote backend. Keep state, plans, credentials, and real variable files out of source control; retain recovery backups outside the sandbox.
- Account for optional monitoring/backend costs. Do not enable prompt-bearing invocation logging by default.

Account/model onboarding may require terms acceptance or other manual steps. Verify what OpenTofu's AWS provider can automate and document the rest; do not promise unattended model access.

## 5. Yallmo integration

### Existing code to extend

| Path | Planned responsibility |
| --- | --- |
| `core/shared/src/main/scala/fmgp/yallmo/orchestration/config/ProviderConfig.scala` | Add a typed Bedrock connection configuration with a safe display representation |
| `core/jvm/src/main/scala/fmgp/yallmo/orchestration/AgentCatalog.scala` | Initialize the connection, wire compatible agent execution, and own lifecycle appropriately |
| `model/shared/src/main/scala/fmgp/yallmo/model/llm/Turn.scala` | Reuse `AgentTurnRequest` / `AgentTurnResponse`; extend only where demonstrated necessary |
| `core/shared/src/main/scala/fmgp/yallmo/orchestration/config/AgentBudgetConfig.scala` | Reuse run/turn/action guardrails; do not confuse these with monetary allowances |
| `core/jvm/src/main/scala/fmgp/yallmo/provider/bedrock/` | Proposed provider mapping, transport, SDK integration, and related internal modules |
| `server/src/main/scala/fmgp/yallmo/server/application/ProviderCatalog.scala` | Safe provider discovery/configuration projection |
| `server/src/main/scala/fmgp/yallmo/server/application/ProviderAdministration.scala` | Bedrock display and credential-status handling; do not reuse ChatGPT OAuth login |
| `build.sbt` | JVM-only AWS SDK dependencies and, if required, a minimal trusted gateway entry point |

Follow provider-kind changes through the shared protocol, REPL, and web provider model where required. Keep this work limited to configuration/status support rather than introducing a new AWS credential-entry UI.

### Provider interface and agent program

`LlmProvider` currently exposes prompt-oriented legacy methods, while the active native agent path uses structured turns and concrete adapters such as `OAIAgent`. Do not implement only prompt inference and claim the integration is complete.

Use the existing provider-neutral turn contract as the starting seam. Introduce the smallest shared structured-turn provider interface needed to let the same agent program call OAI and Bedrock, migrating only the relevant existing adapter. Provider selection alone should not define a new agent program. If configuration compatibility requires an interim adapter name, document that as wiring, not a new domain concept.

Keep AWS types and dependencies in JVM implementation code. Shared configuration and gateway wire contracts must remain Scala.js-compatible. Do not serialize `AgentTurnRequest` wholesale: it contains host-only/read-only dependencies and catalogs. Define a narrow validated wire representation of the projected conversation, allowed function definitions, model, and supported generation settings.

The logical provider owns formatting, credentials, communication failures, retry policy, and safe communication diagnostics across its sandbox and trusted-host modules. Yallmo retains conversation storage, function authorization/execution, skills selection, and agent-run control.

### Converse mapping

Implement and test:

- System instructions, ordered conversation history, and the final instructions according to Yallmo's current turn semantics; use `modelInput` so permitted skill guidance is not lost.
- Role mapping and validation/coalescing required by the selected model without silently dropping semantic content.
- Function schemas, names, call IDs, structured arguments, function results, and error results.
- Multiple function calls and their result correlation; parallel behavior only where supported and permitted.
- Text, stop reasons, request/response identifiers, and usage metadata.
- Supported generation options and explicit rejection of unsupported settings or payloads.
- Clear behavior for length limits, filtering, empty responses, throttling, authentication, and unavailable model access.

Providers propose function calls; the existing runner validates and executes them. Do not introduce a provider-owned function-execution loop or copy deprecated legacy loops.

`AgentTurnResponse` currently lacks usage fields. Choose a minimal compatible usage representation or an internal provider result envelope. The trusted ledger must not depend on usage reported back by an untrusted sandbox caller.

### Streaming

`Agent.turn` currently returns a complete response; streaming is not already solved by selecting `ConverseStream`.

After complete-turn behavior is stable, define the smallest provider-neutral event contract and integrate it with existing runner/client transport behavior. Assemble tool argument fragments and expose complete validated function calls only when ready for execution. Preserve ordering, backpressure, terminal usage, and cancellation behavior. Keep the reservation until completion or conservative uncertain-outcome handling; disconnecting is not proof of zero cost.

## 6. Implementation milestones

### M0 — Resolve feasibility before provisioning

- Confirm the exact Amazon model ID and Converse/function-calling/streaming support.
- Verify an acceptable EU-only route, current regional prices, token-counting behavior, account access, and quotas.
- Agree actual allowances, currency, timezone, output limits, and residual-risk wording.
- Prove sandbox-to-host connectivity, authentication, and credential isolation.

**Exit:** recorded model/region/pricing decisions and a viable host transport. Stop if the model, residency, or cost requirements cannot be met.

### M1 — Infrastructure and manually authorized smoke test

- Implement/review OpenTofu, bootstrap temporary operator access, and apply only after explicit approval.
- Verify policy restrictions and alert delivery.
- Run a separately authorized, tightly bounded host-side smoke test to prove model access. Record its expected maximum cost; it precedes normal gateway enforcement and is not an unlimited diagnostic path.

**Exit:** approved model works in the approved destination and disallowed access is rejected.

### M2 — Trusted gateway and allowance enforcement

- Implement transactional reservations, approved price configuration, safe usage records, authentication, and fail-closed behavior.
- Integrate scoped AWS SDK resource management and explicit timeout/retry behavior.
- Test crashes, concurrent callers, restart, period rollover, and ambiguous delivery before allowing normal paid requests.

**Exit:** every normal inference path requires durable admission; the sandbox cannot bypass the limiter or edit its state.

### M3 — Yallmo complete-turn integration

- Add typed configuration, minimal agent/provider wiring, Converse mapping, function-call/result cycles, and safe administration projections.
- Preserve existing OAI and ChatGPT behavior; no broad provider rewrite.

**Exit:** multi-turn text and a real existing function round-trip work through the gateway with usage accounted for.

### M4 — Streaming

- Add event plumbing, text streaming, function-call assembly, interruption behavior, and final accounting.

**Exit:** streamed and non-streamed turns have equivalent semantic results and spending enforcement.

### M5 — Operational readiness

- Document setup, credential refresh, usage inspection, allowance changes, emergency disable, reconciliation, and teardown.
- Verify prompt privacy, secret redaction, dependency/security checks, and offline/live test separation.

**Exit:** a fresh operator can reproduce setup and exhaustion behavior without being promised an AWS invoice cap.

## 7. Validation and acceptance

Default tests must be offline and incur no AWS charges. Inject the SDK/transport, clock, prices, and ledger dependencies rather than creating hidden clients in business logic.

- Pure mapping fixtures: instructions/history, tools/results, malformed responses, unsupported payloads/options, and stop reasons.
- Configuration codecs and JVM/Scala.js compatibility; safe catalog/REPL/protocol display with no credentials.
- Ledger tests: exact allowance boundary, simultaneous reservations, retries, uncertain failures, crash recovery, UTC rollover, and fixed-precision arithmetic.
- Security tests: unauthorized gateway caller, oversized request, disallowed model/region/profile, attempts to override limits, sandbox credential absence, and ledger immutability from the sandbox.
- Streaming tests: fragmented JSON arguments, multiple calls, partial failures, cancellation, backpressure, and missing final usage.
- Infrastructure: `tofu fmt -check`, `tofu init -backend=false`, `tofu validate`, then a reviewed account-bound plan. No automatic apply from ordinary tests.
- Scala: narrow affected JVM suites plus shared/Scala.js compile checks; run scalafmt when Scala implementation changes.
- Live tests: explicitly enabled, temporary credentials, approved model/region, gateway-enforced tiny allowance, and confirmation that a rejected request does not reach AWS.

Final acceptance requires no silent regional/model fallback, no function execution in the provider, no real AWS credentials in the sandbox, durable allowance enforcement, and an operator-visible explanation that AWS alerts/prepayment are not guaranteed spending caps.

## 8. Operational safety and references

Emergency procedure: stop/disable gateway admission first, then revoke runtime access if necessary. Revocation and AWS budget actions may not cancel already accepted inference immediately. Keep ledger evidence for reconciliation. Destroying IaC resources does not erase outstanding charges or historical billing records.

Official references to recheck during M0:

- [Converse](https://docs.aws.amazon.com/bedrock/latest/APIReference/API_runtime_Converse.html)
- [ConverseStream](https://docs.aws.amazon.com/bedrock/latest/APIReference/API_runtime_ConverseStream.html)
- [Bedrock pricing](https://aws.amazon.com/bedrock/pricing/)
- [AWS Budgets](https://docs.aws.amazon.com/cost-management/latest/userguide/budgets-managing-costs.html)
- [AWS Advance Pay](https://docs.aws.amazon.com/awsaccountbilling/latest/aboutv2/manage-advancepay.html)
- [OpenTofu documentation](https://opentofu.org/docs/)
- Existing local note: [Bedrock.md](Bedrock.md)

AWS documentation pages could not be retrieved from the planning environment. Current prices, model availability, IAM details, inference destinations, and account-specific prepayment eligibility remain verification tasks, not facts established by this document.

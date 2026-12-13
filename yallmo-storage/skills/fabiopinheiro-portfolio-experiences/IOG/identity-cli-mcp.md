# Identity CLI MCP server

## Identity

- **Company:** IOG
- **Projects / products:** Identus (primary) and Lace
- **Domain:** Decentralised identity, developer tooling and AI-assisted workflows
- **Role / title:** Lead Software Engineer
- **Employment type:** Employment
- **Dates:** Approximately Sep 2025; confirm exact month if needed
- **Visibility:** Internal tooling and internal IOG CLI
- **Implementation language:** Scala
- **Links:** Internal repository / PR / release — not public

## Project context

The team used a low-level command-line wallet to manage decentralised identities through transaction metadata. The CLI supported identity creation and management, including entries in the PRISM Verifiable Data Registry (VDR). Engineers and QA regularly needed identities in particular states to exercise different test scenarios, but doing so required understanding and manually operating a low-level interface.

When the team began using Claude Code, Fábio identified MCP as a way to provide a higher-level, conversational interface to the same capabilities while retaining the CLI as the underlying implementation.

## My remit and ownership

- Independently designed and built a simple internal MCP server around a substantial part of the identity CLI.
- Exposed identity creation and management operations, including PRISM VDR entries, as tools available to Claude Code.
- Made it easier for engineering and QA to create test identities in required states without learning the CLI’s low-level workflow.
- Used the MCP server to demonstrate practical LLM tool use and the value of AI-assisted workflows to the team.
- The workflow was adopted successfully enough that the internal CLI gained a command to start the MCP server directly.

## Problem, action and outcome

### Test-state creation through a low-level CLI

- **Problem:** QA and engineers repeatedly needed identities in specific states for tests, but CLI operation required detailed knowledge and manual steps.
- **Action:** Built an MCP server that mapped much of the CLI functionality to tool calls usable from Claude Code.
- **Technical context:** MCP, Claude Code, internal command-line wallet, decentralised identities, transaction metadata and PRISM VDR.
- **Outcome:** Enabled faster experimentation and CLI use by abstracting its low-level interface for primary users, particularly QA.
- **Evidence:** TODO: repository, command name, PR, release notes, usage examples and teammate/QA feedback.

### LLM adoption demonstration

- **Problem:** The team needed a concrete, useful example of what LLM-enabled tooling could do in its actual development and testing workflows.
- **Action:** Demonstrated identity-management and test-state workflows through Claude Code and the MCP server.
- **Outcome:** The demonstration helped encourage LLM adoption within the team.
- **Evidence:** TODO: identify audience, follow-on adoption or related tools.

## Technologies and practices

- **AI and tooling:** Model Context Protocol (MCP), Claude Code, tool calling
- **Domain:** Decentralised identities, PRISM VDR, transaction metadata, wallet CLI
- **Engineering practices:** Developer experience, QA enablement, internal tooling, rapid experimentation
- **Languages / infrastructure:** Scala; TODO: record startup method and test strategy

## CV-ready bullets

- Built an internal MCP server that exposed Identus identity-wallet CLI capabilities to Claude Code, allowing engineering and QA to create and manage test identities and PRISM VDR entries through tool calls.
- Abstracted a low-level identity-management workflow, accelerating experimentation and test setup for users who did not need to learn the underlying CLI.
- Demonstrated practical LLM tool use to the team; the workflow was adopted into the internal CLI through a command to start the MCP server.

## Cover-letter angle

This project demonstrates pragmatic adoption of agent tooling: identifying a high-friction internal workflow, wrapping existing capabilities rather than rebuilding them, and enabling users through a secure domain-specific abstraction. It is strong evidence for AI-platform, developer-tooling, identity and technical-leadership roles.

## Keywords for tailoring

MCP, Model Context Protocol, Claude Code, LLM tooling, agent tools, developer experience, QA automation, internal tooling, decentralised identity, PRISM VDR, CLI, wallet

## Open questions / gaps

- Record the exact creation date and CLI command name.
- Capture the operations exposed and concrete test scenarios enabled.
- Obtain internal evidence of usage, adoption and the CLI integration.
- Confirm what information may be described externally without exposing internal implementation details.

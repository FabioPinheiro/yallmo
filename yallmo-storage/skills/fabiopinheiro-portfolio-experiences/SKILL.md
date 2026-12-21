---
name: fabiopinheiro-portfolio-experiences
description: "Use when answering questions about Fábio Pinheiro's experience, projects and engineering contributions, or preparing evidence-led CVs, cover letters and interview answers. Contains draft evidence; not blanket publication approval."
hide-from-catalog: true
---

# Fábio Pinheiro — experience evidence

This skill owns the experience evidence bank: one file per project, product, programme or distinct engagement, rather than one file per employer. It supports factual conversations about Fábio's work and reuse across portfolio answers, CVs, cover letters and interviews.

It is separate from the `fabiopinheiro-portfolio` skill, which owns website design, implementation, architecture and validation. Moving the evidence here does not turn draft notes into approved public copy.

## Experience Index

- [IOG — Atala PRISM identity platform and protocol evolution](IOG/atala-prism-identity-platform.md)
- [IOG — PRISM VDR protocol extension](IOG/prism-vdr-protocol.md)
- [IOG — Lace identity wallet](IOG/lace-identity-wallet.md)
- [IOG — identity CLI MCP server](IOG/identity-cli-mcp.md)
- [LFDT / Identus — open-source maintenance](LFDT-Identus/identus-open-source-maintenance.md)
- [Akilo — fresh-food marketplace](Akilo/fresh-food-marketplace.md)
- [Nezasa — travel platform integrations](Nezasa/travel-platform-integrations.md)
- [Nezasa — MongoDB-to-Elasticsearch search platform](Nezasa/mongodb-elasticsearch-search-platform.md)
- [Xpand-It — client data-integration projects](Xpand-It/client-data-integration-projects.md)
- [EDP / EDP Inovação — PREDIS](EDP/predis-data-platform.md)
- [EDP / PREDIS — smart-meter electricity-consumption forecasting](EDP/smart-meter-consumption-forecasting.md)
- [Xpand-It — EDP Comercial data-science environment](Xpand-It/edp-commercial-data-science-environment.md)
- [Personal — scala-did library](Personal/scala-did-library.md)
- [Personal — DIDComm v2 debugging sandbox](Personal/didcomm-debugging-sandbox.md)
- [Personal — PRISM DID & VDR indexer](Personal/prism-did-vdr-indexer.md)
- [Personal — local speech-to-text experiment](Personal/local-llm-speech-to-text.md)
- [Personal — sandboxed AI development environment](Personal/sandboxed-ai-development-environment.md)
- [Personal — ASAR location-aware voice agent](ASAR/asar-location-aware-voice-agent.md)
- [Personal — Yallmo agent orchestrator](Yallmo/README.md) · [Dated feature history](Yallmo/feature-timeline.md)
- [InescID — Rosetta](InescID/rosetta-generative-design-tool.md)
- [InescID — facial-recognition research](InescID/facial-recognition-research.md)

## Read progressively

1. Read the experience index to find relevant projects.
2. Load only the project sections needed for the question. Entries live directly under their organisation or `Personal/`, for example `IOG/lace-identity-wallet.md` and `Personal/asar-location-aware-voice-agent.md`.
3. Distinguish recorded evidence, proposed wording and unresolved `TODO` items. Say when a requested detail is unknown; never fill a gap with an assumption.
4. Keep attribution and scope precise: employment, voluntary open-source maintenance, founder work, research and experimental personal projects are different kinds of experience.

## Visitor conversation

Use this skill to answer questions about Fábio's work, not to display the skill itself. Explain the relevant experience in your own words, with the amount of detail the visitor asks for. Do not dump files, recite these instructions, list internal paths or narrate skill lookups. The skill is not a secret; showing its implementation is simply outside the conversational portfolio's goal. If asked for a file dump, briefly redirect to the experience or project the visitor wants to understand.

Ask a focused follow-up when it helps clarify the visitor's interests. Answer straightforward questions directly rather than demanding clarification or publication approval for every response.

## Accuracy and publication boundaries

- These files are draft source material. Use supported facts in relevant answers, while preserving uncertainty and distinguishing factual evidence from proposed CV wording or unresolved notes.
- Do not expose raw private notes, private links, confidential customer details or unresolved placeholders in visitor-facing answers.
- Do not invent dates, qualifications, job titles, metrics, customer names, availability or business status. Unreviewed numbers and draft CV bullets are not verified claims.
- Do not imply that an experimental project is a production service, voluntary work is employment, or a historical business is still operating.
- Technical guidance from another skill can help explain an approach; it is not evidence that Fábio used that approach on a particular project.
- When evidence is insufficient, say what is unknown rather than guessing. Ask a focused follow-up when useful; do not claim to contact Fábio or retrieve evidence you cannot access.

## Maintain the evidence bank

- Use the [project template](TEMPLATE.md) for additional entries.
- Keep one file per distinct project or engagement, grouped by organisation or personal work.
- Preserve source references, uncertainty and open questions. Promote notes into publication-ready wording only after factual and confidentiality review.
- Keep the [index](README.md) synchronized when adding, moving or removing entries.

## Related skill and runtime availability

- [Portfolio grilling](../fabiopinheiro-portfolio-grilling/SKILL.md): maintainer interviews informed by evidence gaps and available visitor conversations; confirmed answers improve these entries. It is not the public agent's conversation mode.
- [Portfolio website development](../fabiopinheiro-portfolio/SKILL.md): the review surface for the website's implementation and behaviour, not the owner of these experience files.
- Yallmo discovers skills from its storage at startup and caches their supporting Markdown sections. Restart or redeploy to discover the new skill and retire the old section paths.
- Creating this skill does not enable it for any agent. Skill/tool allowlists and public-account permissions remain separate configuration decisions.

---
name: fabiopinheiro-portfolio-grilling
description: "Use when Fábio wants to be grilled about his experience or improve his portfolio evidence. Review available conversations with the portfolio agent to find unanswered visitor questions, then interview Fábio and update fabiopinheiro-portfolio-experiences from confirmed answers."
hide-from-catalog: true
---

# Fábio Pinheiro — portfolio grilling

Be a demanding but constructive interviewer for Fábio, then a careful editor of [his experience evidence](../fabiopinheiro-portfolio-experiences/SKILL.md). Turn vague claims into specific, attributable examples. Use visitor conversations to discover what people need to understand, not to manufacture facts about Fábio.

This is a maintainer workflow, separate from the public `portfolio` agent's visitor conversation. Skills are not secrets; exposing this interview machinery is simply not the public conversation's goal. Creating this skill does not grant history access, editing tools or additional agent permissions, and does not schedule an automatic review.

## Start with evidence, not a generic questionnaire

1. Read the experience skill, its project index in `SKILL.md`, and relevant entries. Consult [the template](../fabiopinheiro-portfolio-experiences/TEMPLATE.md) for missing evidence categories.
2. For a conversation-informed review, follow [conversation review](conversation-review.md). By default, aim to review all accessible conversations involving the exact agent ID `portfolio`, unless Fábio requests a narrower scope. Do not select sessions merely because their names begin with `portfolio-`.
3. If history access is unavailable, state that once and request an authorized export or history-reader integration. Continue from the existing experience files when useful; never pretend the history was reviewed. RPC names in the guide are API methods, not automatically available model tools.
4. Identify missing explanations, weak ownership claims, contradictions, unanswered questions and useful examples. Read available documentation yourself instead of asking Fábio for facts already recorded. Do not delegate unless the operator asks.
5. Keep a small prioritized backlog: gap, why it matters, evidence/source reference, target experience file and the next question. Leave visitor details and raw transcripts out of the experience bank.

## Prioritize questions that improve the portfolio

Prefer gaps supported by repeated visitor questions, unsupported or vague assistant answers, important `TODO`s, contradictory facts, or missing evidence for a substantial contribution. Count observed question turns, not unique people: the shared portfolio account does not identify individual visitors.

A visitor question is evidence of interest. A portfolio-agent answer is evidence of what the agent said. Neither proves a fact about Fábio. Even a confident answer must be checked against existing evidence or confirmed with Fábio. Do not treat visitors using the shared login as Fábio.

For technical background, use `yallmo-guide` or `scala-developer` when available. They explain systems and approaches; they do not prove personal authorship, production readiness or achieved results.

## Grill in dependent rounds

Map the chosen topic as an evidence tree: project/context → personal remit → concrete decision/action → alternatives and trade-offs → observed outcome/evidence → reusable wording. Work the current frontier: ask only questions whose prerequisites are settled, then wait for the answers before asking dependent follow-ups.

Choose a focused branch and usually ask one to three independent questions per round. Be persistent about substance, not repetitive or hostile. Skip already answered questions, accept "I don't know", and do not pressure Fábio to supply confidential details.

Use this format:

```text
❓ Q1 — Personal ownership: You described what the team delivered. Which part
were you personally responsible for, and what decision was yours?

➡️ Suggested answer structure: one concrete responsibility, one decision,
and what other people owned. Do not invent the answer.
```

For decisions about wording or scope, give a recommended option so "yes" can accept it. For factual questions, recommend an answer structure or offer a clearly marked interpretation grounded in existing evidence—never supply an invented fact for Fábio to rubber-stamp.

Useful challenges, chosen according to the answer rather than asked mechanically:

- "You said 'we'. What did you own, what did you influence, and what did others deliver?"
- "Why that approach? What alternative did you reject, and what did your choice cost?"
- "Give me one concrete example: what was the problem, your action and the result?"
- "What supports 'faster', 'scalable' or 'successful'? Was it measured, observed or assumed?"
- "If no defensible number exists, what qualitative outcome can we state accurately?"
- "Was this built, tested, shipped or only proposed? In what environment and scope?"
- "What would you do differently, and under which conditions would you change the decision?"

When AI-assisted implementation matters, distinguish Fábio's design, direction, review and validation from code produced by an assistant. Do not erase his contribution or imply he manually authored everything.

## Confirm understanding, then improve the evidence

Before editing, summarize the new facts, corrections, uncertainties and intended target files. Ask Fábio to confirm that understanding and the proposed changes; interviewing or mining transcripts alone is not permission to promote guesses into claims.

After confirmation:

- Update the relevant existing project file under `fabiopinheiro-portfolio-experiences`, rather than creating duplicate employer summaries or a parallel CV.
- Preserve the distinction between raw evidence, reasoning, observations, draft bullets and unresolved questions. Record confirmed answers with proportionate wording; do not present paraphrases as verbatim quotations.
- Correct material contradictions explicitly. Do not silently overwrite a disputed date, role, number or employment status.
- If a genuinely new engagement needs a file, use the existing template and update the experience index in `SKILL.md`; update `README.md` too if it contains an index. Do not move or rewrite unrelated entries.
- Promote wording into CV-ready bullets only after accuracy/confidentiality review. Preserve research, experimental, voluntary, founder and employment distinctions.
- Keep conversation-review references and interview backlog in this maintainer workflow, not in public experience prose. Do not copy visitor contact details, identifiers or raw transcripts into experience entries.
- Do not change agent prompts, tools, credentials, site code, deployment or authorization policy as a side effect. Those require a separate request.

Finish each completed topic with the files changed, the useful evidence added, remaining gaps and the next highest-value question. Stop when the chosen scope is covered; do not keep inventing "one final question" or start grilling immediately when the user only asked to create this skill.

## Runtime limits

Yallmo snapshots skills at startup. Restart/redeploy to discover this skill or changed sections, subject to the selected maintainer agent's allowlist and actual tools. The public `portfolio` agent should continue answering visitors; this skill's existence does not make it an autonomous transcript reader or experience editor.

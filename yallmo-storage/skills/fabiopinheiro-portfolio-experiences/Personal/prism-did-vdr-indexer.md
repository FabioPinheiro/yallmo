# PRISM DID & VDR indexer — independent mainnet data tooling

## Identity

- **Company:** None; independent post-IOG work.
- **Project / product:** PRISM DID & VDR indexer; `prism-mainnet` data mirror.
- **Domain:** Cardano identity indexing, verifiable data and lightweight resolution
- **Role / title:** Creator / developer
- **Employment type:** Independent open-source work after leaving IOG; not automatically an LFDT-owned service.
- **Dates:** After leaving IOG, according to Fábio; exact dates TODO. Do not derive dates from unreconfirmed older employment notes.
- **Location / working model:** TODO
- **Links:** [prism-mainnet](https://github.com/FabioPinheiro/prism-mainnet), [scala-did](https://github.com/FabioPinheiro/scala-did)

## Project context

After leaving IOG, Fábio created a PRISM DID & VDR indexer. The linked `prism-mainnet` repository describes a read-only mirror of PRISM data anchored on Cardano mainnet, distributed as plain files for lightweight clients. Indexer code and the data-serving repository are related artifacts, not necessarily the same component.

## My remit and ownership

- Created the independent PRISM DID & VDR indexer after leaving IOG.
- Supplied `prism-mainnet` as the public reference for this work.
- Exact boundaries between indexer, CLI, export pipeline, mirror and client-side verification code remain to be recorded.

## Evidence and raw notes

- **Problem / opportunity:** A browser or mobile client should not need to rescan Cardano transactions from scratch to obtain PRISM events.
- **Action / delivery:** Fábio created the indexer. The repository README documents incremental indexing, export to per-reference files and distribution through GitHub.
- **Technical context:** Cardano PRISM transaction metadata, Blockfrost, MongoDB indexing state, GitHub Actions and raw-file distribution, as documented by the repository.
- **Result / impact:** A public mainnet-data artifact and documented pipeline. Clients are instructed to verify retrieved events locally; “trustless” is the repository's design description, not an independently audited security conclusion.
- **Evidence or source:** Fábio's direct interview account and [prism-mainnet README](https://github.com/FabioPinheiro/prism-mainnet).
- **Numbers / scope:** README documents a 30-minute job schedule, not a verified freshness or uptime guarantee. No measured cost/performance gains or adoption counts recorded.

### Source/version caveat

The `prism-mainnet` README points to `scala-did` for the indexer/exporter implementation. The current `scala-did` README also links a separately extracted `cardano-prism-cli` project. Confirm current code location and version before describing module boundaries or deployment commands. The README mainly describes DID data; Fábio's broader VDR indexing scope still needs a concrete example.

Related: [scala-did](scala-did-library.md), [earlier employed VDR protocol design](../IOG/prism-vdr-protocol.md), [voluntary Identus maintenance](../LFDT-Identus/identus-open-source-maintenance.md).

## Technologies and practices

- **Languages / frameworks:** Scala ecosystem CLI/library; exact personally owned components TODO.
- **Platform / infrastructure:** Cardano mainnet, Blockfrost, MongoDB, GitHub Actions and raw-file hosting, per README.
- **Architecture / protocols:** PRISM DID/VDR events, incremental indexing, file exports, client-side verification model.
- **Delivery / quality:** Public data distribution and documented reproducibility; independent verification, operational history and tests TODO.
- **Domain knowledge:** Identity event resolution and blockchain data indexing.

## CV-ready bullets

Conservative draft; final external wording still needs accuracy review.

- Created an independent PRISM DID & VDR indexer after leaving IOG, with a public mainnet-data mirror for lightweight access to Cardano-anchored PRISM data.

## Cover-letter angle

This demonstrates continued investment in identity infrastructure beyond employment and a concrete lightweight data-distribution approach. Verify the current component boundaries and validation model before presenting detailed security, cost or performance claims.

## Keywords for tailoring

PRISM, did:prism, VDR, Cardano, indexer, Scala, lightweight clients, verifiable data, GitHub Actions, blockchain metadata, open source

## Open questions / gaps

- Confirm creation dates, current source repositories and division of implementation ownership.
- Show a VDR storage entry being indexed and resolved, not only DID data.
- Explain client-side verification and remaining trust/freshness assumptions.
- Record tests, deployments, adopters and measured operational outcomes.

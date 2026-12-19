# Atala PRISM — identity platform and protocol evolution

## Identity

- **Company:** IOG
- **Project / product:** Atala PRISM; subsequent open-source transition to Identus
- **Domain:** Self-Sovereign Identity (SSI), Decentralized Identifiers (DIDs), Verifiable Credentials (VCs)
- **Role / title:** Responsibilities evolved from development into research, community engagement, architecture and team leadership. Earlier notes record Lead Software Engineer; exact title chronology remains to be confirmed.
- **Employment type:** Employment
- **Dates:** From joining IOG until transfer to Lace in the final year of employment; exact project dates TODO. Earlier notes record overall IOG tenure as Sep 2021 – May 2026; those dates have not been reconfirmed in this interview.
- **Location / working model:** Earlier notes say Singapore; confirm working model and period.
- **Links:** [PRISM DID method specification](https://github.com/input-output-hk/prism-did-method-spec/)

## Project context

Fábio joined IOG in the Atala PRISM team, working on a decentralised-identity solution. His early work used an existing draft PRISM protocol; his later responsibilities included improving that protocol and opening it to the community. The project was open-sourced into Hyperledger as Identus and subsequently became part of Linux Foundation Decentralized Trust (LFDT).

This work precedes his [Lace assignment](lace-identity-wallet.md). It must not be presented as work performed entirely within Lace.

## My remit and ownership

- First main task: integrate a Know Your Customer (KYC) solution using the initial draft PRISM protocol to issue Verifiable Credentials.
- Subsequently worked on improving the node responsible for indexing blockchain-based identities.
- Participated in W3C community meetings on identity-related topics; this establishes participation, not authorship of W3C standards.
- Became responsible for improving the PRISM protocol and making it open source.
- Responsibilities grew from implementation into research, community connection, architecture and team leadership; exact team boundaries and decision rights remain to be recorded.
- Designed a PRISM VDR extension in coordination with cryptography researchers; see the [separate VDR entry](prism-vdr-protocol.md).
- Became an Identus maintainer through employment; see [maintenance and the later voluntary phase](../LFDT-Identus/identus-open-source-maintenance.md).

## Evidence and raw notes

### KYC-to-credential integration

- **Problem / opportunity:** Use the draft PRISM identity protocol to support a KYC workflow that generated VCs.
- **Action / delivery:** Fábio integrated a KYC solution with the initial draft protocol as his first main task.
- **Technical context:** KYC, PRISM, SSI, VCs.
- **Result / impact:** Established a concrete credential-issuance integration task; deployment environment, users and operational outcome remain unconfirmed.
- **Evidence or source:** Fábio's direct interview account, confirmed for recording in this evidence bank.
- **Numbers / scope:** TODO: integration boundaries, collaborators, delivery milestone; do not identify a KYC provider without confirmation.

### Identity-node and protocol development

- **Problem / opportunity:** Improve the identity-indexing node and evolve the draft protocol supporting blockchain-based identities.
- **Action / delivery:** Worked on the node, then took responsibility for improving the protocol and making it open source. Participated in W3C community discussions during this period.
- **Technical context:** Cardano, blockchain transaction metadata, DID creation/management/resolution, identity indexing.
- **Result / impact:** Protocol and ecosystem became publicly available through the Identus transition. Specific protocol changes, releases and personal implementation scope need supporting examples.
- **Evidence or source:** Fábio's interview account; [public specification repository](https://github.com/input-output-hk/prism-did-method-spec/) and its linked DID-method specification establish the technical artifact, not sole authorship.
- **Numbers / scope:** TODO: team size, exact responsibilities, release milestones, adoption and operational measures.

## Technologies and practices

- **Languages / frameworks:** TODO: confirm project-specific Scala/ZIO scope rather than infer it from other work.
- **Platform / infrastructure:** Cardano; identity-indexing node.
- **Architecture / protocols:** PRISM / `did:prism`, SSI, DIDs, Verifiable Credentials, KYC integration.
- **Delivery / quality:** Protocol evolution, open-source transition, community participation, architecture and team leadership.
- **Domain knowledge:** Decentralised identity and identity lifecycle management.

## CV-ready bullets

Conservative drafts based on the confirmed account; final external wording still needs accuracy/confidentiality review.

- Integrated a KYC solution with the draft Atala PRISM protocol to support issuance of Verifiable Credentials.
- Improved Atala PRISM's blockchain identity-indexing node and subsequently took responsibility for evolving the PRISM protocol and making it open source.
- Combined identity-platform engineering with W3C community participation, later taking on architecture, team-leadership and open-source-maintainer responsibilities.

## Cover-letter angle

This work demonstrates progression from a concrete identity integration into platform and protocol responsibility. It supports discussions of decentralised-identity engineering, standards-community engagement and technical leadership, provided specific decision examples are added rather than relying on broad leadership claims.

## Keywords for tailoring

Atala PRISM, Identus, did:prism, SSI, decentralised identity, KYC, Verifiable Credentials, Cardano, identity indexing, protocol design, W3C community, technical leadership, open source

## Corrections and unresolved earlier claims

- Earlier Lace notes attributed the full IOG period and PRISM protocol work to Lace. Fábio corrected this: he started in Atala PRISM and moved to Lace in his final year.
- Earlier wording said “authored `did:prism`.” Fábio confirmed replacing that blanket claim with responsibility for evolving an existing draft, while documenting his original contributions separately.
- Earlier notes claimed separation of indexing and verification significantly reduced infrastructure cost and improved performance. The project attribution, personal contribution, comparison and supporting outcomes have not been established in this interview. Keep that claim out of CV-ready wording until verified; do not silently discard the outstanding evidence lead.
- Earlier notes referred to alignment with DIF specifications. W3C community participation is now confirmed, but the exact DIF specifications and contributions remain unconfirmed.

## Open questions / gaps

- Confirm overall IOG dates, Atala PRISM/Lace transfer date, title progression, team size and stakeholders.
- Record one concrete protocol change, rejected alternative and resulting trade-off.
- Record exact KYC integration delivery status and node improvements.
- Identify protocol PRs, releases, community contributions and public evidence of personal ownership.

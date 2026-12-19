# Identus — open-source maintenance, employed and voluntary phases

## Identity

- **Organisation:** Hyperledger Identus; subsequently part of LFDT (Linux Foundation Decentralized Trust)
- **Project / product:** Identus ecosystem
- **Domain:** Decentralised identity
- **Role / title:** Open-Source Maintainer
- **Employment type:** Became a maintainer through IOG employment; continued maintenance voluntarily after leaving IOG. This is not a claim of employment by LFDT.
- **Dates:** Maintainer role continues at the time of Fábio's account. Earlier notes record Oct 2023 as the start; confirm that date and the paid-to-voluntary transition date.
- **Location / working model:** Open-source collaboration; location TODO.
- **Links:**
  - [DIDComm v2 Mediator](https://github.com/hyperledger-identus/mediator)
  - [PRISM VDR driver and specification](https://github.com/hyperledger-identus/prism-vdr-driver)
  - [PRISM DID method specification](https://github.com/input-output-hk/prism-did-method-spec/)

## Project context

The identity work Fábio joined at IOG began in Atala PRISM and was open-sourced into Hyperledger as Identus, subsequently becoming part of LFDT. He became a maintainer through his employment and continued voluntarily after leaving. This entry covers ecosystem stewardship; protocol-design work and independently developed tools have separate entries.

## My remit and ownership

- Took responsibility for improving and open-sourcing PRISM during his IOG role, and became an Identus maintainer through that employment.
- Continues as a voluntary maintainer after leaving IOG.
- Existing notes record repository/dependency maintenance, architecture, documentation and community support; specific repositories and examples for each activity remain to be attached.
- His independently developed `scala-did` library was used by the Identus DIDComm mediator, which was also used by the company. This confirms library adoption, not yet ownership of the entire mediator service.

## Evidence and raw notes

### Maintainer continuity

- **Problem / opportunity:** Develop and sustain an open-source identity ecosystem beyond the originating company engagement.
- **Action / delivery:** Became a maintainer while employed at IOG, then continued maintenance voluntarily after leaving.
- **Technical context:** Identus, PRISM, decentralised identity and supporting libraries.
- **Result / impact:** Continued maintainer involvement after employment; specific releases, fixes and community outcomes TODO.
- **Evidence or source:** Fábio explicitly corrected the earlier “voluntary throughout” description in the interview.
- **Numbers / scope:** Exact dates, repository remit, release responsibilities and contributor scope TODO.

### DIDComm mediator and library adoption

- **Problem / opportunity:** Asynchronous communication between DIDs when recipients are not continuously available.
- **Action / delivery:** The [Identus mediator](https://github.com/hyperledger-identus/mediator) uses Fábio's independently developed [`scala-did`](../Personal/scala-did-library.md). Fábio confirmed company use of the mediator.
- **Technical context:** DIDComm v2; mediator holds encrypted messages until recipients retrieve them. Its README documents message forwarding/storage and pickup, including mobile recipients.
- **Result / impact:** A named downstream use of Fábio's library; no traffic, adoption count, security audit or service-level result established.
- **Evidence or source:** Fábio's account; mediator README; `scala-did` README lists the mediator as an adopter.
- **Ownership limit:** Fábio has not yet specified which mediator service components he personally designed, implemented or maintained. Do not equate library authorship with sole service authorship.

### Related independent work

- [`scala-did` and ecosystem integrations](../Personal/scala-did-library.md): created outside employment, with company/ecosystem adoption.
- [DIDComm v2 debugging sandbox](../Personal/didcomm-debugging-sandbox.md): created in his free time.
- [PRISM DID & VDR indexer / mainnet mirror](../Personal/prism-did-vdr-indexer.md): created after leaving IOG; separate from employed protocol design and not automatically an LFDT-owned service.
- [PRISM VDR protocol design at IOG](../IOG/prism-vdr-protocol.md): separate ownership and security-review evidence.

## Technologies and practices

- **Languages / frameworks:** Scala for the independent library and tooling; earlier Scala/ZIO/TypeScript ecosystem notes need per-repository personal-scope confirmation.
- **Platform / infrastructure:** Cardano for PRISM; mediator README documents JVM service and MongoDB, without yet establishing Fábio's ownership of those components.
- **Architecture / protocols:** DID/SSI, DIDComm v2, `did:prism`, VDR, Verifiable Credentials.
- **Delivery / quality:** Open-source maintenance, dependency management, documentation and community collaboration; concrete examples TODO.
- **Domain knowledge:** Decentralised identity and asynchronous encrypted messaging.

## CV-ready bullets

Conservative drafts; final external wording still needs accuracy/confidentiality review.

- Became an Identus open-source maintainer through IOG employment and continued voluntary maintenance after leaving the company.
- Developed the independent `scala-did` library used by the Identus DIDComm v2 mediator for asynchronous communication between DIDs.

## Cover-letter angle

This demonstrates continuity of technical stewardship across employment and voluntary open-source work. Combine a specific maintenance example with the separately documented library adoption, without implying LFDT employment or claiming ownership of every ecosystem component.

## Keywords for tailoring

Identus, Hyperledger, LFDT, open source, maintainer, Scala, decentralised identity, DIDComm v2, did:prism, VDR, documentation, community collaboration, dependency maintenance

## Corrections to earlier notes

- Replaces “Volunteer Open-Source Maintainer” and “voluntary, concurrent open-source work” as blanket descriptions: the role began through employment and became voluntary after IOG.
- Earlier “one of the original volunteer maintainers” wording overstated the voluntary phase. Original-maintainer status and the Oct 2023 date need evidence before reuse.
- Do not infer the voluntary transition date from the unreconfirmed May 2026 end date in older IOG notes.

## Open questions / gaps

- Confirm maintainer start date, IOG departure/voluntary transition date and current repository remit.
- Capture releases, notable PRs, issues resolved and documentation/community contributions.
- Clarify personal ownership of mediator design, implementation, testing and operation.
- Record dates and public evidence without exposing confidential company usage details.

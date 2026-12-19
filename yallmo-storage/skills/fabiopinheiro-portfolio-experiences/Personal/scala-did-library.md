# scala-did — independent DID and DIDComm library

## Identity

- **Company:** None; independently developed outside work.
- **Project / product:** `scala-did`
- **Domain:** DIDs, DIDComm v2 and identity developer tooling
- **Role / title:** Creator / developer
- **Employment type:** Independent personal open-source work; downstream company use does not make its creation an employment assignment.
- **Dates:** TODO: start date and release milestones.
- **Location / working model:** Developed in free time.
- **Links:** [Repository](https://github.com/FabioPinheiro/scala-did), [documentation](https://did.fmgp.app/docs/), [published artifacts](https://central.sonatype.com/namespace/app.fmgp)

## Project context

Fábio developed his own Scala library for DIDs outside work. Its README describes a Scala/Scala.js DID and DIDComm library aiming to make DIDComm v2 type-safe and easy to use. It became a building block for company and independent ecosystem tools.

## My remit and ownership

- Created and developed the library independently.
- Reports downstream use by the DIDComm mediator, a Universal DID Resolver integration, a lightweight indexer and other products.
- Exact modules, release responsibilities, collaborators and implementation/validation workflow remain to be recorded; do not imply sole authorship of every contribution.

## Evidence and raw notes

- **Problem / opportunity:** Provide reusable Scala DID and DIDComm functionality.
- **Action / delivery:** Developed and published the independent library; its README links JVM/Scala.js artifacts, documentation and demonstrations.
- **Technical context:** Scala, Scala.js, DIDs, DIDComm v2; module-specific scope TODO.
- **Result / impact:** Fábio identifies use by the [Identus mediator](https://github.com/hyperledger-identus/mediator), Universal DID Resolver integration and lightweight indexing tools. The README corroborates mediator adoption; exact resolver component and other product references remain to be captured. Do not describe this as W3C endorsement or adoption of the entire library by W3C.
- **Evidence or source:** Fábio's direct interview account; repository README and its adopter/ecosystem links.
- **Numbers / scope:** No defensible adoption counts, performance or reliability metrics recorded.

Related projects: [DIDComm debugging sandbox](didcomm-debugging-sandbox.md), [PRISM DID & VDR indexer](prism-did-vdr-indexer.md), [Identus ecosystem maintenance](../LFDT-Identus/identus-open-source-maintenance.md).

## Technologies and practices

- **Languages / frameworks:** Scala, Scala.js; confirm personally owned ZIO/cryptography modules before elaborating.
- **Platform / infrastructure:** JVM and JavaScript artifacts documented in README; Maven Central publication.
- **Architecture / protocols:** DIDs, DIDComm v2, DID-method modules.
- **Delivery / quality:** Public library, documentation, CI and dependency automation documented in README; test coverage/security validation TODO.
- **Domain knowledge:** Decentralised identity and encrypted messaging.

## CV-ready bullets

Conservative draft; final external wording still needs accuracy review.

- Created `scala-did`, an independent Scala/Scala.js DID and DIDComm library adopted by the Identus DIDComm mediator.

## Cover-letter angle

This demonstrates independent library development with a concrete downstream adopter. Add a precise API/design decision and interoperability or validation evidence to strengthen the engineering story without relying on broad security or adoption claims.

## Keywords for tailoring

Scala, Scala.js, library design, DID, DIDComm v2, open source, developer tooling, Identus, interoperability

## Open questions / gaps

- Confirm start date, significant releases, module ownership and collaborators.
- Identify the exact Universal DID Resolver integration and repository; Fábio initially called it “W3C Universal DID Resolver,” but organisational attribution is not established.
- Name other adopters and attach public dependency/integration references.
- Record design trade-offs, interoperability testing, security review and implementation workflow, including AI assistance if applicable.

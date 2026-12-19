# PRISM — Verifiable Data Registry protocol extension

## Identity

- **Company:** IOG; public artifacts now in the Hyperledger Identus ecosystem
- **Project / product:** PRISM VDR protocol extension
- **Domain:** Verifiable Data Registries (VDRs), Verifiable Credentials, Cardano
- **Role / title:** Protocol designer as part of IOG responsibilities; exact formal title and dates TODO.
- **Employment type:** Employment for the design described here; do not assume all later repository activity was paid work.
- **Dates:** During IOG employment; exact design, implementation and maintenance periods TODO.
- **Location / working model:** TODO
- **Links:**
  - [VDR specification](https://github.com/hyperledger-identus/prism-vdr-driver/blob/main/prism-vdr-specification.md)
  - [VDR driver implementation](https://github.com/hyperledger-identus/prism-vdr-driver)
  - [Underlying PRISM DID method](https://github.com/input-output-hk/prism-did-method-spec/)

## Project context

Fábio designed an extension of PRISM into a VDR on Cardano. He identifies revocation of Verifiable Credentials as the first use case motivating the work. The public specification describes immutable blockchain events for identities and storage entries, allowing authorised updates to verifiable state.

## My remit and ownership

- Designed the PRISM protocol extension for a Cardano-based VDR.
- Coordinated with the cryptography research team on protocol and algorithm security.
- Personal authorship of individual specification sections, driver components, tests and releases remains to be detailed. A linked implementation is not proof that Fábio wrote all of it.

## Evidence and raw notes

### VDR design motivated by credential revocation

- **Problem / opportunity:** Support VC revocation through a PRISM VDR extension.
- **Action / delivery:** Designed the extension, coordinating with cryptography researchers on its security.
- **Technical context:** Cardano transaction metadata, PRISM identity state and verifiable data lifecycle.
- **Result / impact:** Public specification and a driver implementation exist. The deployment/adoption of the revocation use case itself remains unconfirmed.
- **Evidence or source:** Fábio's direct interview account and confirmation that “revocation” was the intended term; public specification and driver linked above.
- **Numbers / scope:** No personal delivery metrics or adoption figures established.

### Public artifact context — not personal-attribution evidence

- The VDR specification labels itself a **draft proposal**. It defines SSI entries and storage entries, including create/update/deactivate operations, signature validation and event ordering.
- It mentions both legacy `IssueCredentialBatch` revocation and a status-list example for storage entries. Their historical relationship to Fábio's design has not yet been explained; do not claim he introduced all PRISM revocation functionality.
- The driver README documents an implementation, published JVM artifacts and a Project Catalyst milestone with a stated delivery date of 8 Sep 2025. This is repository-documented context, not independent verification of acceptance or Fábio's personal delivery date.
- Coordinating security work does not establish a formal certification, audit result or proof of security. Record the actual review outcome before making any such claim.

## Technologies and practices

- **Languages / frameworks:** TODO: confirm Fábio's implementation scope and languages.
- **Platform / infrastructure:** Cardano, blockchain transaction metadata.
- **Architecture / protocols:** PRISM VDR, `did:prism`, signed events, storage lifecycle, credential revocation.
- **Delivery / quality:** Protocol design, collaboration with cryptography researchers; security-review method and results TODO.
- **Domain knowledge:** Verifiable registries, credential status and decentralised identity.

## CV-ready bullets

Conservative draft; final external wording still needs accuracy/confidentiality review.

- Designed a Cardano-based PRISM VDR protocol extension, with Verifiable Credential revocation as its first use case, coordinating with cryptography researchers on protocol and algorithm security.

## Cover-letter angle

This is evidence of protocol-design responsibility and collaboration across engineering and cryptography research. Strengthen it with the original system limitation, an explicit design trade-off and a verified delivery outcome before presenting it as an end-to-end shipped revocation solution.

## Keywords for tailoring

PRISM, VDR, Verifiable Data Registry, Cardano, credential revocation, Verifiable Credentials, protocol design, cryptography research, signed events, decentralised identity

## Open questions / gaps

- What limitation in legacy credential-batch revocation motivated the extension, and why general-purpose storage entries?
- Which specification rules, algorithms, driver components and tests did Fábio personally own?
- What did the cryptography researchers review, what changed, and what outcome can be stated publicly?
- Was revocation demonstrated, integrated, deployed or adopted? Distinguish it from driver availability.
- Confirm dates, collaborators, PRs and releases.

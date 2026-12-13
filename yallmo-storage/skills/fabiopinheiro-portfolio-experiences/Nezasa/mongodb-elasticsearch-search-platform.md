# Nezasa — MongoDB-to-Elasticsearch search platform

## Identity

- **Company:** Nezasa
- **Project / product:** Dashboard search platform
- **Domain:** Travel technology and white-label travel products
- **Role / title:** Software Engineer
- **Employment type:** Employment
- **Dates:** Final year of employment at Nezasa (approximately 2019–2020)
- **Location / working model:** Lisbon, Portugal & Zurich, Switzerland
- **Links:** Internal project material — not public

## Project context

Dashboard searches placed excessive load on MongoDB and did not meet the desired sub-500 ms response time. The existing search capability did not support fuzzy full-text search, ordering, or matching German words that can be written in multiple valid ways. Some desired searchable fields were calculated at query time rather than stored.

## My remit and ownership

- Designed and delivered a search platform that offloaded dashboard-query load from MongoDB.
- Designed the data model in which MongoDB remained the source of truth and Elasticsearch held denormalised, search-optimised documents.
- Built a Scala/Cats Effect indexing worker with two operating modes: full index and live index. The live mode was driven by MongoDB change streams.
- Designed worker state and recovery so that interrupted jobs could resume from an offset stored in Elasticsearch rather than restart; even the optimised full index took more than 1.5 hours.
- Managed two Elasticsearch indexes, allowing a new version to be loaded and then switched in without downtime.
- Handled legacy data inconsistent with the current schema, and races arising when a logical update spanned multiple non-atomic MongoDB collection updates.

## Problem, action and outcome

### Search capability and performance

- **Problem:** The in-house search/DSL placed load on the primary database, had limited search features, and was too slow for dashboard queries. A further requirement was to find German words that may have multiple valid written forms.
- **Action:** Used prior Apache Solr and Lucene experience to design an Elasticsearch-based search capability with fuzzy full-text search, ordering and German-language spelling-variant matching. Denormalised multiple MongoDB collections into a query-optimised search structure, including fields previously calculated on the fly.
- **Outcome:** The experimental search feature was adopted by almost all clients in place of the in-house DSL. For major white-label customers, including FTI Touristik GmbH and TUI, p90 search latency improved from around 5 seconds to around 0.2 seconds—approximately 20–30x faster.
- **Evidence:** Customer names may be used. TODO: confirm adoption definition, measurement period and query mix before using this externally.

### Full and live indexing

- **Problem:** The solution needed both a consistent initial index and ongoing live updates, without service downtime or loss of progress after a worker failure.
- **Action:** Built a Scala/Cats Effect indexing worker with two operating modes. Full index populated a new Elasticsearch index from stored MongoDB data, reading from a clone replica rather than the primary database. Live index consumed MongoDB change streams. Stored worker progress as an offset in Elasticsearch, allowing recovery after crashes or stops. Used two Elasticsearch indexes: one remained active while the other was loaded, then the system switched to the newly loaded index.
- **Outcome:** Enabled long-running re-indexes and index-structure changes without downtime while avoiding additional load on the primary MongoDB database during full indexing.
- **Evidence:** TODO: document the exact switching mechanism and how changes occurring during a full index were reconciled.

### Data consistency

- **Problem:** Older records could be inconsistent with the current data structure. In addition, updates to one logical travel element could touch multiple MongoDB collections and were not atomic, creating races in the change stream.
- **Action:** In live mode, processed MongoDB change streams in micro-batches and grouped related events by travel element in a processing pipeline. For each travel element, loaded the complete element and its associated data across collections, performed the required calculations, extracted the query fields, and indexed the resulting document in Elasticsearch. This expensive rehydration step ensured the search document represented the complete travel element rather than an individual partial change.

  When an element was inconsistent, retried after 1, then 3, then 10 seconds. If it remained unloadable, recorded it in a separate MongoDB collection for developer investigation rather than stopping the pipeline.
- **Evidence:** TODO: record the precise event grouping/correlation key and the exact definition of an unloadable element.

## Technologies and practices

- **Languages / frameworks:** Scala, Cats Effect
- **Search and storage:** Elasticsearch, MongoDB, MongoDB change streams; prior Apache Solr and Lucene experience
- **Architecture:** Denormalised read models, micro-batched event-driven updates, full and live indexing, two-index zero-downtime cutover
- **Reliability:** Elasticsearch-backed offsets, crash recovery, retry delays (1/3/10 seconds), unloadable-record capture, inconsistent historical data and non-atomic multi-collection update handling
- **Cloud / deployment:** AWS; **TODO:** confirm the AWS services, runtime and deployment platform
- **Domain knowledge:** Dashboard search, travel itineraries and white-label travel products

## CV-ready bullets

- Designed and delivered a MongoDB-to-Elasticsearch search platform that moved dashboard-query load away from the source database, added derived searchable fields, and introduced fuzzy full-text search, ordering and German spelling-variant matching.
- Modelled MongoDB as the source of truth and built denormalised Elasticsearch read models, updated from MongoDB change streams, for query-efficient dashboard search.
- Built a Scala/Cats Effect worker with full and live indexing modes, Elasticsearch-backed recovery offsets, and two-index cutovers for long-running re-indexes without downtime; full indexing used a MongoDB clone replica.
- Built a micro-batched change-stream pipeline that rehydrated complete travel elements, calculated derived query fields, retried inconsistent data with bounded delays, and captured unloadable records for investigation.
- Improved p90 search latency from around 5 seconds to around 0.2 seconds—approximately 20–30x faster—for major white-label customers including FTI Touristik GmbH and TUI.

## Cover-letter angle

This project demonstrates backend ownership of an event-driven search system: designing a denormalised read model, synchronising it from a NoSQL source of truth, managing recovery and data consistency in a Scala/Cats Effect worker, and delivering a measurable latency improvement. It is highly relevant to Scala, Cats Effect, Elasticsearch, cloud-data and distributed-systems roles.

## Keywords for tailoring

Scala, Cats Effect, Elasticsearch, MongoDB, MongoDB change streams, AWS, Apache Solr, Lucene, event-driven architecture, micro-batching, denormalisation, read models, German-language search, spelling-variant matching, full-text search, fuzzy search, indexing, zero-downtime deployment, offset recovery, data consistency, backend services, travel technology

## Open questions / gaps

- Which AWS services and deployment/runtime platform hosted the worker and Elasticsearch/MongoDB components?
- What exact mechanism switched between the two Elasticsearch indexes?
- How were MongoDB changes that occurred while a full index was running reconciled before the index switch?
- What does “almost all clients” mean, and over what period did they adopt the experimental search feature?
- What was the measurement period and query mix behind the roughly 5 s to 0.2 s p90 improvement?

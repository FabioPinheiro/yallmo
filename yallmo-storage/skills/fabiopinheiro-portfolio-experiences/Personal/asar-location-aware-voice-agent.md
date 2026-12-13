# ASAR — location-aware voice agent

## Identity

- **Company:** Personal project
- **Project name:** ASAR
- **Status:** Active development / experimental; no production environment
- **Domain:** Agentic systems, geospatial context, local experimentation and voice interfaces
- **Repository:** TODO: confirm whether private repository should be recorded

## Project context

ASAR is a personal experimental agentic application intended to provide spoken context while Fábio is walking. It uses the user’s current location to identify nearby known buildings, points of interest and local events, then generates an audio response with relevant context.

The project is being developed as an experiment rather than a production service. Location data remains in the development environment; there is no production deployment.

## My remit and ownership

- Designing and implementing the agentic-loop logic in Scala.
- Integrating LLMs from OpenAI and Google Gemini.
- Obtaining current location through the browser Web Geolocation API.
- Querying nearby map features and points of interest through the Overpass API.
- Combining map results with LLM knowledge and other open APIs to obtain context about relevant locations.
- Calculating distance between the current location and candidate points of interest.
- Generating spoken output through Google Gemini and OpenAI text-to-speech models.

## Tooling and service integrations

- **Agent logic:** Scala
- **LLMs:** OpenAI and Google Gemini
- **Location:** Web Geolocation API — https://developer.mozilla.org/pt-BR/docs/Web/API/Geolocation_API
- **Maps / points of interest:** Overpass API interpreter — https://overpass-api.de/api/interpreter
- **Information retrieval:** LLM knowledge and other open APIs (TODO: name APIs when selected)
- **Voice output:** `gemini-3.1-flash-tts-preview` and OpenAI `gpt-4o-mini-tts`

## Problem, action and intended outcome

- **Problem / opportunity:** Location-aware information is often fragmented across maps, search and local knowledge sources.
- **Action:** Developing an agent that selects nearby relevant places, gathers context through tools and produces a spoken answer.
- **Technical context:** Scala, agentic loop, LLM tool use, browser geolocation, Overpass, distance calculation and text-to-speech.
- **Current outcome:** Active experimentation; do not claim reliability, user adoption or production performance.

## Privacy and deployment

- Built solely for experimentation at this stage.
- Location data is retained in the development environment.
- There is no production environment or external user deployment.
- TODO: Document retention, logging and API data-sharing behaviour before any broader use.

## CV-ready guidance

Keep this as a personal project or cover-letter example while it is experimental. It is relevant to roles involving Scala, AI agents, tool orchestration, geospatial data or voice experiences.

Potential targeted bullet:

- Developing ASAR, a Scala-based experimental location-aware voice agent that combines browser geolocation, Overpass map data, LLM tool orchestration and OpenAI/Gemini text-to-speech.

## Cover-letter angle

ASAR demonstrates current hands-on exploration of agentic systems in Scala: coordinating external tools, incorporating geographical context and producing multimodal output while treating location data as an environment-local experimental concern.

## Keywords for tailoring

Scala, LLMs, OpenAI, Google Gemini, agentic systems, tool calling, geolocation, Overpass API, geospatial data, maps, text-to-speech, voice AI, API integration

## Open questions / gaps

- Name any additional open APIs once selected.
- Record architectural decisions, evaluation approach and completed capabilities as the project develops.
- Confirm repository visibility before including a link in application material.

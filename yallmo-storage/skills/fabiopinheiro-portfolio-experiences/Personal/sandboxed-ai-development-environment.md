# Sandboxed AI development environment

## Identity

- **Company:** Personal project and long-running engineering practice
- **Project type:** Reusable, evolving development environment
- **Domain:** Development-platform isolation, remote development and local AI tooling
- **Status:** Private repository; continuously adapted to the needs of current projects
- **Links:** LinkedIn post: https://www.linkedin.com/feed/update/urn:li:activity:7475917385011597313/ ; private repository

## Project context

This is a personal development environment built around isolation and reproducibility. It began as a way to obtain suitable compute resources and avoid restrictive local-machine setup constraints. It later evolved into a way to safely run project dependencies, unfamiliar code and capable LLM agents without giving them unrestricted access to the host machine.

The environment is a reusable foundation rather than a fixed product: Fábio adapts it as projects require different services, databases, local models and development tools.

## My remit and ownership

- Designed and maintains the environment end to end.
- Uses Docker Compose to orchestrate a custom development image, a separate proxy container and any project-specific services.
- Configured the proxy to support SSH, Git and HTTPS connectivity from the isolated environment.
- Adds databases and local LLM services when a project needs them.
- Connects through SSH using a terminal or VS Code Remote.
- Uses a setup script and `tmux` so the work environment can be started quickly and persist through disconnects.
- Uses the environment when running dependencies or projects that should not be executed directly on the host machine.
- Uses it for LLM agents without restricting their capabilities, instead constraining the environment they can affect.

## Evolution and professional reuse

### Personal foundation

- **Initial motivation:** Obtain compute power economically and maintain control over tooling and machine configuration.
- **Current motivation:** Isolate dependencies, unknown code, `npm install` activity and AI-agent actions from the host machine.
- **Result:** A reusable development platform that can be changed or discarded without affecting the primary workstation.

### IOG interview and candidate-project evaluation

- **Company context:** IOG.
- **Use:** Ran and evaluated candidates’ projects while assessing and interviewing prospective colleagues.
- **Value:** Avoided executing unfamiliar candidate code directly on the primary machine while preserving the ability to run and discuss the project.
- **Evidence:** TODO: confirm whether this use can be described externally and identify dates/process context.

## Technologies and practices

Docker, Docker Compose, custom Docker images, proxy containers, SSH, Git, HTTPS, VS Code Remote, terminal-based development, `tmux`, databases, local LLMs, environment isolation, reproducibility and remote development.

## CV-ready guidance

By default, retain this as evidence for cover letters and interviews rather than a standalone general-CV entry. It becomes CV-relevant for AI-platform, developer-experience, DevOps, platform-engineering or secure-development-environment roles.

Potential targeted bullet:

- Designed and continuously evolved a Docker Compose-based isolated development environment for remote development, project services and local LLM agents, using a proxy boundary to limit host-machine exposure to unfamiliar code and dependencies.

## Cover-letter angle

This is evidence of engineering judgement rather than merely tool familiarity: creating a productive and reproducible environment while deliberately limiting the blast radius of dependencies, candidate code and agent actions.

## Keywords for tailoring

Docker, Docker Compose, development environments, remote development, VS Code Remote, SSH, tmux, local LLMs, AI agents, isolation, reproducibility, developer productivity, platform engineering

## Open questions / gaps

- Keep repository details private for security reasons.
- Confirm whether IOG candidate-evaluation use may be mentioned externally.
- Add examples of project-specific environments only where their details are safe to disclose.

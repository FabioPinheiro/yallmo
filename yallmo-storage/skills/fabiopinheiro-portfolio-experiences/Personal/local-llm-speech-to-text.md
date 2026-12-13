# Local speech-to-text experiment

## Identity

- **Company:** Personal project
- **Project type:** One-day technical experiment / local AI workflow
- **Domain:** Local AI tooling and developer productivity
- **Status:** Private personal demo; completed for personal use
- **Links:** LinkedIn post: https://www.linkedin.com/feed/update/urn:li:activity:7463606429220974594/ ; private personal repository

## Project context

Fábio wanted a more useful speech-to-text workflow on macOS than the built-in option. The goal was deliberately small: validate whether a local multimodal model and ordinary operating-system tooling could provide a fast, practical personal transcription workflow without building a full application or preparing training data.

## My remit and ownership

- Designed and built the complete workflow as a personal experiment in approximately 90 minutes.
- Used Docker Model Runner with the `gemma4:E4B` model’s audio capabilities.
- Captured microphone audio with `ffmpeg`.
- Wrote a small shell script to record audio, invoke the local model and receive the transcription.
- Configured a macOS Shortcut as a hotkey.
- Copied the resulting text directly to the clipboard for immediate use in any application.

## Problem, action and outcome

- **Problem:** The built-in macOS speech-to-text experience was not satisfactory for the intended personal workflow.
- **Action:** Combined local model inference, audio capture, shell scripting and an operating-system shortcut.
- **Technical context:** macOS, Docker Model Runner, `gemma4:E4B`, audio input, `ffmpeg`, shell scripting and macOS Shortcuts.
- **Outcome:** Produced a working local transcription demo in a few hours, proving that a lightweight local workflow could be useful without a bespoke application stack.
- **Evidence:** Public LinkedIn write-up; private repository.

## Technologies and practices

Docker Model Runner, `gemma4:E4B`, audio-capable local LLMs, `ffmpeg`, shell scripting, macOS Shortcuts, local AI inference, rapid prototyping.

## CV-ready bullets

Normally omit from a general senior-engineering CV because it is a short personal experiment. Use selectively for AI-tooling roles:

- Built a local macOS speech-to-text workflow using Docker Model Runner, `gemma4:E4B`, `ffmpeg`, shell scripting and macOS Shortcuts, delivering a usable personal demo in approximately 90 minutes.

## Cover-letter angle

Demonstrates practical, fast experimentation with local AI capabilities: assembling existing tools into a usable workflow instead of over-engineering a full application.

## Keywords for tailoring

local AI, LLMs, multimodal models, speech-to-text, Docker Model Runner, gemma4, ffmpeg, shell scripting, macOS, rapid prototyping

## Open questions / gaps

- Preserve the LinkedIn post as public evidence; keep the private repository private.
- Do not claim production deployment, external users or model-training work.

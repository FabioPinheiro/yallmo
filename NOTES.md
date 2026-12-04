# NOTES

First, this is an experimental project. Personally, I recommend using pi.dev; for me, it's the best harness out there, IMO.
pi.dev is a bare-bones harness, and that is also the reason why I like it!

But I want to try to make something better "for me" (not better than the other harnesses out there, just customized to my needs).
I want something that brings me joy again.

## Organic Architecture

Nuance tends to lead to slop
Context with directory structure
Stop agents from writing unsolicited markdown

- We should create a skill.
- TLA+ formal verification


## Arch

Naming things is hard software development because a name forces you to define what something actually is and does—not just how the compiler sees it. It is a design decision!
What about if we start using Unix operative system - related names for the Yallmo architecture?
YALLMO
- systemd (yallmo daemon)
  - systemd-networkd (server)
  - systemd.mount
  - systemd-tmpfiles
  - systemd-logind (session management)
  - systemd/Timers (.timer + .service)
  - systemd/Journal
  - systemd-creds
  - systemd-analyze
  - provider is responsible for the LLM calls dispatcher
- REPL-harness (client)
- web-harness (client)
  - ??? this arch is owned by the AI

## Experiments

- Short context life cycles Restriction
  - Conversation needs to be ethermal.
    - Plan the Job
      - The current architecture
      - Programming reviewing the Job
    - Execute each task of the Job
      - Review each Task
- Hard barriers is generated Notes and Documentation reviewed by human
  - ownership
  - value about the Source of truth (Historical note or rules to follow?)

## Human Review code

- Group review into groups!
  - instead of having the reviews by file
  - Lets have review by Diff changes
  - based on improtance
    - Feature priorities
    - production code vs test code
    - ownership

## Track knowledge

- [x] Track the skills already injected in the context.
- Track each user architecture knowledge/review/question.
- Knowledge maybe be dynamic and change through time.
  - Track user knowledge decrease if the architecture change and its not review by the user.

## Usege & limit dashboard

Create a dashboard on the provider page

## !@#$
- ! - Code execution
- @ - place files ref ? URL?
- # - PR? Sessions?
- $ - Env ? SSH?
- / - commands and skills
How do I escape?
Past should automatically escape
what about 
 - URLs; 
 - SSH target destinations;
 - Yalmo: 
   - sessions
   - plans/Tasks

## AI flow Design patterns
- /btw
- steer message
- fork (pi-tree)
- compact

# Layout — minimal chat

**Status: draft for review.** Describes the current chat layout, not a finished CV design. User requirements and developer-selected details are separated below; implementation does not imply visual approval.

## User requirements

- Minimal UI focused on sending and receiving messages.
- One column, horizontally centered.
- Use one-third of the screen width on desktop.
- Show conversation history above the message input.
- Keep sent and received messages visible like a chat.

## Layout sketch

```text
                  ┌──────────────────────────────────┐
                  │ Fábio Pinheiro                   │
                  │ Chat with Echo                   │
                  ├──────────────────────────────────┤
                  │                                  │
                  │                      You         │
                  │                      Hello       │
                  │                                  │
                  │ Echo                             │
                  │ ECHO: Hello                      │
                  │                                  │
                  │        Scrollable history        │
                  ├──────────────────────────────────┤
                  │ Message                          │
                  │ [Type a message…       ] [Send]  │
                  │ Status or error                  │
                  └──────────────────────────────────┘

                   Centered · ⅓ of desktop width
```

The outline illustrates the content regions, not an outer card or a border around the entire chat.

## Current developer-selected details

- White background, system font, generous empty space around the column.
- Small heading and subtitle; no navigation, sidebar or decorative content.
- Conversation area: 55% of viewport height, minimum 12rem, vertically scrollable.
- Subtle horizontal borders separate the history from the surrounding content.
- Sent messages: right-aligned, pale blue bubbles, labeled **You**.
- Received messages: left-aligned, light gray bubbles, labeled **Echo**.
- Bubbles fit their content, up to 90% of the column width.
- Preserve message line breaks; wrap long text without horizontal scrolling.
- Visible **Message** label above a single-line input and **Send** button.
- Input fills the available row width; Send sits beside it.
- Status and actionable errors appear below the input row.

## Responsive layout

- Wide screens: column width is one-third of the viewport, centered horizontally.
- Below 60rem: widen the column for readability, up to 32rem, with at least 1rem side gutters.
- Keep the same top-to-bottom order on mobile: heading, history, composer, status.

## Interaction and accessibility

- Empty history: **Your conversation will appear here.**
- Submit with **Send** or native **Enter** behavior.
- Add each sent message immediately; append the actual reply when it arrives.
- Scroll new messages into view without moving keyboard focus.
- While waiting, disable Send but allow typing the next draft.
- Keep previous messages and the next draft when a request fails.
- Ignore blank submissions and explain that a message is needed.
- History lasts for the current page; reload clears it without sending a greeting.
- Use visible sender names, not color alone, to distinguish messages.
- Keep visible keyboard focus indicators and clearly labeled controls.
- Announce new messages and status updates politely to assistive technology.
- Display message content as plain text, never executable HTML.

## Not included

- Saved conversations, session switching or a history sidebar.
- Markdown rendering, attachments, avatars or timestamps.
- CV sections, contact links or a downloadable CV.
- Final branding, dark mode or an approved visual theme.

## Review checklist

- Does one-third width feel right on a desktop screen?
- Is the conversation area tall enough while keeping the input easy to reach?
- Are sent and received messages clearly distinguishable?
- Is the wider mobile layout comfortable to read and use?

See [architecture](architecture.md) for transport and lifecycle behavior, and [preview and validation](preview-and-validation.md) for checks and the running preview. Visual acceptance remains pending user review.

import test from "node:test";
import assert from "node:assert/strict";
import { prepareMermaid } from "./mermaid-policy.js";
import { mermaidConfig } from "./mermaid-theme.js";

test("line breaks and standalone hex-only class definitions are canonicalized", () => {
  const source = 'flowchart TB\n View["SkillsView<br />Explicit refresh"]\n classDef change fill:#fff3cd,stroke:#9a6700,color:#222;\n class View, Model change;';
  assert.equal(prepareMermaid(source), 'flowchart TB\n View["SkillsView<br/>Explicit refresh"]\nclassDef change fill:#fff3cd,stroke:#9a6700,color:#222\nclass View,Model change');
  for (const br of ['<br>', '<BR/>', '<br />']) assert.match(prepareMermaid(`flowchart LR\n A["a${br}b"]`), /a<br\/>b/);
});

test("unsafe HTML and non-allowlisted styling are rejected, not stripped", () => {
  for (const input of [
    'A["<br onmouseover=alert(1)>x"]', 'A["<img src=https://tracker.test>"]',
    'A["<svg/onload=alert(1)>"]', 'A["<!-- comment -->"]',
    'classDef a fill:red', 'classDef a fill:#12345', 'classDef a fill:#fff!important',
    'classDef a fill:#fff;stroke:url(https://tracker.test)',
    'classDef a fill:url(#local)', 'classDef a font-family:evil',
    'classDef a fill:#fff,background:#fff', 'classDef a fill:#fff}body{color:red',
    'classDef a fill:#fff; A-->B', 'classDef a,b fill:#fff',
    'style A fill:#fff', 'linkStyle 0 stroke:#fff', 'class A evil;click A "https://evil.test"',
    'class A bad-name', 'class A a,b', 'classDef a fill:#fff\\75rl',
    '%%{init: {"securityLevel":"loose"}}%%', 'A@{img: "https://tracker.test"}',
  ]) assert.throws(() => prepareMermaid(`flowchart LR\n ${input}`), input);
});

test("source configuration/size limits and ordinary diagram grammar are preserved", () => {
  assert.throws(() => prepareMermaid('---\nconfig:\n---\nflowchart LR'));
  assert.throws(() => prepareMermaid('x'.repeat(50001)));
  assert.throws(() => prepareMermaid(null));
  const source = 'classDiagram\n class User {\n +String name\n }';
  assert.equal(prepareMermaid(source), source);
});

test("sandbox configuration cannot enable HTML, resources or source overrides", () => {
  const config = mermaidConfig({ '--text': 'url(https://evil.test)', securityLevel: 'loose', '--accent': '#abc' });
  assert.equal(config.securityLevel, 'strict');
  assert.equal(config.htmlLabels, false);
  assert.equal(config.flowchart.htmlLabels, false);
  assert.equal(config.maxEdges, 500);
  assert.equal(config.themeVariables.primaryTextColor, '#e2e8f0');
  assert.equal(config.themeVariables.primaryBorderColor, '#abc');
});

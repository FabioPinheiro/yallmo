import test from "node:test";
import assert from "node:assert/strict";
import { prepareMermaid } from "./mermaid-policy.js";
import { mermaidConfig } from "./mermaid-theme.js";

test("line breaks and standalone hex-only class definitions are canonicalized", () => {
  const source = 'flowchart TB\n View["SkillsView<br />Explicit refresh"]\n classDef change fill:#fff3cd,stroke:#9a6700,color:#222;\n class View, Model change;';
  assert.equal(prepareMermaid(source), 'flowchart TB\n View["SkillsView<br/>Explicit refresh"]\nclassDef change fill:#fff3cd,stroke:#9a6700,color:#222\nclass View,Model change');
  for (const br of ['<br>', '<BR/>', '<br />']) assert.match(prepareMermaid(`flowchart LR\n A["a${br}b"]`), /a<br\/>b/);
});

test("standalone styling shares a canonical, bounded declaration grammar", () => {
  for (const target of ['style A', 'classDef main', 'linkStyle 0', 'linkStyle default']) {
    const source = `flowchart LR\n A-->B\n ${target} FILL: #abc, stroke:#228B22, color:#fff, stroke-width:2.5px, opacity:.8;`;
    const prepared = prepareMermaid(source);
    assert.equal(prepared, `flowchart LR\n A-->B\n${target} fill:#abc,stroke:#228B22,color:#fff,stroke-width:2.5px,opacity:.8`);
    assert.equal(prepareMermaid(prepared), prepared); // The sandbox validates again.
  }
  assert.equal(prepareMermaid('linkStyle 0, 1,499 stroke-width:0,opacity:0'), 'linkStyle 0,1,499 stroke-width:0,opacity:0');
  for (const width of ['.5px', '1', '2.25', '10', '10.00px']) {
    const style = `style A stroke-width:${width},opacity:1`;
    assert.equal(prepareMermaid(style), style);
  }
});

test("all styling statements reject the whole diagram for a single invalid declaration", () => {
  for (const target of ['style A', 'classDef main', 'linkStyle 0', 'linkStyle default']) {
    for (const declaration of [
      'stroke-width:-1', 'stroke-width:11', 'stroke-width:10.0000000000000001px', 'stroke-width:2em',
      'stroke-width:1e1', 'stroke-width:calc(1px)', 'opacity:1.0000000000000001', 'opacity:-.2',
      'opacity:2', 'opacity:50%', 'opacity:1px', 'opacity:NaN', 'opacity:var(--x)',
      'fill:url(https://tracker.test)', 'color:red', 'stroke:#ffff', 'position:fixed',
      'color:#fff!important', 'color:#fff; A-->B', 'color:#fff;;', '',
    ]) {
      const input = `flowchart LR\n A-->B\n ${target} fill:#fff,${declaration}`;
      assert.throws(() => prepareMermaid(input), input);
    }
  }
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
    'style A.foo fill:#fff', 'A-->B;style A fill:#fff', 'style A', 'style A fill:#fff; style B fill:#fff',
    'linkStyle -1 stroke:#fff', 'linkStyle 0.1 stroke:#fff', 'linkStyle 0,500 stroke:#fff',
    'linkStyle default,0 stroke:#fff', 'linkStyle 0,,1 stroke:#fff', 'linkStyle A stroke:#fff',
    'class A evil;click A "https://evil.test"',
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

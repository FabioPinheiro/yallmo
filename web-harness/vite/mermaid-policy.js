// A deliberately small formatting grammar, not a general HTML/CSS sanitizer.
export const MAX_SOURCE = 50000;
export const MAX_EDGES = 500;
export const MAX_SVG = 5_000_000;
export const hexColor = value => typeof value === "string" && /^#(?:[\da-f]{3}|[\da-f]{6})$/i.test(value);
const identifier = "[A-Za-z_][A-Za-z0-9_]*";
const nodeStyle = new RegExp(`^(classDef|style)[ \\t]+(${identifier})[ \\t]+(.+?);?$`);
const linkStyle = /^linkStyle[ \t]+(default|\d+(?:[ \t]*,[ \t]*\d+)*)[ \t]+(.+?);?$/;
const assignment = new RegExp(`^class[ \\t]+(${identifier}(?:[ \\t]*,[ \\t]*${identifier})*)[ \\t]+(${identifier});?$`);

// Rebuild each declaration from allowlisted tokens. Check decimal bounds as
// text so a value just above the limit cannot round down to it.
function prepareDeclarations(text) {
  return text.split(",").map(declaration => {
    const match = /^(fill|stroke|color|stroke-width|opacity)[ \t]*:[ \t]*(\S+)$/i.exec(declaration.trim());
    if (!match) throw new Error("Unsupported diagram declaration");
    const property = match[1].toLowerCase();
    const value = match[2];
    if (property === "stroke-width") {
      if (!/^(?:\d|\d?\.\d+|10(?:\.0+)?)(?:px)?$/i.test(value)) throw new Error("Invalid stroke width");
    } else if (property === "opacity") {
      if (!/^(?:0|0?\.\d+|1(?:\.0+)?)$/.test(value)) throw new Error("Invalid opacity");
    } else if (!hexColor(value)) throw new Error("Invalid hex color");
    return `${property}:${value}`;
  }).join(",");
}

function prepareLinkTarget(target) {
  if (target === "default") return target;
  return target.split(",").map(index => {
    // Mermaid checks that each referenced edge exists during parsing.
    const number = Number(index);
    if (number >= MAX_EDGES) throw new Error("Invalid edge index");
    return number;
  }).join(",");
}

export function prepareMermaid(source) {
  if (typeof source !== "string" || source.length > MAX_SOURCE || /^\s*---/.test(source)
    || /%%\s*\{|\\|\b(?:img|icon)["']?\s*:/i.test(source)) {
    throw new Error("Unsupported diagram configuration, resources or size");
  }
  const normalized = source.replace(/<br[ \t]*\/?[ \t]*>/gi, "<br/>").replace(/\r\n?/g, "\n");
  if (/<[a-z!\/]/i.test(normalized.replaceAll("<br/>", ""))) {
    throw new Error("Only attribute-free line breaks are supported");
  }
  return normalized.split("\n").map(line => {
    const text = line.trim();
    const node = nodeStyle.exec(text);
    if (node) return `${node[1]} ${node[2]} ${prepareDeclarations(node[3])}`;
    const link = linkStyle.exec(text);
    if (link) return `linkStyle ${prepareLinkTarget(link[1])} ${prepareDeclarations(link[2])}`;
    if (/\b(?:classDef|linkStyle|style)\b/i.test(line)) throw new Error("Unsupported diagram styling");
    // Flowchart assignments are standalone, validated statements. Other diagram
    // grammars (e.g. classDiagram) retain their own ordinary `class` syntax.
    if (/^\s*(?:flowchart|graph)\b/.test(normalized) && /^class\b/.test(text)) {
      const classes = assignment.exec(text);
      if (!classes) throw new Error("Unsupported class assignment");
      return `class ${classes[1].replace(/[ \t]/g, "")} ${classes[2]}`;
    }
    return line;
  }).join("\n");
}

// DOMPurify removes active markup, not arbitrary CSS resource references.
// This check runs only on its detached SVG fragment, before document serialization.
export function validateSvgResources(root) {
  for (const element of [root, ...root.querySelectorAll("*")]) {
    for (const attribute of element.attributes) {
      if (/^(?:href|xlink:href)$/i.test(attribute.name) && !/^#[A-Za-z0-9_.:-]+$/.test(attribute.value)) {
        throw new Error("External SVG reference");
      }
    }
    const css = (element.localName === "style" ? element.textContent : "") + "\n" + (element.getAttribute("style") || "");
    // Mermaid emits its built-in edge animation keyframes even on static graphs.
    if (/\\|@/.test(css.replace(/@keyframes\b/gi, ""))) throw new Error("Unsupported SVG CSS");
    if (/\b(?:image-set|src|paint|element)\s*\(/i.test(css)) throw new Error("Unsupported SVG CSS function");
    const references = css + "\n" + [...element.attributes].map(attribute => attribute.value).join("\n");
    for (const match of references.matchAll(/url\s*\(([^)]*)\)/gi)) {
      const target = match[1].trim().replace(/^(["'])(.*)\1$/, "$2");
      if (!/^#[A-Za-z0-9_.:-]+$/.test(target)) throw new Error("External SVG CSS reference");
    }
  }
}

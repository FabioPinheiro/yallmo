// A deliberately small formatting grammar, not a general HTML/CSS sanitizer.
export const MAX_SOURCE = 50000;
export const MAX_SVG = 5_000_000;
export const hexColor = value => typeof value === "string" && /^#(?:[\da-f]{3}|[\da-f]{6})$/i.test(value);
const identifier = "[A-Za-z_][A-Za-z0-9_]*";
const definition = new RegExp(`^classDef[ \\t]+(${identifier})[ \\t]+(.+?);?$`);
const assignment = new RegExp(`^class[ \\t]+(${identifier}(?:[ \\t]*,[ \\t]*${identifier})*)[ \\t]+(${identifier});?$`);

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
    const match = definition.exec(text);
    if (match) {
      const declarations = match[2].replace(/;$/, "").split(",").map(declaration => {
        const property = /^(fill|stroke|color)[ \t]*:[ \t]*(#[\da-f]+)$/i.exec(declaration.trim());
        if (!property || !hexColor(property[2])) throw new Error("Only hex fill, stroke and color are supported");
        return `${property[1].toLowerCase()}:${property[2]}`;
      });
      return `classDef ${match[1]} ${declarations.join(",")}`;
    }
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

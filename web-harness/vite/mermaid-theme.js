import { hexColor, MAX_EDGES } from "./mermaid-policy.js";

export function mermaidConfig(palette) {
  // Isolated SVG documents cannot inherit the app's CSS variables. Resolve the
  // shared palette before rendering rather than exposing the app DOM.
  const color = (name, fallback) => hexColor(palette?.[name]) ? palette[name] : fallback;
  const background = color("--background", "#10151d");
  const surface = color("--surface", "#1b2431");
  const selected = color("--surface-selected", "#243d5e");
  const text = color("--text", "#e2e8f0");
  const accent = color("--accent", "#78b3ff");
  const border = color("--control-border", "#61738c");
  return {
    startOnLoad: false,
    securityLevel: "strict",
    suppressErrorRendering: true,
    htmlLabels: false,
    flowchart: { htmlLabels: false },
    maxTextSize: 50000,
    maxEdges: MAX_EDGES,
    theme: "base",
    themeVariables: {
      darkMode: true,
      background,
      fontFamily: "system-ui, -apple-system, BlinkMacSystemFont, Segoe UI, sans-serif",
      fontSize: "14px",
      primaryColor: selected,
      primaryTextColor: text,
      primaryBorderColor: accent,
      secondaryColor: color("--surface-hover", "#263345"),
      secondaryTextColor: text,
      secondaryBorderColor: border,
      tertiaryColor: color("--surface-info", "#182b42"),
      tertiaryTextColor: text,
      tertiaryBorderColor: border,
      mainBkg: selected,
      textColor: text,
      lineColor: color("--text-muted", "#a3b1c4"),
      edgeLabelBackground: background,
      clusterBkg: surface,
      clusterBorder: border,
      titleColor: text,
      actorBkg: selected,
      actorBorder: accent,
      actorTextColor: text,
      actorLineColor: border,
      signalColor: text,
      signalTextColor: text,
      labelBoxBkgColor: surface,
      labelBoxBorderColor: border,
      labelTextColor: text,
      noteBkgColor: surface,
      noteBorderColor: border,
      noteTextColor: text,
      activationBkgColor: selected,
      activationBorderColor: accent
    }
  };
}

export function readPalette(window) {
  const css = window.getComputedStyle(window.document.documentElement);
  return Object.fromEntries(["--background", "--surface", "--surface-selected", "--text", "--accent", "--control-border", "--surface-hover", "--surface-info", "--text-muted"].map(name => [name, css.getPropertyValue(name).trim()]));
}

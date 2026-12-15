import cytoscape from "cytoscape";
import { ConversationGraphModel, messageKey, sessionKey } from "./conversation-graph-model.js";
import { element } from "./conversation-graph-dom.js";
import { GraphFilter, GraphSearch } from "./conversation-graph-search.js";
import { GraphSidebar } from "./conversation-graph-sidebar.js";

// Only patches changed elements. Never rerun layout/fit on ordinary snapshot refreshes.
export function patchGraph(cy, snapshot) {
  const desired = new Map([...snapshot.nodes, ...snapshot.edges]);
  cy.batch(() => {
    cy.elements().forEach(item => { if (!desired.has(item.id())) item.remove(); });
    for (const [id, data] of desired) {
      const current = cy.getElementById(id);
      const position = snapshot.positions.get(id);
      if (current.empty()) cy.add({ group: position ? "nodes" : "edges", data, ...(position ? { position } : {}) });
      else {
        // Cytoscape treats edge endpoints as immutable data; session pointers need move().
        if (data.source && (current.data("source") !== data.source || current.data("target") !== data.target)) {
          current.move({ source: data.source, target: data.target });
        }
        if (JSON.stringify(current.data()) !== JSON.stringify(data)) current.data(data);
        if (position && (current.position("x") !== position.x || current.position("y") !== position.y)) current.position(position);
      }
    }
  });
}

// View-only: hidden inventory remains mounted and keeps its globally allocated coordinates.
export function applyGraphVisibility(cy, visible) {
  cy.batch(() => {
    cy.nodes().forEach(node => node.toggleClass("filtered", !visible.has(node.id())));
    cy.edges().forEach(edge => edge.toggleClass("filtered", !visible.has(edge.source().id()) || !visible.has(edge.target().id())));
  });
}

// Explicit navigation is queued once; snapshot reconciliation must never repeatedly change the viewport.
export class GraphSessionNavigation {
  constructor(available, navigate, selected = () => {}) {
    this.available = available;
    this.navigate = navigate;
    this.selectionChanged = selected;
    this.selected = null;
    this.pending = null;
  }

  select(id) {
    this.pending = null;
    if (this.selected !== id) {
      this.selected = id;
      this.selectionChanged(id ?? undefined);
    }
  }

  request(id) {
    this.select(id);
    this.pending = id;
    this.reconcile();
  }

  reconcile() {
    if (this.pending !== null && this.available(this.pending)) {
      const id = this.pending;
      this.pending = null;
      this.navigate(id);
    } else if (this.pending === null && this.selected !== null && !this.available(this.selected)) this.select(null);
  }
}

function graphStyle(window, host) {
  const css = window.getComputedStyle(host);
  const color = (name, fallback) => css.getPropertyValue(name).trim() || fallback;
  return [
    { selector: "node", style: { label: "data(label)", "font-size": 11, color: color("--text", "#e2e8f0"),
      "text-valign": "bottom", "text-margin-y": 8, "background-color": color("--text-muted", "#a3b1c4"),
      "text-max-width": 160, "text-wrap": "ellipsis", width: 24, height: 24, "border-width": 2, "border-color": color("--border", "#344256") } },
    { selector: 'node[kind = "session"]', style: { shape: "round-rectangle", width: 46, height: 30, "background-color": "#c4a7ff" } },
    { selector: 'node[role = "user"]', style: { "background-color": "#78b3ff" } },
    { selector: 'node[role = "assistant"]', style: { "background-color": "#7ed9ae" } },
    { selector: 'node[role = "tool_call"], node[role = "tool_result"]', style: { shape: "diamond", "background-color": "#f3cb80" } },
    { selector: 'node[kind = "missing"]', style: { shape: "hexagon", "background-opacity": 0, "border-style": "dashed", "border-color": "#ffb4c0" } },
    { selector: "edge", style: { width: 1.5, "curve-style": "bezier", "target-arrow-shape": "triangle",
      "line-color": color("--control-border", "#61738c"), "target-arrow-color": color("--control-border", "#61738c") } },
    { selector: 'edge[kind = "ancestry"]', style: { "curve-style": "segments", "segment-weights": "data(segmentWeights)", "segment-distances": "data(segmentDistances)", "edge-distances": "node-position" } },
    { selector: ".filtered", style: { display: "none" } },
    // A session marker is an association with its head, not an upward parent-child arrow.
    { selector: 'edge[kind = "head"]', style: { "line-style": "dashed", "line-color": "#c4a7ff", "target-arrow-shape": "none" } },
    { selector: "edge[?layoutWarning]", style: { "line-style": "dotted" } },
    { selector: "edge[?anomaly]", style: { "line-color": "#ffb4c0", "target-arrow-color": "#ffb4c0" } },
    { selector: "node.history", style: { "border-color": "#f0a8c7", "border-width": 4 } },
    { selector: "edge.history", style: { "line-color": "#f0a8c7", "target-arrow-color": "#f0a8c7", width: 4 } },
    { selector: ":selected", style: { "border-color": color("--accent", "#78b3ff"), "border-width": 5 } }
  ];
}

export function createConversationGraph(host, inspect, selected = () => {}, liveChanged = () => {}, messageSelected = () => {}, inspectSession = null, mountReply = () => () => {}, controlsHost = null, searchSelected = () => {}) {
  const document = host.ownerDocument, window = document.defaultView;
  const model = new ConversationGraphModel();
  const root = element(document, "div", "conversation-graph");
  const stage = element(document, "div", "graph-stage");
  const viewport = element(document, "div", "graph-viewport");
  const canvas = element(document, "div", "graph-canvas");
  canvas.setAttribute("aria-hidden", "true");
  viewport.append(canvas);
  stage.append(viewport);
  const empty = element(document, "p", "graph-empty muted");
  empty.setAttribute("role", "status");
  empty.hidden = true;
  const search = new GraphSearch(document, query => model.search(query), id => {
    navigateMessageNode(id);
    searchSelected();
  }, liveChanged);
  if (controlsHost) controlsHost.append(search.root);
  else root.append(search.root);
  root.append(empty, stage);
  host.append(root);
  const cy = cytoscape({ container: canvas, elements: [], layout: { name: "preset" }, style: graphStyle(window, host),
    minZoom: .08, maxZoom: 3, wheelSensitivity: .2, autoungrabify: true });
  let destroyed = false, fitted = false, focusAnchor = null;
  let ownAuthors = [];
  const sidebar = new GraphSidebar(stage, (node, body) => {
    if (node.kind === "message") return inspect(node.rawId, body);
    if (node.kind === "session" && inspectSession) return inspectSession(node.rawId, body);
    body.append(element(document, "h3", "", node.kind === "session" ? "Session unavailable" : "Missing referenced message"),
      element(document, "code", "", node.rawId));
    return () => {};
  }, () => search.input.focus(), mountReply, node => {
    if (node.kind === "session") highlight(node.rawId);
    else {
      cy.resize();
      cy.center(cy.getElementById(node.id));
    }
  });
  const filter = new GraphFilter(document, () => applyVisibility());
  const reorganize = element(document, "button", "graph-reorganize", "Reorganize");
  reorganize.type = "button";
  reorganize.title = "Arrange roots and sibling branches oldest to newest without changing saved messages or session heads";
  reorganize.disabled = true;
  search.root.insertBefore(filter.root, search.root.lastChild);
  search.root.insertBefore(reorganize, search.root.lastChild);
  const applyVisibility = () => {
    const visible = model.visible(filter.select.value, focusAnchor, filter.selectedAuthors(ownAuthors));
    applyGraphVisibility(cy, visible);
    empty.hidden = visible.size > 0;
    empty.textContent = visible.size ? "" : !model.nodes.size ? "No stored messages or sessions."
      : "No conversations match the current filters.";
    if (sidebar.node && !visible.has(sidebar.node.id)) {
      sidebar.clear();
      messageSelected(undefined);
    }
  };
  const highlight = (id, focus = true) => {
    const path = model.history(id);
    cy.elements().removeClass("history");
    cy.nodes().forEach(node => { if (path.has(node.id()) || node.id() === sessionKey(id)) node.addClass("history"); });
    cy.edges().forEach(edge => {
      if (path.has(edge.target().id()) && (path.has(edge.source().id()) || edge.source().id() === sessionKey(id))) edge.addClass("history");
    });
    if (focus) {
      cy.resize(); // Read the canvas dimensions after the sidebar has taken its own layout space.
      cy.fit(cy.elements(".history").not(".filtered"), 60);
    }
  };
  const open = id => {
    const node = model.nodes.get(id);
    if (!node) return;
    focusAnchor = id;
    if (node.kind !== "session") sessionNavigation.select(null);
    applyVisibility();
    // A session reply advances that session through Chat; only explicit messages start unnamed branches.
    messageSelected(node.kind === "message" ? node.rawId : undefined);
    cy.elements().unselect();
    cy.getElementById(id).select();
    if (node.kind === "session") {
      sessionNavigation.select(node.rawId);
      highlight(node.rawId, false);
    }
    sidebar.open(node);
    cy.resize();
  };
  const sessionNavigation = new GraphSessionNavigation(
    id => model.sessions.has(id),
    id => { open(sessionKey(id)); highlight(id); },
    selected
  );
  const navigateMessageNode = id => {
    if (destroyed || !model.nodes.has(id)) return;
    open(id);
    cy.center(cy.getElementById(id));
  };
  cy.on("tap", "node", event => open(event.target.id()));
  cy.on("tap", event => {
    if (event.target === cy) {
      sidebar.clear();
      messageSelected(undefined);
      sessionNavigation.select(null);
      cy.elements().unselect();
    }
  });
  const resize = new window.ResizeObserver(() => cy.resize());
  resize.observe(viewport);
  const theme = new window.MutationObserver(() => cy.style(graphStyle(window, host)));
  theme.observe(document.documentElement, { attributes: true, attributeFilter: ["class", "style", "data-theme"] });
  const render = snapshot => {
    patchGraph(cy, snapshot);
    filter.updateAuthors([...ownAuthors, ...[...model.messages.values()].map(message => message.author)]);
    applyVisibility();
    if (sessionNavigation.selected !== null) highlight(sessionNavigation.selected, false);
    else cy.elements().removeClass("history");
    search.update();
    if (sidebar.node) {
      const node = model.nodes.get(sidebar.node.id);
      if (node) sidebar.update(node);
      else { sidebar.clear(); messageSelected(undefined); }
    }
    reorganize.disabled = snapshot.nodes.size === 0;
    if (!fitted && snapshot.nodes.size) { cy.resize(); cy.fit(undefined, 60); fitted = true; }
    sessionNavigation.reconcile();
  };
  const update = (messages, sessions, replace = false) => {
    if (destroyed) return;
    render(replace ? model.replaceInventory(messages, sessions) : model.reconcile(messages, sessions));
  };
  reorganize.addEventListener("click", () => {
    if (destroyed) return;
    render(model.reorganize());
    cy.resize();
    cy.fit(cy.elements().not(".filtered"), 60);
  });
  return {
    update: (messages, sessions) => update(messages, sessions, true),
    setOwnAuthors(authors) {
      if (destroyed) return;
      ownAuthors = [...authors];
      filter.updateAuthors([...ownAuthors, ...[...model.messages.values()].map(message => message.author)]);
      applyVisibility();
    },
    appendMessages(messages, head) {
      update(messages, [...model.sessions.values()]);
      const id = messageKey(head);
      if (!destroyed && head && model.nodes.get(id)?.kind === "message") {
        navigateMessageNode(id);
      }
    },
    navigateMessage(id) { navigateMessageNode(messageKey(id)); },
    navigateSession(id) {
      if (!destroyed) {
        cy.elements().removeClass("history").unselect();
        sessionNavigation.request(id);
      }
    },
    destroy() {
      if (destroyed) return;
      destroyed = true;
      sessionNavigation.select(null);
      resize.disconnect();
      theme.disconnect();
      sidebar.destroy();
      cy.destroy();
      search.root.remove();
      root.remove();
    }
  };
}

import { element } from "./conversation-graph-dom.js";
import { sessionDisplayName } from "./conversation-graph-model.js";

// Query-only results: no permanent node inventory or pagination UI.
export class GraphSearch {
  constructor(document, find, open, liveChanged) {
    this.find = find;
    this.open = open;
    this.root = element(document, "div", "conversation-header graph-toolbar");
    const field = element(document, "div", "graph-search");
    this.input = element(document, "input");
    this.input.type = "search";
    this.input.placeholder = "ID, role, author or title (metadata only)";
    this.input.setAttribute("aria-label", "Search graph metadata (not message content)");
    this.results = element(document, "ul", "graph-search-results");
    this.results.setAttribute("aria-label", "Graph search results");
    this.results.hidden = true;
    const live = element(document, "label", "graph-live", "Live");
    this.live = element(document, "input");
    this.live.type = "checkbox";
    this.live.checked = true;
    this.live.addEventListener("change", () => liveChanged(this.live.checked));
    live.prepend(this.live);
    field.append(this.input, this.results);
    this.root.append(field, live);
    this.input.addEventListener("input", () => this.update());
  }

  update() {
    const query = this.input.value.trim();
    const matches = query ? this.find(query) : [];
    const shown = matches.slice(0, 30);
    const labels = shown.map(node => {
      if (node.kind !== "session") return `${node.kind === "message" ? node.role : node.kind}: ${node.rawId}`;
      const title = sessionDisplayName(node);
      return `session: ${title}${title === node.rawId ? "" : ` (${node.rawId})`}`;
    });
    const signature = JSON.stringify([query, matches.length, shown.map(node => node.id), labels]);
    if (signature === this.signature) return;
    this.signature = signature;
    this.results.hidden = !query;
    this.results.replaceChildren();
    if (!query) return;
    shown.forEach((node, index) => {
      const row = element(this.input.ownerDocument, "li");
      const action = element(this.input.ownerDocument, "button", "", labels[index]);
      action.type = "button";
      action.title = node.rawId;
      action.addEventListener("click", () => {
        this.input.value = "";
        this.update();
        this.open(node.id);
      });
      row.append(action);
      this.results.append(row);
    });
    if (!matches.length || matches.length > shown.length) {
      this.results.append(element(this.input.ownerDocument, "li", "muted",
        matches.length ? `Showing 30 of ${matches.length}; refine your search.` : "No matches."));
    }
  }
}

// Native, locally retained view preference; it never narrows inventory requests.
export class GraphFilter {
  constructor(document, change) {
    this.root = element(document, "div", "graph-filters");
    const branches = element(document, "label", "graph-filter");
    branches.append(element(document, "span", "", "Branches"));
    this.select = element(document, "select");
    for (const [value, label] of [["all", "All"], ["current", "Current"], ["siblings", "Current + fork"]]) {
      const option = element(document, "option", "", label);
      option.value = value;
      this.select.append(option);
    }
    this.select.value = "siblings";
    this.select.addEventListener("change", change);
    branches.append(this.select);
    const author = element(document, "label", "graph-filter graph-author-filter");
    author.append(element(document, "span", "", "Author"));
    author.title = "Show conversations involving this author; ME includes the logged-in user's actors";
    this.author = element(document, "select");
    this.author.name = "author";
    this.author.addEventListener("change", change);
    author.append(this.author);
    this.root.append(branches, author);
    this.updateAuthors([]);
  }

  updateAuthors(authors) {
    const selected = this.author.value || "all";
    const ids = new Set(authors.filter(id => typeof id === "string" && id.length));
    // Keep an explicit selection even if its last optimistic message disappears; never silently broaden to ALL.
    if (selected.startsWith("author:")) ids.add(selected.slice(7));
    const sorted = [...ids].sort((a, b) => a.localeCompare(b));
    const signature = JSON.stringify(sorted);
    if (signature === this.authorSignature) return;
    this.authorSignature = signature;
    const options = [["all", "ALL"], ["me", "ME"], ...sorted.map(id => [`author:${id}`, id])];
    this.author.replaceChildren(...options.map(([value, label]) => {
      const option = element(this.author.ownerDocument, "option", "", label);
      option.value = value;
      return option;
    }));
    this.author.value = selected;
  }

  selectedAuthors(ownAuthors) {
    const value = this.author.value;
    return value === "all" ? null : value === "me" ? new Set(ownAuthors) : new Set([value.slice(7)]);
  }
}

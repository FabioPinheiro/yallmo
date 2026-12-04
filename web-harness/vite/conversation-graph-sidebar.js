import { element } from "./conversation-graph-dom.js";

// A docked panel sharing a layout stage with the canvas, never covering the graph viewport.
export class GraphSidebar {
  constructor(stage, inspect, returnFocus, mountReply = () => () => {}, focusNode = () => {}) {
    this.document = stage.ownerDocument;
    this.stage = stage;
    this.width = 560;
    this.drag = null;
    this.inspect = inspect;
    this.returnFocus = returnFocus;
    this.node = null;
    this.isOpen = false;
    this.dispose = () => {};
    this.panel = element(this.document, "section", "graph-message-sidebar");
    this.panel.id = `graph-message-info-${GraphSidebar.nextId++}`;
    this.panel.setAttribute("aria-label", "Information");
    this.panel.setAttribute("aria-hidden", "true");
    this.panel.inert = true;
    const header = element(this.document, "header", "graph-info-heading");
    this.focusButton = element(this.document, "button", "", "Focus");
    this.focusButton.type = "button";
    this.focusButton.disabled = true;
    this.focusButton.addEventListener("click", () => { if (this.node) focusNode(this.node); });
    const actions = element(this.document, "div", "graph-info-actions");
    actions.append(this.focusButton);
    this.heading = element(this.document, "h2", "", "Information");
    header.append(this.heading, actions);
    this.body = element(this.document, "div", "graph-info-body");
    this.handle = element(this.document, "div", "graph-info-resize");
    this.handle.tabIndex = 0;
    this.handle.setAttribute("role", "separator");
    this.handle.setAttribute("aria-label", "Resize information panel");
    this.handle.setAttribute("aria-orientation", "vertical");
    this.handle.setAttribute("aria-controls", this.panel.id);
    this.handle.setAttribute("aria-description", "Drag or use Left and Right arrows to resize. Home selects the minimum width; End selects the maximum.");
    this.handle.title = "Drag to resize · Left/Right arrows when focused";
    this.reply = element(this.document, "div", "graph-sidebar-reply");
    this.panel.append(this.handle, header, this.body, this.reply);
    stage.append(this.panel);
    this.disposeReply = mountReply(this.reply);
    this.syncSize();
    const ResizeObserver = this.document.defaultView.ResizeObserver;
    if (typeof ResizeObserver === "function") {
      this.resizeObserver = new ResizeObserver(() => this.syncSize());
      this.resizeObserver.observe(stage);
    }
    this.handle.addEventListener("pointerdown", event => {
      if (event.button !== 0 || this.drag) return;
      event.preventDefault();
      this.drag = { id: event.pointerId, x: event.clientX, width: this.currentWidth };
      this.handle.setPointerCapture(event.pointerId);
      this.handle.focus({ preventScroll: true });
      this.panel.classList.add("is-resizing");
    });
    this.handle.addEventListener("pointermove", event => {
      if (!this.drag || this.drag.id !== event.pointerId) return;
      this.resizeTo(this.drag.width + this.drag.x - event.clientX);
    });
    const endDrag = event => {
      if (this.drag && this.drag.id === event.pointerId) this.endResize();
    };
    this.handle.addEventListener("pointerup", endDrag);
    this.handle.addEventListener("pointercancel", endDrag);
    this.handle.addEventListener("lostpointercapture", endDrag);
    this.handle.addEventListener("keydown", event => {
      const step = event.shiftKey ? 80 : 24;
      const widths = { ArrowLeft: this.currentWidth + step, ArrowRight: this.currentWidth - step, Home: this.minWidth, End: this.maxWidth };
      if (!(event.key in widths)) return;
      event.preventDefault();
      this.resizeTo(widths[event.key]);
    });
    this.onKey = event => {
      if (event.key === "Escape" && this.isOpen) {
        event.preventDefault();
        this.close(true);
      }
    };
    this.panel.addEventListener("keydown", this.onKey);
  }

  static nextId = 0;

  syncSize() {
    const available = this.stage.clientWidth || this.width;
    const stacked = available <= 700;
    this.stage.classList.toggle("is-stacked", stacked);
    // Reserve a usable graph pane on desktop. Stacked mobile panes share height, not width.
    this.maxWidth = stacked ? available : available - 240;
    this.minWidth = Math.min(320, this.maxWidth);
    this.currentWidth = Math.max(this.minWidth, Math.min(this.width, this.maxWidth));
    this.panel.style.setProperty("--graph-info-width", `${this.currentWidth}px`);
    this.handle.setAttribute("aria-valuemin", String(this.minWidth));
    this.handle.setAttribute("aria-valuemax", String(this.maxWidth));
    this.handle.setAttribute("aria-valuenow", String(this.currentWidth));
    this.handle.setAttribute("aria-valuetext", `${this.currentWidth} pixels wide`);
  }

  resizeTo(width) {
    this.syncSize();
    this.width = Math.max(this.minWidth, Math.min(width, this.maxWidth));
    this.syncSize();
  }

  endResize() {
    if (!this.drag) return;
    const id = this.drag.id;
    this.drag = null;
    if (this.handle.hasPointerCapture(id)) this.handle.releasePointerCapture(id);
    this.panel.classList.remove("is-resizing");
  }

  setOpen(open) {
    open = Boolean(open && this.node);
    if (!open) this.endResize();
    this.syncSize();
    this.isOpen = open;
    this.panel.classList.toggle("is-open", open);
    this.panel.inert = !open;
    this.panel.setAttribute("aria-hidden", String(!open));
    if (open) this.focusButton.focus({ preventScroll: true });
  }

  open(node) {
    this.update(node);
    this.setOpen(true);
  }

  update(node) {
    const signature = JSON.stringify(node);
    if (signature === this.signature) return;
    // Session editors are reactive: live pointer/title changes must not destroy typed drafts or focus.
    const retain = node.kind === "session" && this.node?.kind === "session" && this.node.id === node.id;
    this.node = node;
    this.focusButton.disabled = false;
    this.signature = signature;
    const label = node.kind === "session" ? "Session information" : "Message information";
    this.heading.textContent = label;
    this.panel.setAttribute("aria-label", label);
    if (retain) return;
    this.dispose();
    this.dispose = () => {};
    this.body.replaceChildren();
    this.body.scrollTop = 0;
    this.dispose = this.inspect(node, this.body);
  }

  close(restoreFocus = false) {
    this.setOpen(false);
    if (restoreFocus) this.returnFocus();
  }

  clear() {
    if (this.panel.contains(this.document.activeElement)) this.returnFocus();
    this.close();
    this.dispose();
    this.dispose = () => {};
    this.node = null;
    this.focusButton.disabled = true;
    this.signature = null;
    this.heading.textContent = "Information";
    this.panel.setAttribute("aria-label", "Information");
    this.body.replaceChildren();
  }

  destroy() {
    this.endResize();
    this.resizeObserver?.disconnect();
    this.dispose();
    this.disposeReply();
    this.panel.removeEventListener("keydown", this.onKey);
    this.panel.remove();
  }
}

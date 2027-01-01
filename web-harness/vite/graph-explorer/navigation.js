const BRANCH_PAGE_SIZE = 16; // Matches the worker's branch pages.
let nextPanelId = 0;

function sameChildren(a, b) {
  return a === b || (a.length === b.length && a.every(({ id, label }, i) => id === b[i].id && label === b[i].label));
}

function sameNavigation(a, b) {
  return a === b || (a && b && a.id === b.id && a.parentId === b.parentId && a.parentLoaded === b.parentLoaded
    && a.forkId === b.forkId && a.offset === b.offset && a.loaded === b.loaded && a.total === b.total
    && sameChildren(a.children, b.children));
}

export function createNavigation({ element, button, on, jump, send, loadRegion }) {
  const root = element('nav', 'gx-navigation');
  root.hidden = true;
  root.setAttribute('aria-label', 'Message navigation');
  const toolbar = element('div', 'gx-navigation-toolbar');
  const parent = button(toolbar, 'Parent', null, goToParent);
  const fork = button(toolbar, 'Previous fork', null, () => { if (current?.forkId) jump(current.forkId); });
  const branches = button(toolbar, 'Branches', null, () => { if (panel.hidden) open(); else close(); });
  const parentStatus = element('p', 'gx-parent-status');
  parentStatus.setAttribute('role', 'status');
  const panel = element('div', 'gx-branches');
  panel.id = `gx-branches-${++nextPanelId}`;
  panel.hidden = true;
  panel.setAttribute('role', 'group');
  panel.setAttribute('aria-label', 'Direct branches');
  branches.setAttribute('aria-expanded', 'false');
  branches.setAttribute('aria-controls', panel.id);
  branches.setAttribute('aria-keyshortcuts', 'Escape');
  const branchStatus = element('p', 'gx-branch-status');
  branchStatus.setAttribute('role', 'status');
  const paging = element('div', 'gx-branch-paging');
  const previous = button(paging, 'Previous', null, () => page(-BRANCH_PAGE_SIZE));
  const next = button(paging, 'Next', null, () => page(BRANCH_PAGE_SIZE));
  const load = button(paging, 'Load branches', null, loadBranches);
  const children = element('ul', 'gx-branch-list');
  panel.append(branchStatus, paging, children);
  root.append(toolbar, parentStatus, panel);

  let current = null, parentLoad, branchLoad, shownChildren = [];
  const setText = (node, text) => { if (node.textContent !== text) node.textContent = text; };
  const setDisabled = (node, disabled) => node.setAttribute('aria-disabled', String(disabled));
  on(children, 'click', (event) => {
    const child = event.target.closest('button[data-child-id]');
    if (child && !panel.hidden) jump(child.dataset.childId);
  });

  function open() {
    if (!current?.total) return;
    panel.hidden = false;
    branches.setAttribute('aria-expanded', 'true');
    panel.scrollTop = 0;
    renderBranches();
  }

  function close() {
    if (panel.hidden) return false;
    const hadFocus = panel.contains(document.activeElement);
    panel.hidden = true;
    branches.setAttribute('aria-expanded', 'false');
    if (hadFocus) branches.focus({ preventScroll: true });
    return true;
  }

  function page(delta) {
    if (!current || (delta < 0 ? current.offset === 0 : current.offset + delta >= current.loaded)) return;
    send({ type: 'branches', id: current.id, offset: current.offset + delta });
  }

  function renderParent() {
    setDisabled(parent, parentLoad?.pending === true);
    setText(parentStatus, parentLoad?.pending ? 'Loading parent…' : parentLoad ? 'Could not load parent. Try Parent again.' : '');
  }

  async function goToParent() {
    if (!current?.parentId || parentLoad?.pending) return;
    const { parentId, parentLoaded } = current;
    if (parentLoaded) { jump(parentId); return; }
    const request = parentLoad = { pending: true };
    renderParent();
    try {
      await loadRegion('head', parentId);
      if (parentLoad === request) jump(parentId);
    } catch {
      if (parentLoad !== request) return;
      request.pending = false;
      renderParent();
    }
  }

  function cancelParent() {
    if (!parentLoad) return;
    parentLoad = undefined;
    renderParent();
  }

  async function loadBranches() {
    if (!current || current.loaded >= current.total || branchLoad?.pending) return;
    const request = branchLoad = { pending: true };
    renderBranches();
    let ok = false;
    try {
      await loadRegion('parent', current.id);
      ok = true;
    } catch {
      request.pending = false;
    }
    if (branchLoad !== request) return;
    if (ok) branchLoad = undefined;
    if (!panel.hidden) renderBranches();
  }

  function renderBranches() {
    const { offset, total, loaded, children: pageChildren } = current;
    const focused = document.activeElement;
    previous.hidden = next.hidden = loaded <= BRANCH_PAGE_SIZE;
    setDisabled(previous, offset === 0);
    setDisabled(next, offset + BRANCH_PAGE_SIZE >= loaded);
    load.hidden = loaded >= total;
    setDisabled(load, branchLoad?.pending === true);
    setText(load, branchLoad && !branchLoad.pending ? 'Retry loading branches' : 'Load branches');
    const range = loaded ? `${offset + 1}–${offset + pageChildren.length} of ${loaded} loaded.` : 'No branches loaded.';
    const feedback = branchLoad?.pending ? ' Loading branches…' : branchLoad ? ' Could not load branches.' : '';
    setText(branchStatus, range + feedback);
    if (!sameChildren(shownChildren, pageChildren)) {
      children.replaceChildren(...pageChildren.map(({ id, label }) => {
        const item = element('li');
        const child = element('button', '', label);
        child.type = 'button';
        child.dataset.childId = id;
        item.append(child);
        return item;
      }));
      shownChildren = pageChildren;
      if (focused?.dataset.childId !== undefined) {
        const kept = [...children.querySelectorAll('button')].find((child) => child.dataset.childId === focused.dataset.childId);
        (kept ?? branches).focus({ preventScroll: true });
      }
    }
    if (paging.contains(focused) && focused.hidden) branches.focus({ preventScroll: true });
  }

  function update(value) {
    if (sameNavigation(current, value)) return;
    if (current?.id !== value?.id) {
      close();
      cancelParent();
      branchLoad = undefined;
    } else if (current?.parentId !== value?.parentId) cancelParent();
    current = value;
    if (current) root.dataset.selectedId = current.id;
    else delete root.dataset.selectedId;
    const focused = document.activeElement;
    parent.hidden = !current?.parentId;
    fork.hidden = !current?.forkId;
    branches.hidden = !current?.total;
    root.hidden = parent.hidden && fork.hidden && branches.hidden;
    if (branches.hidden) close();
    else {
      setText(branches, `Branches (${current.total})`);
      if (!panel.hidden) renderBranches();
    }
    return root.contains(focused) && (root.hidden || focused.hidden || (panel.hidden && panel.contains(focused)));
  }

  return { root, update, close, cancelParent };
}

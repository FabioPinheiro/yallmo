// Synthetic visual viewport: headless browsers do not open an OS keyboard.
export async function mockVisualViewport(page) {
  await page.addInitScript(() => {
    const viewport = new EventTarget();
    let geometry = {};
    for (const [key, fallback] of Object.entries({
      offsetTop: () => 0, offsetLeft: () => 0,
      width: () => innerWidth, height: () => innerHeight,
    })) Object.defineProperty(viewport, key, { get: () => geometry[key] ?? fallback() });
    Object.defineProperty(window, 'visualViewport', { value: viewport, configurable: true });
    window.setTestVisualViewport = (next, event = 'resize') => {
      geometry = next;
      viewport.dispatchEvent(new Event(event));
    };
  });
}


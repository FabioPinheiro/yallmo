// Offline launcher tests; never read or modify the mounted Pi profile.
// Run: node --test docker/yallmo-sandbox/kit-pi/test-start.mjs
import assert from "node:assert/strict";
import { mkdtemp, readFile, rm, stat, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import path from "node:path";
import { spawnSync } from "node:child_process";
import test from "node:test";
import { fileURLToPath } from "node:url";

const source = await readFile(new URL("./start.sh", import.meta.url), "utf8");
const sentinel = { type: "api_key", key: "oai-oat01-proxy-managed" };

test("Roam seeds only the SBX provider before login and preserves later edits", async (t) => {
  const home = await mkdtemp(path.join(tmpdir(), "roam-start-"));
  t.after(() => rm(home, { recursive: true, force: true }));
  const template = fileURLToPath(new URL("./templates/models.json", import.meta.url));
  const script = (await readFile(new URL("./roam.sh", import.meta.url), "utf8"))
    .replace("/usr/local/share/kit-pi/models.json", '"$TEMPLATE"');
  const config = path.join(home, "config");
  const models = path.join(config, "pi/server/default/models.json");
  // No real interface, Roam server, or listener is needed.
  for (const [command, body] of Object.entries({
    node: "echo 192.0.2.1",
    "pi-roam": 'test -s "$MODELS"',
    socat: "exit 0",
  })) {
    await writeFile(path.join(home, command), `#!/bin/sh\n${body}\n`, { mode: 0o700 });
  }
  function launch() {
    const result = spawnSync("bash", ["-c", script], {
      env: { HOME: home, XDG_CONFIG_HOME: config, PATH: `${home}:${process.env.PATH}`, TEMPLATE: template, MODELS: models },
      encoding: "utf8",
    });
    assert.equal(result.status, 0, result.stderr);
  }
  launch();
  const provider = JSON.parse(await readFile(template, "utf8")).providers["sbx-openai"];
  assert.deepEqual(JSON.parse(await readFile(models, "utf8")), {
    providers: { "sbx-openai": { ...provider, apiKey: sentinel.key } },
  });
  assert.equal((await stat(models)).mode & 0o777, 0o600);
  const edited = '// user managed\n{"providers": {}}\n';
  await writeFile(models, edited);
  launch();
  assert.equal(await readFile(models, "utf8"), edited);
});

// Deliberately fake fixtures, not working credentials.
const logins = {
  openai: { type: "api_key", key: "test-key" },
  "openai-codex": { type: "oauth", access: "test-access", refresh: "test-refresh", expires: 0 },
};

async function launch(t, auth, { missingModels = false } = {}) {
  const directory = await mkdtemp(path.join(tmpdir(), "pi-start-"));
  t.after(() => rm(directory, { recursive: true, force: true }));
  await writeFile(path.join(directory, "settings.json"), "{}");
  if (!missingModels) await writeFile(path.join(directory, "models.json"), "{}");
  if (auth !== undefined) await writeFile(path.join(directory, "auth.json"), auth, { mode: 0o600 });
  const cli = path.join(directory, "pi-cli");
  await writeFile(cli, '#!/usr/bin/env bash\nprintf "%s\\n" "$PI_CODING_AGENT_DIR" "$@"\n', { mode: 0o700 });
  // Substitute only the production paths, keeping validation and exec intact.
  const script = source.replace("/home/agent/.pi/agent", directory).replace("/usr/local/bin/pi-cli", cli);
  return { directory, result: spawnSync("bash", ["-c", script, "pi", "--model", "model with spaces"], { encoding: "utf8" }) };
}

for (const [name, auth] of [
  ["proxy only", { "sbx-openai": sentinel }],
  ["normal logins only", logins],
  ["proxy and normal logins together", { "sbx-openai": sentinel, ...logins }],
  ["empty authentication before login", {}],
  ["missing authentication before login", undefined],
]) {
  test(`launcher accepts ${name} and forwards arguments`, async (t) => {
    const { directory, result } = await launch(t, auth === undefined ? undefined : JSON.stringify(auth));
    assert.equal(result.status, 0, result.stderr);
    assert.equal(result.stdout, `${directory}\n--model\nmodel with spaces\n`);
  });
}

for (const [name, auth] of [
  ["malformed JSON", "{"],
  ["non-object JSON", "[]"],
  ["null JSON", "null"],
  ["non-sentinel sandbox credentials", JSON.stringify({ "sbx-openai": { type: "api_key", key: "test-invalid-token" } })],
  ["null sandbox credentials", JSON.stringify({ "sbx-openai": null })],
]) {
  test(`launcher rejects ${name} without printing credentials`, async (t) => {
    const { result } = await launch(t, auth);
    assert.equal(result.status, 1);
    assert.equal(result.stdout, "");
    assert.match(result.stderr, /public OAuth sentinel/);
    assert.ok(!result.stderr.includes("test-invalid-token"));
  });
}

test("launcher still rejects missing model configuration", async (t) => {
  const { result } = await launch(t, undefined, { missingModels: true });
  assert.equal(result.status, 1);
  assert.match(result.stderr, /Missing mounted Pi configuration/);
});

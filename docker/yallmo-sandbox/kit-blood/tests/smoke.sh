#!/usr/bin/env bash
set -euo pipefail
kit=$(cd "$(dirname "$0")/.." && pwd)
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
cd "$work"

clang --version
blood --version
blood new hello
cd hello
blood check
blood test
blood build
blood run
wasm-ld --version
blood build --target wasm32-wasi -o ../hello-wasi.wasm
cd ..

# The generated hello needs stdout. Use a pure exported function for bare Wasm.
mkdir calculator
cp "$kit"/examples/wasm/*.blood calculator/
(cd calculator && blood check && blood build --target wasm32-unknown --emit cdylib -o ../calculator.wasm)

node --input-type=module <<'WASM'
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { WASI } from 'node:wasi';

const bare = await WebAssembly.instantiate(readFileSync('calculator.wasm'));
const app = bare.instance.exports;
app.__wasm_call_ctors?.();
assert.equal(app.add(20, 22), 42);

const wasi = new WASI({ version: 'preview1', returnOnExit: true });
const cli = await WebAssembly.instantiate(readFileSync('hello-wasi.wasm'), wasi.getImportObject());
assert.equal(wasi.start(cli.instance), 0);
WASM

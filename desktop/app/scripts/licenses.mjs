#!/usr/bin/env node
// Generates src/generated/licenses.json: every third-party component shipped
// with FabricLink, with its licence and licence texts, for the "Open-source
// licences" view. Run `npm run licenses` after changing dependencies.
//
//   npm      production dependencies of the UI (package.json "dependencies",
//            walked through node_modules)
//   rust     crates linked into the app for the release targets: the set comes
//            from `cargo tree` (normal edges, no proc-macros, resolver-2
//            features), licences and source dirs from `cargo metadata`
//   go       modules of the background service (../service/go.mod), texts from
//            the Go module cache, plus the Go standard library
//   bundled  OpenVPN and the libraries built into it; versions come from the
//            pin files, texts from licenses/ (copied from the pinned tarballs)
//
// Cargo: uses `cargo` when it is on PATH, otherwise runs it in Docker
// (CARGO_DOCKER_IMAGE, default rust:1-bookworm) with CARGO_HOME (default
// ~/.cargo) mounted as the cargo cache. Go: GOMODCACHE, else `go env
// GOMODCACHE`, else ~/go/pkg/mod; missing modules are fetched with
// `go mod download` when `go` is available.
//
// Identical licence texts are stored once, keyed by a hash.

import { execFileSync } from "node:child_process";
import { createHash } from "node:crypto";
import { existsSync, mkdirSync, readdirSync, readFileSync, statSync, writeFileSync } from "node:fs";
import { homedir, tmpdir } from "node:os";
import { basename, dirname, join, relative, resolve } from "node:path";
import process from "node:process";
import { fileURLToPath } from "node:url";

const appDir = resolve(dirname(fileURLToPath(import.meta.url)), "..");
const desktopDir = resolve(appDir, "..");
const outFile = join(appDir, "src/generated/licenses.json");

/** Targets FabricLink is released for (Windows installer, macOS universal pkg). */
const RUST_TARGETS = ["x86_64-pc-windows-msvc", "aarch64-apple-darwin", "x86_64-apple-darwin"];

const warnings = [];
const warn = (msg) => {
  warnings.push(msg);
  console.warn(`warning: ${msg}`);
};

// ---- licence texts ----------------------------------------------------------

const texts = new Map();

function normalize(text) {
  return text
    .replace(/^﻿/, "")
    .replace(/\r\n?/g, "\n")
    .replace(/[ \t]+$/gm, "")
    .replace(/^\n+|\s+$/g, "");
}

/** Stores a text once and returns its id. Texts that differ only in white
 * space (wrapping, indentation) are the same text; the first one is kept. */
function addText(text) {
  const t = normalize(text);
  const id = createHash("sha256").update(t.replace(/\s+/g, " ")).digest("hex").slice(0, 16);
  if (!texts.has(id)) texts.set(id, t);
  return id;
}

const LICENSE_NAME = /^(licen[cs]e|copying|copyright|notice|unlicense)([-._][\w.-]*)?$/i;
const NOT_TEXT = /\.(rs|go|js|mjs|cjs|ts|json|html?|toml|ya?ml|py|c|h|sh|png|svg)$/i;

/** Licence files at the top of a package directory (and in a REUSE LICENSES/ dir). */
function licenseFiles(dir, extra = []) {
  const found = new Set(extra.filter((f) => existsSync(join(dir, f))));
  for (const name of readdirSync(dir)) {
    const p = join(dir, name);
    if (/^licen[cs]es$/i.test(name) && statSync(p).isDirectory()) {
      for (const f of readdirSync(p)) if (statSync(join(p, f)).isFile()) found.add(`${name}/${f}`);
    } else if (LICENSE_NAME.test(name) && !NOT_TEXT.test(name) && statSync(p).isFile()) {
      found.add(name);
    }
  }
  return [...found]
    .toSorted()
    .map((file) => ({ file, text: addText(readFileSync(join(dir, file), "utf8")) }));
}

// ---- tools --------------------------------------------------------------------

function run(cmd, args, opts = {}) {
  return execFileSync(cmd, args, { encoding: "utf8", maxBuffer: 256 << 20, stdio: ["ignore", "pipe", "inherit"], ...opts });
}

function has(cmd, arg = "--version") {
  try {
    execFileSync(cmd, [arg], { stdio: "ignore" });
    return true;
  } catch {
    return false;
  }
}

// ---- npm ----------------------------------------------------------------------

function npmLicense(pkg) {
  if (typeof pkg.license === "string") return pkg.license;
  if (pkg.license?.type) return pkg.license.type;
  if (Array.isArray(pkg.licenses)) return pkg.licenses.map((l) => l.type ?? l).join(" OR ");
  return "";
}

function npmUrl(pkg) {
  let r = typeof pkg.repository === "string" ? pkg.repository : pkg.repository?.url;
  if (r) {
    if (/^[\w.-]+\/[\w.-]+$/.test(r)) r = `github:${r}`;
    r = r.replace(/^github:/, "https://github.com/").replace(/^git\+/, "").replace(/^git:\/\//, "https://").replace(/\.git$/, "");
    r = r.replace(/^ssh:\/\/git@/, "https://").replace(/^git@([^:]+):/, "https://$1/");
    if (r.startsWith("https://")) return r;
  }
  return typeof pkg.homepage === "string" && pkg.homepage.startsWith("http") ? pkg.homepage.replace(/#.*$/, "") : `https://www.npmjs.com/package/${pkg.name}`;
}

/** Node module resolution: the nearest node_modules/<name> from `fromDir` up to the app. */
function resolvePackage(name, fromDir) {
  for (let d = fromDir; d.startsWith(appDir); d = dirname(d)) {
    const p = join(d, "node_modules", name);
    if (existsSync(join(p, "package.json"))) return p;
    if (d === appDir) break;
  }
  return null;
}

function npmComponents() {
  const root = JSON.parse(readFileSync(join(appDir, "package.json"), "utf8"));
  const out = new Map();
  const queue = Object.keys(root.dependencies ?? {}).map((name) => ({ name, from: appDir, optional: false }));
  const visited = new Set();
  while (queue.length) {
    const { name, from, optional } = queue.shift();
    const dir = resolvePackage(name, from);
    if (!dir) {
      if (!optional) throw new Error(`npm: ${name} (needed by ${relative(appDir, from) || "package.json"}) is not installed; run npm ci`);
      continue;
    }
    if (visited.has(dir)) continue;
    visited.add(dir);
    const pkg = JSON.parse(readFileSync(join(dir, "package.json"), "utf8"));
    const key = `${pkg.name}@${pkg.version}`;
    if (!out.has(key)) {
      const files = licenseFiles(dir);
      const license = npmLicense(pkg);
      if (!files.length) warn(`npm ${key}: no licence file (${license || "no licence field"})`);
      if (!license) warn(`npm ${key}: no licence field`);
      out.set(key, { kind: "npm", name: pkg.name, version: pkg.version, license, url: npmUrl(pkg), files });
    }
    for (const dep of Object.keys(pkg.dependencies ?? {})) queue.push({ name: dep, from: dir, optional: false });
    for (const dep of Object.keys(pkg.optionalDependencies ?? {})) queue.push({ name: dep, from: dir, optional: true });
  }
  return [...out.values()];
}

// ---- Rust -----------------------------------------------------------------------

function cargoRunner() {
  if (has("cargo")) return { cargo: (args) => run("cargo", args, { cwd: appDir }), path: (p) => p };
  if (!has("docker")) throw new Error("cargo is not on PATH and docker is not available");
  const image = process.env.CARGO_DOCKER_IMAGE || "rust:1-bookworm";
  const home = resolve(process.env.CARGO_HOME || join(homedir(), ".cargo"));
  mkdirSync(home, { recursive: true });
  console.warn(`cargo: not on PATH, running it in docker image ${image} (CARGO_HOME ${home})`);
  const user = typeof process.getuid === "function" ? ["-u", `${process.getuid()}:${process.getgid()}`] : [];
  return {
    cargo: (args) =>
      run("docker", ["run", "--rm", ...user, "-e", "CARGO_HOME=/cargo", "-v", `${home}:/cargo`, "-v", `${appDir}:/src`, "-w", "/src", image, "cargo", ...args]),
    path: (p) => (p.startsWith("/cargo/") ? join(home, p.slice(7)) : p.startsWith("/src/") ? join(appDir, p.slice(5)) : p),
  };
}

function rustComponents() {
  const { cargo, path } = cargoRunner();
  const manifest = ["--locked", "--manifest-path", "src-tauri/Cargo.toml"];
  const targets = RUST_TARGETS.flatMap((t) => ["--target", t]);
  const tree = cargo(["tree", ...manifest, "-e", "normal,no-proc-macro", ...targets, "--prefix", "none", "-f", "{p}"]);
  const linked = new Set();
  for (const line of tree.split("\n")) {
    const m = /^(\S+) v(\S+)/.exec(line.trim());
    if (m) linked.add(`${m[1]}@${m[2]}`);
  }
  const meta = JSON.parse(cargo(["metadata", "--format-version", "1", ...manifest, ...RUST_TARGETS.flatMap((t) => ["--filter-platform", t])]));
  const rootId = meta.resolve.root;
  const out = [];
  for (const p of meta.packages) {
    const key = `${p.name}@${p.version}`;
    if (p.id === rootId || !linked.has(key)) continue;
    linked.delete(key);
    const dir = path(dirname(p.manifest_path));
    const files = existsSync(dir) ? licenseFiles(dir, p.license_file ? [p.license_file] : []) : [];
    const license = p.license ?? (p.license_file ? `see ${p.license_file}` : "");
    if (!files.length) warn(`crate ${key}: no licence file in the crate (${license || "no licence field"})`);
    if (!p.license) warn(`crate ${key}: no licence field`);
    const url = p.repository || p.homepage || `https://crates.io/crates/${p.name}`;
    out.push({ kind: "rust", name: p.name, version: p.version, license: license.replace(/\s*\/\s*/g, " OR "), url, files });
  }
  const root = meta.packages.find((p) => p.id === rootId);
  linked.delete(`${root.name}@${root.version}`);
  if (linked.size) throw new Error(`cargo tree lists crates missing from cargo metadata: ${[...linked].join(", ")}`);
  out.push({
    kind: "rust",
    name: "Rust standard library",
    version: "",
    license: "MIT OR Apache-2.0",
    url: "https://github.com/rust-lang/rust",
    files: [],
  });
  return out;
}

// ---- Go --------------------------------------------------------------------------

function guessLicense(text) {
  if (/Permission is hereby granted, free of charge/.test(text)) return "MIT";
  if (/Apache License\s+Version 2\.0/.test(text)) return "Apache-2.0";
  if (/Redistribution and use in source and binary forms/.test(text)) return /Neither the name/.test(text) ? "BSD-3-Clause" : "BSD-2-Clause";
  return "";
}

/** Module cache path escaping: upper-case letters become "!" + lower case. */
const escapeModule = (s) => s.replace(/[A-Z]/g, (c) => `!${c.toLowerCase()}`);

function goComponents() {
  const serviceDir = join(desktopDir, "service");
  const gomod = readFileSync(join(serviceDir, "go.mod"), "utf8");
  const goVersion = /^go\s+(\S+)/m.exec(gomod)?.[1] ?? "";
  const requires = [];
  const block = /^require\s*\(([\s\S]*?)^\)/gm;
  for (const m of gomod.matchAll(block)) for (const line of m[1].split("\n")) {
    const r = /^\s*(\S+)\s+(v\S+)/.exec(line);
    if (r) requires.push([r[1], r[2]]);
  }
  for (const m of gomod.matchAll(/^require\s+([^\s(]\S*)\s+(v\S+)/gm)) requires.push([m[1], m[2]]);

  const goAvailable = has("go", "version");
  const goEnv = { ...process.env, GOTOOLCHAIN: "local" };
  const cache =
    process.env.GOMODCACHE || (goAvailable ? run("go", ["env", "GOMODCACHE"], { env: goEnv }).trim() : "") || join(homedir(), "go/pkg/mod");

  const out = [];
  let goLicense = null;
  for (const [mod, version] of requires.toSorted(([a], [b]) => a.localeCompare(b))) {
    let dir = join(cache, `${escapeModule(mod)}@${escapeModule(version)}`);
    if (!existsSync(dir)) {
      if (!goAvailable) throw new Error(`go: ${mod}@${version} is not in ${cache} and go is not installed`);
      // Outside the service module, so its go directive doesn't pick a toolchain.
      const info = JSON.parse(run("go", ["mod", "download", "-json", `${mod}@${version}`], { cwd: tmpdir(), env: { ...goEnv, GOMODCACHE: cache } }));
      dir = info.Dir;
    }
    const files = licenseFiles(dir);
    const license = files.map((f) => guessLicense(texts.get(f.text))).find(Boolean) ?? "";
    if (!files.length) warn(`go ${mod}@${version}: no licence file`);
    if (!license) warn(`go ${mod}@${version}: licence not recognised`);
    if (mod.startsWith("golang.org/x/")) goLicense ??= files.find((f) => f.file === "LICENSE");
    const url = mod.startsWith("golang.org/x/") ? `https://pkg.go.dev/${mod}` : `https://${mod}`;
    out.push({ kind: "go", name: mod, version, license, url, files });
  }
  // The Go distribution's LICENSE is the same text as golang.org/x/*'s.
  out.push({ kind: "go", name: "Go standard library", version: goVersion, license: "BSD-3-Clause", url: "https://go.dev", files: goLicense ? [goLicense] : [] });
  return out;
}

// ---- bundled programs -------------------------------------------------------------

function readPin(file) {
  const vars = {};
  for (const line of readFileSync(file, "utf8").split("\n")) {
    const m = /^([A-Z0-9_]+)=(.*)$/.exec(line.trim());
    if (m) vars[m[1]] = m[2].trim().split(/\s+/)[0];
  }
  return vars;
}

function versionIn(url, re) {
  const m = re.exec(url ?? "");
  if (!m) throw new Error(`can't read a version from ${url}`);
  return m[1];
}

function bundledComponents() {
  const mac = readPin(join(desktopDir, "macos/openvpn-sources.pin"));
  const win = readPin(join(appDir, "src-tauri/windows/openvpn.pin"));
  /** Texts committed under licenses/, named <prefix>-<version>-<file>. */
  const committed = (prefix, v, names) =>
    names.map((name) => {
      const p = join(appDir, "licenses", `${prefix}-${v}-${name}`);
      if (!existsSync(p)) throw new Error(`${relative(appDir, p)} is missing: copy ${name} from the ${prefix} ${v} sources into licenses/`);
      return { file: name, text: addText(readFileSync(p, "utf8")) };
    });

  const openvpn = versionIn(mac.OPENVPN_URL, /openvpn-([\d.]+)\.tar/);
  const msi = win.OPENVPN_MSI_URL ?? "";
  if (!msi.includes(`OpenVPN-${openvpn}-`)) throw new Error(`the Windows OpenVPN MSI (${msi}) and the macOS sources (${openvpn}) differ`);
  const openssl = versionIn(mac.OPENSSL_URL, /openssl-([\d.]+)\.tar/);
  const lz4 = versionIn(mac.LZ4_URL, /lz4-([\d.]+)\.tar/);
  const lzo = versionIn(mac.LZO_URL, /lzo-([\d.]+)\.tar/);
  return [
    {
      kind: "bundled",
      name: "OpenVPN",
      version: openvpn,
      license: "GPL-2.0-only WITH openvpn-openssl-exception",
      url: "https://openvpn.net/community/",
      source: mac.OPENVPN_URL,
      note: "openvpn",
      noteArgs: { msi: basename(msi) },
      files: committed("openvpn", openvpn, ["COPYING", "COPYRIGHT.GPL"]),
    },
    {
      kind: "bundled",
      name: "OpenSSL",
      version: openssl,
      license: "Apache-2.0",
      url: "https://www.openssl.org",
      source: mac.OPENSSL_URL,
      note: "openvpnLibrary",
      files: committed("openssl", openssl, ["LICENSE.txt"]),
    },
    {
      kind: "bundled",
      name: "LZ4",
      version: lz4,
      license: "BSD-2-Clause",
      url: "https://github.com/lz4/lz4",
      source: mac.LZ4_URL,
      note: "lz4",
      files: committed("lz4", lz4, ["lib-LICENSE"]),
    },
    {
      kind: "bundled",
      name: "LZO",
      version: lzo,
      license: "GPL-2.0-or-later",
      url: "https://www.oberhumer.com/opensource/lzo/",
      source: mac.LZO_URL,
      note: "openvpnLibrary",
      files: committed("lzo", lzo, ["COPYING"]),
    },
  ];
}

// ---- output -------------------------------------------------------------------------

const KIND_ORDER = ["bundled", "npm", "rust", "go"];
const byName = (a, b) =>
  KIND_ORDER.indexOf(a.kind) - KIND_ORDER.indexOf(b.kind) ||
  a.name.localeCompare(b.name, "en", { sensitivity: "base" }) ||
  a.version.localeCompare(b.version, "en", { numeric: true });

// Bundled programs keep their order (OpenVPN first), the rest by name.
const components = [...bundledComponents(), ...[...npmComponents(), ...rustComponents(), ...goComponents()].toSorted(byName)];
const used = new Set(components.flatMap((c) => c.files.map((f) => f.text)));
const data = {
  generator: "scripts/licenses.mjs",
  components,
  texts: Object.fromEntries([...texts].filter(([id]) => used.has(id)).toSorted(([a], [b]) => a.localeCompare(b))),
};
mkdirSync(dirname(outFile), { recursive: true });
writeFileSync(outFile, `${JSON.stringify(data, null, 1)}\n`);

const count = (k) => components.filter((c) => c.kind === k).length;
console.log(
  `${relative(appDir, outFile)}: ${components.length} components (bundled ${count("bundled")}, npm ${count("npm")}, rust ${count("rust")}, go ${count("go")}), ` +
    `${used.size} distinct licence texts, ${(statSync(outFile).size / 1024).toFixed(0)} KiB, ${warnings.length} warnings`,
);

// Writes licenses/THIRD-PARTY-NOTICES.txt from licenses/third-party.json
// (made by scripts/licenses.mjs): every third-party component shipped with
// FabricLink, its licence and where to get its source. The installers put it
// in the licenses folder of the installation (GPL: OpenVPN is distributed).
import { readFileSync, writeFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

const appDir = join(dirname(fileURLToPath(import.meta.url)), "..");
const data = JSON.parse(readFileSync(join(appDir, "licenses/third-party.json"), "utf8"));

const notes = {
  openvpn: (a) =>
    "On macOS, FabricLink includes OpenVPN built from the source code above. On Windows, the FabricLink " +
    `installer includes the official OpenVPN installer (${a.msi}) from OpenVPN Inc., which installs OpenVPN ` +
    "and the libraries it uses with their own licence information.",
  openvpnLibrary: () => "Built into OpenVPN in the macOS version of FabricLink.",
  lz4: () => "Only the LZ4 library (the lib directory, BSD-2-Clause) is included, built into OpenVPN in the macOS version of FabricLink.",
};
const groups = [
  ["bundled", "Included programs"],
  ["go", "Background service (Go modules)"],
  ["rust", "App (Rust crates)"],
  ["npm", "User interface (npm packages)"],
];
const rule = "=".repeat(78);
const refs = new Map(); // licence text hash → number, in order of first use
const ref = (hash) => {
  if (!refs.has(hash)) refs.set(hash, refs.size + 1);
  return refs.get(hash);
};
const out = [
  "FabricLink — third-party software notices",
  "",
  "FabricLink includes the third-party software listed below. Each entry gives",
  "its licence and project; the licence texts are at the end, numbered [n].",
  "",
];
for (const [kind, title] of groups) {
  const items = data.components.filter((c) => c.kind === kind);
  if (!items.length) continue;
  out.push(rule, title.toUpperCase(), rule, "");
  for (const c of items) {
    out.push(`${c.name} ${c.version ?? ""}`.trim(), `  Licence: ${c.license ?? "see project"}`);
    if (c.url) out.push(`  Project: ${c.url}`);
    if (c.source) out.push(`  Source:  ${c.source}`);
    if (c.note && notes[c.note]) out.push(`  Note:    ${notes[c.note](c.noteArgs ?? {})}`);
    if (!c.files?.length) out.push("  (No licence text is included with this package; see the project page.)");
    for (const f of c.files ?? []) out.push(`  Licence text: [${ref(f.text)}] ${f.file}`);
    out.push("");
  }
}
// Each distinct licence text once.
out.push(rule, "LICENCE TEXTS", rule, "");
for (const [hash, n] of refs) out.push(`[${n}]`, "", data.texts[hash].trimEnd(), "", "-".repeat(78), "");
const file = join(appDir, "licenses/THIRD-PARTY-NOTICES.txt");
writeFileSync(file, out.join("\n").replace(/\r\n/g, "\n"));
console.log(`licenses/THIRD-PARTY-NOTICES.txt: ${data.components.length} components`);

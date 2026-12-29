import assert from "node:assert/strict";
import {execFileSync, execFile} from "node:child_process";
import {mkdtempSync, readFileSync, rmSync} from "node:fs";
import {tmpdir} from "node:os";
import {dirname, join, resolve} from "node:path";
import {fileURLToPath} from "node:url";
import {promisify} from "node:util";
import test from "node:test";
import {createServer} from "vite";

import {loadMermaidAcceptanceSources} from "./mermaid-acceptance-fixtures.mjs";

const repoRoot = resolve(dirname(fileURLToPath(import.meta.url)), "../..");
const webviewRoot = resolve(repoRoot, "webview");
const packageJson = JSON.parse(readFileSync(resolve(webviewRoot, "package.json"), "utf8"));
const mermaidVersion = packageJson.dependencies?.mermaid;
assert.equal(typeof mermaidVersion, "string", "Mermaid dependency is missing");
const {sources, allCaseIds} = loadMermaidAcceptanceSources(repoRoot);
const failureIsolationMarkdown = readFileSync(resolve(repoRoot, "examples/derived-mermaid-failure-isolation.md"), "utf8");
const failureIsolationSources = [...failureIsolationMarkdown.matchAll(/```mermaid[ \t]*\r?\n([\s\S]*?)```/g)]
  .map((match) => match[1]);
assert.equal(
  failureIsolationSources.length,
  3,
  "examples/derived-mermaid-failure-isolation.md must keep exactly valid -> invalid -> valid Mermaid blocks",
);
assert.match(failureIsolationSources[0], /^flowchart\s+LR/m);
assert.match(failureIsolationSources[1], /this is not a valid Mermaid diagram/);
assert.match(failureIsolationSources[2], /^sequenceDiagram/m);

function chromeExecutable() {
  for (const executable of [process.env.CHROME_BIN, "google-chrome", "google-chrome-stable", "chromium", "chromium-browser"].filter(Boolean)) {
    try {
      execFileSync(executable, ["--version"], {stdio: "ignore", timeout: 3000});
      return executable;
    } catch { /* try the next installed browser */ }
  }
  throw new Error("Chromium/Chrome is required for Mermaid acceptance; set CHROME_BIN or install Chrome. Do not skip this test.");
}

test(`pinned Mermaid ${mermaidVersion} renders thirty-seven detectors and three supplemental blocks in Chromium`, {timeout: 90000}, async () => {
  const chrome = chromeExecutable();
  const profile = mkdtempSync(join(tmpdir(), "markflow-mermaid-"));
  const server = await createServer({
    configFile: false,
    root: webviewRoot,
    logLevel: "error",
    server: {host: "127.0.0.1", port: 0, strictPort: false},
    plugins: [{
      name: "markflow-mermaid-acceptance-fixtures",
      configureServer(vite) {
        vite.middlewares.use("/__markflow_mermaid_cases", (_request, response) => {
          response.writeHead(200, {"Content-Type": "application/json; charset=utf-8", "Cache-Control": "no-store"});
          response.end(JSON.stringify(sources));
        });
        vite.middlewares.use("/__markflow_mermaid_version", (_request, response) => {
          response.writeHead(200, {"Content-Type": "text/plain; charset=utf-8", "Cache-Control": "no-store"});
          response.end(mermaidVersion);
        });
        vite.middlewares.use("/__markflow_mermaid_failure_isolation", (_request, response) => {
          response.writeHead(200, {"Content-Type": "application/json; charset=utf-8", "Cache-Control": "no-store"});
          response.end(JSON.stringify(failureIsolationSources));
        });
      }
    }]
  });
  try {
    await server.listen();
    const address = server.httpServer.address();
    assert.ok(address && typeof address !== "string", "Vite test server did not bind a local port");
    const args = ["--headless=new", "--disable-gpu", "--disable-dev-shm-usage", "--disable-background-networking",
      "--no-first-run", "--no-default-browser-check", "--user-data-dir=" + profile,
      "--virtual-time-budget=25000", "--dump-dom",
      "http://127.0.0.1:" + address.port + "/tests/mermaid-browser-acceptance.html"];
    if (process.getuid?.() === 0) args.unshift("--no-sandbox");
    const {stdout} = await promisify(execFile)(chrome, args, {timeout: 70000, maxBuffer: 8 * 1024 * 1024});
    const observation = stdout.match(/<output id="markflow-mermaid-test-output"[^>]*>[\s\S]*?<\/output>/)?.[0];
    assert.match(stdout, /id="markflow-mermaid-test-output"[^>]*data-status="passed"/,
      "Chromium Mermaid validation failed: " + (observation ?? stdout.slice(0, 5500)));
    assert.ok(stdout.includes("PASS:" + allCaseIds.join(",")), "Missing complete browser validation proof: " + stdout.slice(0, 5500));
    assert.ok(
      stdout.includes("FAILURE_ISOLATION_PASS"),
      "Mermaid valid -> invalid -> valid failure-isolation proof is missing: " + stdout.slice(0, 5500),
    );
    assert.ok(stdout.includes("GANTT_NATIVE_CAPTURE_PASS"), "Missing native Gantt capture proof: " + stdout.slice(0, 5500));
    const fontWitness = stdout.match(/data-gantt-font-witness="([^"]+)"/)?.[1];
    assert.ok(fontWitness && fontWitness.split(";").length === 6 &&
        fontWitness.includes("KaTeX_Main:350:overlap/") &&
        fontWitness.includes("KaTeX_Typewriter:350:overlap/") &&
        fontWitness.includes("KaTeX_Main:1000:clear/11,clear/11") &&
        fontWitness.includes("KaTeX_Typewriter:1000:clear/11,clear/11"), "Missing standalone font/width witness");
    console.log("Native Gantt standalone font witness: " + fontWitness);

  } finally {
    await server.close();
    rmSync(profile, {recursive: true, force: true});
  }
});

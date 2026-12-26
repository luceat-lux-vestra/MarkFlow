import assert from "node:assert/strict";
import {readFile} from "node:fs/promises";
import test from "node:test";

const bootstrap = await readFile(new URL("../src/renderer/derived-renderer-bootstrap.ts", import.meta.url), "utf8");
const mermaidBrowserAcceptance = await readFile(new URL("./mermaid-browser-acceptance.html", import.meta.url), "utf8");
const packageJson = JSON.parse(await readFile(new URL("../package.json", import.meta.url), "utf8"));
const packageLock = JSON.parse(await readFile(new URL("../package-lock.json", import.meta.url), "utf8"));

test("native presentation capture is optional alongside the original renderer artifact", () => {
    assert.match(bootstrap, /mediaType: result\.mediaType/);
    assert.match(bootstrap, /content: result\.content/);
    assert.match(bootstrap, /presentationMediaType: presentation\?\.mediaType \?\? null/);
    assert.match(bootstrap, /presentationContentBase64: presentation\?\.contentBase64 \?\? null/);
    assert.match(bootstrap, /presentationWidth: presentation\?\.width \?\? null/);
    assert.match(bootstrap, /presentationHeight: presentation\?\.height \?\? null/);
    assert.match(bootstrap, /await captureWithinDeadline\([\s\S]*captureForNativePresentation\(request\.kind, config, result, signal\)[\s\S]*CAPTURE_TIMEOUT_MS/);
    assert.match(bootstrap, /CAPTURE_TIMEOUT_MS\s*=\s*5000|CAPTURE_TIMEOUT_MS\s*=\s*5_000/);
    assert.equal(bootstrap.match(/await awaitSharedCaptureReadiness\(document\.fonts\.ready, signal\)/g)?.length, 2);
    assert.match(bootstrap, /await captureWithinDeadline\([\s\S]*?\);\s*if \(!isCurrent\(\)\) return;\s*send\(/);
});

test("capture is bounded before raster allocation", () => {
    assert.match(bootstrap, /MAX_CAPTURE_DIMENSION = 4096/);
    assert.match(bootstrap, /MAX_CAPTURE_PIXELS = 8 \* 1024 \* 1024/);
    assert.match(bootstrap, /Math\.sqrt\(MAX_CAPTURE_PIXELS \/ \(width \* height\)\)/);
    assert.match(bootstrap, /canvas\.width = width/);
    assert.match(bootstrap, /canvas\.height = height/);
});

test("responsive Mermaid info SVGs measure live layout instead of collapsing to 1x1", () => {
    assert.equal(mermaidBrowserAcceptance.includes('if (name === "info")'), true);
    assert.equal(mermaidBrowserAcceptance.includes('svg.getAttribute("width") !== "100%"'), true);
    assert.equal(mermaidBrowserAcceptance.includes("max-width:\\s*400px"), true);
    assert.equal(mermaidBrowserAcceptance.includes("does not emit a viewBox"), true);

    assert.match(bootstrap, /const staticWidth = parsePositiveDimension\(svg\.getAttribute\("width"\)\) \?\? viewBox\?\.width/);
    assert.match(bootstrap, /const staticHeight = parsePositiveDimension\(svg\.getAttribute\("height"\)\) \?\? viewBox\?\.height/);
    assert.match(bootstrap, /await measureSvgDimensions\(svg, signal\)/);
    assert.match(bootstrap, /document\.importNode\(svg, true\)/);
    assert.match(bootstrap, /wrapper\.style\.width = `\$\{MAX_CAPTURE_DIMENSION\}px`/);
    assert.match(bootstrap, /measured\.getBoundingClientRect\(\)/);
    assert.match(bootstrap, /renderer SVG has no measurable layout bounds/);
    assert.equal(bootstrap.includes("viewBox?.width ?? 1"), false);
    assert.equal(bootstrap.includes("viewBox?.height ?? 1"), false);
});

test("KaTeX capture reuses packaged KaTeX CSS and applies bounded host presentation settings", () => {
    assert.match(bootstrap, /import "katex\/dist\/katex\.min\.css"/);
    assert.match(bootstrap, /wrapper\.style\.color = safeHexColor\(config\.foreground\) \?\? "currentColor"/);
    assert.match(bootstrap, /\.katex-display[\s\S]*setProperty\("margin", "0"\)/);
    assert.match(bootstrap, /config\.displayDensity === "COMPACT"/);
    assert.match(bootstrap, /setProperty\("line-height", "1\.1"\)/);
    assert.match(bootstrap, /#\[0-9a-fA-F\]\{3\}/);
    assert.equal(bootstrap.includes("renderToString"), false);
    assert.equal(bootstrap.includes("mermaid.render"), false);

    const rootLock = packageLock.packages?.[""];
    assert.equal(
        rootLock?.dependencies?.katex,
        packageJson.dependencies?.katex,
        "package-lock root KaTeX declaration must match package.json",
    );
    assert.equal(
        rootLock?.dependencies?.mermaid,
        packageJson.dependencies?.mermaid,
        "package-lock root Mermaid declaration must match package.json",
    );
    assert.equal(packageJson.overrides?.mermaid?.katex, "$katex");

    const katexPackages = Object.entries(packageLock.packages ?? {})
        .filter(([location]) => location === "node_modules/katex" || location.endsWith("/node_modules/katex"));
    assert.deepEqual(
        katexPackages.map(([location]) => location),
        ["node_modules/katex"],
        "renderer dependency graph must resolve one shared top-level KaTeX installation",
    );
    assert.equal(
        typeof katexPackages[0]?.[1]?.version,
        "string",
        "resolved KaTeX package must expose a version",
    );
    assert.notEqual(
        katexPackages[0][1].version.length,
        0,
        "resolved KaTeX package version must not be empty",
    );
});

test("capture adds no ambient transport or mutation authority", () => {
    for (const forbidden of ["fetch(", "XMLHttpRequest", "WebSocket", "document.write", "localStorage", "sessionStorage"]) {
        assert.equal(bootstrap.includes(forbidden), false, `capture contains forbidden authority: ${forbidden}`);
    }
});

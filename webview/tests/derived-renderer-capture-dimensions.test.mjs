import assert from "node:assert/strict";
import {mkdtemp, rm} from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import test from "node:test";
import {pathToFileURL} from "node:url";
import {compileTypeScriptFixtures} from "./typescript-cli.mjs";

const tempRoot = await mkdtemp(path.join(os.tmpdir(), "markflow-capture-dimensions-"));
test.after(async () => rm(tempRoot, {recursive: true, force: true}));
await compileTypeScriptFixtures({
    sourceNames: ["derived-renderer-capture-dimensions.ts"],
    outDir: tempRoot
});
const {boundedDimensions, MAX_CAPTURE_DIMENSION, MAX_CAPTURE_PIXELS} =
    await import(pathToFileURL(path.join(tempRoot, "derived-renderer-capture-dimensions.js")).href);

const assertBudget = ({width, height}) => {
    assert.ok(Number.isInteger(width) && width >= 1 && width <= MAX_CAPTURE_DIMENSION);
    assert.ok(Number.isInteger(height) && height >= 1 && height <= MAX_CAPTURE_DIMENSION);
    assert.ok(width * height <= MAX_CAPTURE_PIXELS, `${width} x ${height} exceeds raster budget`);
};

test("square capture respects the actual integer area after rounding", () => {
    const dimensions = boundedDimensions(4096, 4096);
    assert.deepEqual(dimensions, {width: 2896, height: 2896});
    assertBudget(dimensions);
});

test("Mermaid 13 xychart-beta 4097x4096 boundary rounds inward under pixel cap", () => {
    const dimensions = boundedDimensions(4097, 4096);
    assert.deepEqual(dimensions, {width: 2896, height: 2895});
    assertBudget(dimensions);
});

test("non-square capture respects the actual integer area after rounding", () => {
    const dimensions = boundedDimensions(4000, 3000);
    assertBudget(dimensions);
    assert.ok(Math.abs(dimensions.width / dimensions.height - 4 / 3) < 0.001);
    assert.deepEqual(boundedDimensions(3000, 4000), {
        width: dimensions.height, height: dimensions.width
    });
});

test("ordinary and exact-boundary captures retain their previous dimensions", () => {
    for (const [width, height, expectedWidth, expectedHeight] of [
        [100, 100, 100, 100],
        [100.1, 200.2, 101, 201],
        [1920, 1080, 1920, 1080],
        [4096, 2048, 4096, 2048],
        [2048, 4096, 2048, 4096],
        [8192, 4096, 4096, 2048],
        [0.25, 0.5, 1, 1],
        [8192, 1, 4096, 1]
    ]) {
        const dimensions = boundedDimensions(width, height);
        assert.deepEqual(dimensions, {width: expectedWidth, height: expectedHeight});
        assertBudget(dimensions);
    }
});

test("threshold-adjacent and extreme finite dimensions always fit", () => {
    const axis = [
        Number.MIN_VALUE, 0.1, 1, 2, 100.25, 2047.99, 2048, 2048.01,
        2896.99, 4095.9, 4096, 4096.1, 8192, 1e8, Number.MAX_VALUE
    ];
    for (const width of axis) {
        for (const height of axis) {
            assertBudget(boundedDimensions(width, height));
        }
    }
});

test("invalid dimensions fail before raster allocation", () => {
    for (const invalid of [0, -1, NaN, Infinity, -Infinity]) {
        assert.throws(() => boundedDimensions(invalid, 10), /invalid dimensions/);
        assert.throws(() => boundedDimensions(10, invalid), /invalid dimensions/);
    }
});

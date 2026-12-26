import assert from "node:assert/strict";
import {mkdtemp, rm} from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import test from "node:test";
import {pathToFileURL} from "node:url";
import {compileTypeScriptFixtures} from "./typescript-cli.mjs";

const tempRoot = await mkdtemp(path.join(os.tmpdir(), "markflow-renderer-deadline-"));
await compileTypeScriptFixtures({
    sourceNames: ["derived-renderer-service.ts", "derived-renderer-capture-deadline.ts"],
    outDir: tempRoot,
    target: "ES2023"
});
const {DerivedRendererService} = await import(pathToFileURL(path.join(tempRoot, "derived-renderer-service.js")).href);
const {awaitCaptureStage, awaitSharedCaptureReadiness, captureWithinDeadline, SharedCaptureReadiness} = await import(pathToFileURL(path.join(tempRoot, "derived-renderer-capture-deadline.js")).href);

test.after(async () => rm(tempRoot, {recursive: true, force: true}));

const deferred = () => {
    let resolve, reject;
    const promise = new Promise((res, rej) => { resolve = res; reject = rej; });
    return {promise, resolve, reject};
};
const artifact = (source = "ok") => ({content: `<svg>${source}</svg>`, mediaType: "image/svg+xml"});
const flush = async () => { for (let i = 0; i < 12; i++) await Promise.resolve(); };
// Advance a monotonic clock and timer tasks independently to model a blocked
// browser event loop whose Promise reactions run before overdue timer tasks.
const controlledTime = t => {
    let monotonic = 0;
    let nextRead;
    t.mock.timers.enable({apis: ["setTimeout"]});
    t.mock.method(performance, "now", () => {
        if (nextRead) {
            const notify = nextRead;
            nextRead = undefined;
            notify(monotonic);
        }
        return monotonic;
    });
    return {
        tick: ms => { monotonic += ms; t.mock.timers.tick(ms); },
        advanceWithoutTimerTask: ms => { monotonic += ms; },
        observeNextRead: () => new Promise(resolve => {
            assert.equal(nextRead, undefined, "only one outstanding clock observation");
            nextRead = resolve;
        })
    };
};
const instance = (backend, options = {}) => new DerivedRendererService({
    backends: {mermaid: {render: backend}, katex: {render: async () => ({content: "math", mediaType: "text/html"})}},
    timeoutMs: {mermaid: 10, katex: 10},
    queueWaitMs: {mermaid: 30, katex: 30},
    maxRetries: {mermaid: 0, katex: 0},
    maxQueuedPerKind: 4,
    ...options
});
const render = (service, source, signal, kind = "mermaid") => service.render({
    kind, source, config: {}, identity: {sourceGeneration: source, configGeneration: "c1"}, signal
});

test("queue wait does not consume the later request's execution budget", async t => {
    const clock = controlledTime(t);
    const firstGate = deferred(), secondGate = deferred();
    const starts = [];
    const service = instance(({source}) => {
        starts.push(source);
        return source === "first" ? firstGate.promise : secondGate.promise;
    });
    const first = render(service, "first");
    await flush();
    assert.deepEqual(starts, ["first"]);
    const second = render(service, "second");
    await flush();
    assert.deepEqual(starts, ["first"]);
    clock.tick(8);
    firstGate.resolve(artifact("first"));
    assert.equal((await first).status, "success");
    await flush();
    assert.deepEqual(starts, ["first", "second"]);
    clock.tick(5); // elapsed 13 since enqueue, only 5 since actual engine start
    secondGate.resolve(artifact("second"));
    assert.equal((await second).status, "success");
    service.dispose();
});

test("queue wait expires before execution and a later request still starts", async t => {
    const clock = controlledTime(t);
    const gate = deferred();
    const starts = [];
    const service = instance(({source}) => {
        starts.push(source);
        return source === "first" ? gate.promise : Promise.resolve(artifact(source));
    }, {queueWaitMs: {mermaid: 3}, timeoutMs: {mermaid: 20}});
    const first = render(service, "first");
    await flush();
    const queued = render(service, "queued");
    await flush();
    clock.tick(3);
    const expired = await queued;
    assert.equal(expired.code, "TIMEOUT");
    assert.equal(expired.message, "renderer queue wait timed out");
    assert.deepEqual(starts, ["first"]);
    gate.resolve(artifact("first"));
    assert.equal((await first).status, "success");
    assert.equal((await render(service, "later")).status, "success");
    assert.deepEqual(starts, ["first", "later"]);
    service.dispose();
});

test("expired queued waiter cannot be admitted by an earlier Promise handoff", async t => {
    const clock = controlledTime(t);
    const gate = deferred();
    const starts = [];
    const service = instance(({source}) => {
        starts.push(source);
        return source === "first" ? gate.promise : Promise.resolve(artifact(source));
    }, {queueWaitMs: {mermaid: 5}, timeoutMs: {mermaid: 20}});
    const first = render(service, "first");
    await flush();
    const expired = render(service, "expired");
    await flush();
    clock.advanceWithoutTimerTask(4);
    const fresh = render(service, "fresh");
    await flush();
    clock.advanceWithoutTimerTask(1); // exact first wait deadline; timers not executed
    gate.resolve(artifact("first"));
    assert.equal((await first).status, "success");
    const rejected = await expired;
    assert.equal(rejected.code, "TIMEOUT");
    assert.equal(rejected.message, "renderer queue wait timed out");
    assert.equal((await fresh).status, "success");
    assert.deepEqual(starts, ["first", "fresh"]);
    service.dispose();
});

test("expired execution admission does not start an engine microtask", {timeout: 1_000}, async t => {
    const clock = controlledTime(t);
    let engineStarts = 0;
    const service = instance(async () => { engineStarts++; return artifact("unexpected"); },
        {timeoutMs: {mermaid: 5}});
    // This immediate, uncached slot has no queue-wait clock. Observe its
    // admitted execution clock read itself, not an assumed number of yields.
    const admitted = clock.observeNextRead();
    const pending = render(service, "expired engine start");
    assert.equal(await admitted, 0);
    assert.equal(engineStarts, 0, "clock must be observed before backend invocation");
    clock.advanceWithoutTimerTask(5);
    assert.equal((await pending).code, "TIMEOUT");
    assert.equal(engineStarts, 0);
    service.dispose();
});

test("late actual engine settlement cannot outrun an overdue execution timer", async t => {
    const clock = controlledTime(t);
    const gate = deferred();
    const service = instance(() => gate.promise, {timeoutMs: {mermaid: 5}});
    const result = render(service, "late");
    await flush();
    clock.advanceWithoutTimerTask(5);
    gate.resolve(artifact("late"));
    assert.equal((await result).code, "TIMEOUT");
    service.dispose();
});

test("late backend rejection is a timeout when its timer task was delayed", async t => {
    const clock = controlledTime(t);
    const gate = deferred();
    const service = instance(() => gate.promise, {timeoutMs: {mermaid: 5}});
    const pending = render(service, "late error");
    await flush();
    clock.advanceWithoutTimerTask(5);
    gate.reject(new Error("backend failed after deadline"));
    assert.equal((await pending).code, "TIMEOUT");
    service.dispose();
});

test("explicit cancellation remains cancellation when the execution timer task is delayed", async t => {
    const clock = controlledTime(t);
    const gate = deferred();
    const service = instance(() => gate.promise, {timeoutMs: {mermaid: 5}});
    const controller = new AbortController();
    const pending = render(service, "cancel", controller.signal);
    await flush();
    clock.advanceWithoutTimerTask(5);
    controller.abort();
    assert.equal((await pending).code, "CANCELLED");
    gate.resolve(artifact("late"));
    service.dispose();
});

test("expired capture microtask does not begin optional capture work", async t => {
    const clock = controlledTime(t);
    const parent = new AbortController();
    let captureStarts = 0;
    const result = captureWithinDeadline(async () => { captureStarts++; return "unexpected"; }, parent.signal, 5);
    clock.advanceWithoutTimerTask(5);
    assert.equal(await result, null);
    assert.equal(captureStarts, 0);
});

test("late optional capture cannot outrun an overdue capture timer", async t => {
    const clock = controlledTime(t);
    const gate = deferred();
    const parent = new AbortController();
    let signal;
    const result = captureWithinDeadline(s => { signal = s; return gate.promise; }, parent.signal, 5);
    await flush();
    clock.advanceWithoutTimerTask(5);
    gate.resolve("late presentation");
    assert.equal(await result, null);
    assert.equal(signal.aborted, true);
});

test("noncooperative timed-out engine quarantines its slot until actual settlement", async t => {
    const clock = controlledTime(t);
    const gate = deferred();
    const starts = [];
    const service = instance(({source}) => {
        starts.push(source);
        return source === "held" ? gate.promise : Promise.resolve(artifact(source));
    }, {timeoutMs: {mermaid: 5}, queueWaitMs: {mermaid: 7}, maxRetries: {mermaid: 1}});
    const held = render(service, "held");
    await flush();
    clock.tick(5); // execution timeout, retry waits; original still running
    await flush();
    assert.deepEqual(starts, ["held"]);
    assert.equal((await render(service, "math", undefined, "katex")).status, "success");
    clock.tick(7);
    assert.equal((await held).code, "BACKEND_STALLED");
    assert.deepEqual(starts, ["held"]);
    gate.resolve(artifact("late"));
    await flush();
    assert.equal((await render(service, "later")).status, "success");
    assert.deepEqual(starts, ["held", "later"]);
    service.dispose();
});

test("bounded queue rejects excess admission and queued cancellation frees its place", {timeout: 1_000}, async t => {
    // Keep the clock frozen: explicit settlement/cancellation must complete independently of timer tasks.
    controlledTime(t);
    const gate = deferred();
    const starts = [];
    const service = instance(({source}) => {
        starts.push(source);
        return source === "active" ? gate.promise : Promise.resolve(artifact(source));
    }, {maxQueuedPerKind: 1});
    const active = render(service, "active");
    await flush();
    const controller = new AbortController();
    const queued = render(service, "cancelled", controller.signal);
    await flush();
    assert.equal((await render(service, "full")).code, "BACKEND_UNAVAILABLE");
    controller.abort();
    assert.equal((await queued).code, "CANCELLED");
    const replacement = render(service, "replacement");
    await flush();
    gate.resolve(artifact("active"));
    assert.equal((await active).status, "success");
    assert.equal((await replacement).status, "success");
    assert.deepEqual(starts, ["active", "replacement"]);
    service.dispose();
});

test("active cancellation settles promptly and subsequent waiting detects a stalled backend", async t => {
    const clock = controlledTime(t);
    const gate = deferred();
    const service = instance(() => gate.promise);
    const controller = new AbortController();
    const pending = render(service, "active", controller.signal);
    await flush();
    controller.abort();
    assert.equal((await pending).code, "CANCELLED");
    const later = render(service, "later");
    await flush();
    clock.tick(30);
    assert.equal((await later).code, "BACKEND_STALLED");
    gate.reject(new Error("late backend failure"));
    await flush();
    service.dispose();
});

test("capture completes before deadline and preserves the optional artifact", async t => {
    const clock = controlledTime(t);
    const gate = deferred();
    const parent = new AbortController();
    const pending = captureWithinDeadline(() => gate.promise, parent.signal, 5);
    await flush();
    clock.tick(4);
    gate.resolve("presentation");
    assert.equal(await pending, "presentation");
});

test("capture timeout aborts bounded stages even if the injected capture promise is held", async t => {
    const clock = controlledTime(t);
    const gate = deferred();
    const parent = new AbortController();
    let signal;
    const pending = captureWithinDeadline(s => { signal = s; return gate.promise; }, parent.signal, 5);
    await flush();
    clock.tick(5);
    assert.equal(await pending, null);
    assert.equal(signal.aborted, true);
    gate.resolve("late");
    await flush();
});

test("parent cancellation interrupts a pending stage and its cleanup, not the deadline clock", {timeout: 1_000}, async t => {
    // Keep the clock frozen: explicit settlement/cancellation must complete independently of timer tasks.
    controlledTime(t);
    const gate = deferred();
    const parent = new AbortController();
    let cleaned = false;
    const pending = captureWithinDeadline(async signal => {
        try { return await awaitCaptureStage(gate.promise, signal); }
        finally { cleaned = true; }
    }, parent.signal, 50);
    await flush();
    parent.abort();
    assert.equal(await pending, null);
    await flush();
    assert.equal(cleaned, true);
    gate.reject(new Error("late capture failure"));
    await flush();
});

test("fresh capture rejection returns no presentation and detaches parent cancellation", {timeout: 1_000}, async t => {
    controlledTime(t);
    const parent = new AbortController();
    let signal;
    const result = await captureWithinDeadline(async child => {
        signal = child;
        throw new Error("controlled capture rejection");
    }, parent.signal, 5);
    assert.equal(result, null);
    assert.equal(signal.aborted, false);
    parent.abort();
    assert.equal(signal.aborted, false, "completed capture must detach its parent listener");
});

test("parent abort between scheduling and capture invocation prevents work", {timeout: 1_000}, async t => {
    controlledTime(t);
    const parent = new AbortController();
    let calls = 0;
    const result = captureWithinDeadline(async () => { calls++; return "unexpected"; }, parent.signal, 5);
    parent.abort();
    assert.equal(await result, null);
    assert.equal(calls, 0);
});

test("already-cancelled capture does not start its work", async () => {
    const parent = new AbortController();
    parent.abort();
    let calls = 0;
    const result = await captureWithinDeadline(async () => { calls += 1; return "unexpected"; }, parent.signal, 5);
    assert.equal(result, null);
    assert.equal(calls, 0);
});

const countedReadiness = () => {
    const readiness = deferred();
    const directThen = readiness.promise.then.bind(readiness.promise);
    let reactions = 0;
    readiness.promise.then = (...callbacks) => { reactions++; return directThen(...callbacks); };
    return {...readiness, reactions: () => reactions};
};

test("cancelled shared readiness subscribers are removed while one underlying reaction remains", async () => {
    const readiness = countedReadiness();
    const gate = new SharedCaptureReadiness(readiness.promise);
    for (let i = 0; i < 12; i++) {
        const controller = new AbortController();
        const pending = gate.wait(controller.signal);
        assert.equal(gate.pendingSubscriberCount, 1);
        controller.abort();
        await assert.rejects(pending);
        assert.equal(gate.pendingSubscriberCount, 0);
    }
    assert.equal(readiness.reactions(), 1);
    const next = gate.wait(new AbortController().signal);
    assert.equal(gate.pendingSubscriberCount, 1);
    readiness.resolve();
    await next;
    assert.equal(gate.pendingSubscriberCount, 0);
    await gate.wait(new AbortController().signal);
    assert.equal(readiness.reactions(), 1);
});

test("one native readiness Promise gets one gate across capture cancellations; new readiness is independent", async () => {
    const readiness = countedReadiness();
    for (let i = 0; i < 12; i++) {
        const controller = new AbortController();
        const pending = awaitSharedCaptureReadiness(readiness.promise, controller.signal);
        controller.abort();
        await assert.rejects(pending);
    }
    assert.equal(readiness.reactions(), 1);
    const newReadiness = countedReadiness();
    const next = awaitSharedCaptureReadiness(newReadiness.promise, new AbortController().signal);
    assert.equal(newReadiness.reactions(), 1);
    newReadiness.resolve();
    await next;
    const original = awaitSharedCaptureReadiness(readiness.promise, new AbortController().signal);
    readiness.reject(new Error("synthetic old readiness failure"));
    await assert.rejects(original, /renderer readiness failed/);
    assert.equal(readiness.reactions(), 1);
});

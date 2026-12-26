/** Bounded optional presentation capture; the renderer artifact itself remains independent. */
export const throwIfCaptureAborted = (signal: AbortSignal): void => {
    if (!signal.aborted) return;
    const error = new Error("renderer capture was cancelled");
    error.name = "AbortError";
    throw error;
};

/** Wait on an asynchronous stage without leaving its caller waiting after cancellation. */
export const awaitCaptureStage = <T>(operation: Promise<T>, signal: AbortSignal): Promise<T> =>
    new Promise((resolve, reject) => {
        const cleanup = () => signal.removeEventListener("abort", onAbort);
        const onAbort = () => {
            cleanup();
            reject(new Error("renderer capture was cancelled"));
        };
        // Attach both handlers even if already cancelled; late failures must be inert.
        operation.then(
            value => { cleanup(); if (signal.aborted) onAbort(); else resolve(value); },
            error => { cleanup(); reject(error); }
        );
        if (signal.aborted) onAbort();
        else signal.addEventListener("abort", onAbort, {once: true});
    });

/**
 * A shared readiness Promise (document.fonts.ready) may stay unsettled across capture requests.
 * One underlying reaction, with cancellable subscribers, avoids attaching a retained Promise
 * reaction for every timed-out capture. No font data or completed artifact is cached here.
 */
export class SharedCaptureReadiness {
    private state: "pending" | "ready" | "failed" = "pending";
    private readonly subscribers = new Set<() => void>();

    constructor(readiness: Promise<unknown>) {
        void readiness.then(() => this.complete("ready"), () => this.complete("failed"));
    }

    public get pendingSubscriberCount(): number {
        return this.subscribers.size;
    }

    public wait(signal: AbortSignal): Promise<void> {
        if (signal.aborted) return Promise.reject(new Error("renderer readiness wait cancelled"));
        if (this.state === "ready") return Promise.resolve();
        if (this.state === "failed") return Promise.reject(new Error("renderer readiness failed"));
        return new Promise((resolve, reject) => {
            const cleanup = () => {
                this.subscribers.delete(settle);
                signal.removeEventListener("abort", onAbort);
            };
            const onAbort = () => {
                cleanup();
                reject(new Error("renderer readiness wait cancelled"));
            };
            const settle = () => {
                cleanup();
                if (signal.aborted) reject(new Error("renderer readiness wait cancelled"));
                else if (this.state === "ready") resolve();
                else reject(new Error("renderer readiness failed"));
            };
            this.subscribers.add(settle);
            signal.addEventListener("abort", onAbort, {once: true});
        });
    }

    private complete(state: "ready" | "failed"): void {
        this.state = state;
        for (const settle of this.subscribers) settle();
        this.subscribers.clear();
    }
}

// The native readiness Promise identity is the boundary: a new Promise gets its own gate.
const readinessGates = new WeakMap<Promise<unknown>, SharedCaptureReadiness>();

export const awaitSharedCaptureReadiness = (readiness: Promise<unknown>, signal: AbortSignal): Promise<void> => {
    if (signal.aborted) return Promise.reject(new Error("renderer readiness wait cancelled"));
    let gate = readinessGates.get(readiness);
    if (!gate) {
        gate = new SharedCaptureReadiness(readiness);
        readinessGates.set(readiness, gate);
    }
    return gate.wait(signal);
};

export const captureWithinDeadline = async <T>(
    capture: (signal: AbortSignal) => Promise<T>,
    parent: AbortSignal,
    timeoutMs: number
): Promise<T | null> => {
    if (parent.aborted) return null;
    const controller = new AbortController();
    const deadline = performance.now() + timeoutMs;
    const onAbort = () => controller.abort();
    parent.addEventListener("abort", onAbort, {once: true});
    const timer = setTimeout(onAbort, timeoutMs);
    try {
        const operation = Promise.resolve().then(() => {
            if (performance.now() >= deadline) onAbort();
            throwIfCaptureAborted(controller.signal);
            return capture(controller.signal);
        });
        const result = await awaitCaptureStage(operation, controller.signal);
        // An overdue timer may not run until after Promise delivery. A late
        // optional raster is not accepted just because its callback arrived first.
        if (parent.aborted || controller.signal.aborted || performance.now() >= deadline) {
            onAbort();
            return null;
        }
        return result;
    } catch {
        return null;
    } finally {
        clearTimeout(timer);
        parent.removeEventListener("abort", onAbort);
    }
};

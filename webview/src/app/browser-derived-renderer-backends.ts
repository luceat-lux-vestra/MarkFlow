import katex from "katex";
import {createMermaidPreviewConfig} from "./runtime-settings";
import type {MarkFlowRuntimeSettings} from "./types";
import {
    DerivedRendererBackendUnavailableError,
    DerivedRendererService,
    type DerivedRendererBackend,
    type DerivedRendererBackendRequest
} from "./derived-renderer-service";

type MermaidModule = typeof import("mermaid");
type ResolvedRuntimeSettings = Required<MarkFlowRuntimeSettings>;

export const mermaidDerivedRenderConfig = (
    runtimeSettings: ResolvedRuntimeSettings
): Readonly<Record<string, unknown>> => ({runtimeSettings});

export const katexDerivedRenderConfig = (
    displayMode: boolean
): Readonly<Record<string, unknown>> => ({displayMode});

class BrowserMermaidBackend implements DerivedRendererBackend {
    private modulePromise: Promise<MermaidModule> | null = null;
    private elkLayoutsRegistered = false;
    private elkRegistrationPromise: Promise<void> | null = null;
    private renderSequence = 0;

    // DerivedRendererService serializes each backend through actual engine settlement.
    public async render(request: DerivedRendererBackendRequest) {
        throwIfAborted(request.signal);
        const runtimeSettings = requireRuntimeSettings(request.config);
        let module: MermaidModule;
        try {
            this.modulePromise ??= import("mermaid");
            module = await this.modulePromise;
        } catch {
            this.modulePromise = null;
            throw new DerivedRendererBackendUnavailableError();
        }
        throwIfAborted(request.signal);

        const mermaid = module.default;
        await this.registerOptionalElkLayouts(mermaid);
        throwIfAborted(request.signal);
        mermaid.initialize(
            createMermaidPreviewConfig(runtimeSettings, optionalPresentationWidth(request.config))
        );
        const output = await mermaid.render(`markflow-derived-mermaid-${++this.renderSequence}`, request.source);
        throwIfAborted(request.signal);
        return {mediaType: "image/svg+xml" as const, content: output.svg};
    }

    private async registerOptionalElkLayouts(mermaid: MermaidModule["default"]): Promise<void> {
        if (this.elkLayoutsRegistered) return;
        // @mermaid-js/layout-elk's default export is a tiny loader manifest; its
        // loadElkEngine() lazily imports the 1.44 MB adapter-*.js chunk only when a
        // diagram actually selects an ELK layout. Keep registration best-effort so
        // an optional ELK load failure never disables core Dagre Mermaid rendering.
        try {
            this.elkRegistrationPromise ??= (async () => {
                const elkLayout = await import("@mermaid-js/layout-elk");
                mermaid.registerLayoutLoaders(elkLayout.default);
                this.elkLayoutsRegistered = true;
            })();
            await this.elkRegistrationPromise;
        } catch {
            this.elkRegistrationPromise = null;
        }
    }
}

class BrowserKatexBackend implements DerivedRendererBackend {
    public async render(request: DerivedRendererBackendRequest) {
        throwIfAborted(request.signal);
        const displayMode = request.config.displayMode === true;
        const content = katex.renderToString(request.source, {
            throwOnError: false,
            trust: false,
            displayMode
        });
        throwIfAborted(request.signal);
        return {mediaType: "text/html" as const, content};
    }
}

export const createBrowserDerivedRendererService = (): DerivedRendererService =>
    new DerivedRendererService({
        backends: {
            mermaid: new BrowserMermaidBackend(),
            katex: new BrowserKatexBackend()
        },
        timeoutMs: {mermaid: 8_000, katex: 3_000},
        maxRetries: {mermaid: 1, katex: 0},
        maxCacheEntries: 64
    });

const optionalPresentationWidth = (config: Readonly<Record<string, unknown>>): number | undefined => {
    const width = config.presentationWidthPx;
    if (width === undefined) return undefined;
    if (typeof width !== "number" || !Number.isInteger(width) || width <= 0) {
        throw new Error("invalid Mermaid presentation width");
    }
    return width;
};

const requireRuntimeSettings = (config: Readonly<Record<string, unknown>>): ResolvedRuntimeSettings => {
    const runtimeSettings = config.runtimeSettings;
    if (!runtimeSettings || typeof runtimeSettings !== "object") {
        throw new Error("missing Mermaid runtime settings");
    }
    return runtimeSettings as ResolvedRuntimeSettings;
};

const throwIfAborted = (signal: AbortSignal): void => {
    if (!signal.aborted) return;
    const error = new Error("renderer request aborted");
    error.name = "AbortError";
    throw error;
};

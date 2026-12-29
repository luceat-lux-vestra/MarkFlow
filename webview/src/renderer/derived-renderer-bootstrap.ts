import "katex/dist/katex.min.css";
import {boundedDimensions, MAX_CAPTURE_DIMENSION} from "../app/derived-renderer-capture-dimensions";
import {createBrowserDerivedRendererService} from "../app/browser-derived-renderer-backends";
import type {DerivedRenderResult, DerivedRendererKind} from "../app/derived-renderer-service";
import {awaitSharedCaptureReadiness, captureWithinDeadline, throwIfCaptureAborted} from "../app/derived-renderer-capture-deadline";

const rendererService = createBrowserDerivedRendererService();
const activeControllers = new Map<string, AbortController>();

const MAX_ACTIVE_RENDER_REQUESTS = 64;
const CAPTURE_TIMEOUT_MS = 5_000;

type HostWindow = Window & {
    __markflowDerivedRendererHostReady?: () => void;
    __markflowDerivedRendererReady?: () => void;
    __markflowDerivedRendererResult?: (raw: string) => void;
    __markflowDerivedRendererRenderBase64?: (encoded: string) => void;
    __markflowDerivedRendererCancel?: (requestId: string) => void;
};

type WireRequest = {
    requestId: string;
    kind: DerivedRendererKind;
    source: string;
    configJson: string;
    sourceGeneration: string;
    configGeneration: string;
};

type PresentationCapture = {
    mediaType: "image/png";
    contentBase64: string;
    width: number;
    height: number;
};

const host = window as HostWindow;

const send = (payload: Record<string, unknown>) => {
    host.__markflowDerivedRendererResult?.(JSON.stringify(payload));
};

const failure = (request: Partial<WireRequest>, code: string, retryable: boolean, message: string) => {
    send({
        type: "failure",
        requestId: request.requestId ?? "",
        status: "failure",
        kind: request.kind ?? null,
        sourceGeneration: request.sourceGeneration ?? "",
        configGeneration: request.configGeneration ?? "",
        code,
        retryable,
        message
    });
};

const emitResult = async (
    request: WireRequest,
    config: Readonly<Record<string, unknown>>,
    result: DerivedRenderResult,
    controller: AbortController
) => {
    const isCurrent = () => !controller.signal.aborted && activeControllers.get(request.requestId) === controller;
    if (!isCurrent()) return;
    if (result.status === "success") {
        const presentation = await captureWithinDeadline(
            signal => captureForNativePresentation(request.kind, config, result, signal),
            controller.signal,
            CAPTURE_TIMEOUT_MS
        );
        if (!isCurrent()) return;
        send({
            type: "result",
            requestId: request.requestId,
            status: "success",
            kind: result.kind,
            sourceGeneration: result.identity.sourceGeneration,
            configGeneration: result.identity.configGeneration,
            mediaType: result.mediaType,
            content: result.content,
            presentationMediaType: presentation?.mediaType ?? null,
            presentationContentBase64: presentation?.contentBase64 ?? null,
            presentationWidth: presentation?.width ?? null,
            presentationHeight: presentation?.height ?? null
        });
        return;
    }

    send({
        type: "failure",
        requestId: request.requestId,
        status: "failure",
        kind: result.kind,
        sourceGeneration: result.identity.sourceGeneration,
        configGeneration: result.identity.configGeneration,
        code: result.code,
        retryable: result.retryable,
        message: result.message
    });
};

const captureForNativePresentation = async (
    kind: DerivedRendererKind,
    config: Readonly<Record<string, unknown>>,
    result: Extract<DerivedRenderResult, {status: "success"}>,
    signal: AbortSignal
): Promise<PresentationCapture> => {
    throwIfCaptureAborted(signal);
    if (kind === "mermaid" && result.mediaType === "image/svg+xml") {
        return captureSvg(result.content, signal);
    }
    if (kind === "katex" && result.mediaType === "text/html") {
        return captureKatex(result.content, config, signal);
    }
    throw new Error("unsupported native presentation artifact");
};

// Mermaid 12.4.1 emits each Gantt time axis as a direct grid group with tick
// text and lines. Keep the raw engine artifact, grid and task geometry intact:
// suppress only horizontally colliding date text in the native raster copy.
const ganttDateAxes = (svg: Element): SVGTextElement[][] =>
    [...svg.querySelectorAll(":scope > g.grid")].map(
        grid => [...grid.querySelectorAll<SVGTextElement>(":scope > g.tick > text")]
    );

type GanttDateInterval = Readonly<{index: number; left: number; right: number}>;

const isVisibleGanttDateLabel = (label: SVGTextElement): boolean => {
    const style = getComputedStyle(label);
    return style.visibility === "visible" && style.display !== "none";
};

const isMeasurableGanttDateInterval = (left: number, right: number): boolean =>
    Number.isFinite(left) && Number.isFinite(right) && right > left;

const measureGanttDateLabel = (label: SVGTextElement, index: number): GanttDateInterval[] => {
    if (!isVisibleGanttDateLabel(label)) return [];
    const {left, right} = label.getBoundingClientRect();
    if (!isMeasurableGanttDateInterval(left, right)) return [];
    return [{index, left, right}];
};

const hideCollidingAxisDateLabels = (original: SVGTextElement[], measured: SVGTextElement[]): void => {
    const intervals = measured.flatMap(measureGanttDateLabel);
    // Earliest-finishing interval scheduling retains a maximum number of
    // non-overlapping labels without moving any tick. Each omitted interval
    // intersects one retained interval.
    intervals.sort((a, b) => a.right - b.right || a.index - b.index);
    let lastRight = -Infinity;
    for (const interval of intervals) {
        if (interval.left >= lastRight) lastRight = interval.right;
        else original[interval.index].style.setProperty("visibility", "hidden", "important");
    }
};

// CSS-connected page fonts remain available even in a closed shadow tree,
// unlike the standalone SVG image. Suspend only enabled document-level
// styles during the synchronous geometry read. No await occurs while styles
// are suspended; the SVG's own shadow styles remain active.
const withoutDocumentStyles = (measure: () => void): void => {
    const enabled = [...new Set([...document.styleSheets, ...document.adoptedStyleSheets])]
        .filter(sheet => !sheet.disabled);
    try {
        for (const sheet of enabled) sheet.disabled = true;
        measure();
    } finally {
        for (const sheet of enabled) sheet.disabled = false;
    }
};

const withGanttDateMeasurement = async (
    svg: Element, width: number, signal: AbortSignal, apply: (measured: Element) => void
): Promise<void> => {
    throwIfCaptureAborted(signal);

    // A standalone SVG image does not inherit renderer-page selectors or text
    // styling. Use an isolated shadow tree and reset the host's inherited
    // properties, preserving the SVG's internal styles and UA defaults.
    // Opacity avoids painting without making each label invisible to measurement.
    const wrapper = document.createElement("div");
    wrapper.style.cssText = `
        all: initial !important; direction: ltr !important; unicode-bidi: normal !important;
        position: fixed !important; left: -100000px !important; top: 0 !important;
        width: ${width}px !important; opacity: 0 !important; pointer-events: none !important`;
    const measured = document.importNode(svg, true);
    wrapper.attachShadow({mode: "closed"}).appendChild(measured);
    document.body.appendChild(wrapper);
    try {
        // A synchronous geometry read forces CSS layout and discovers used
        // fonts before readiness. The later label geometry reads force layout
        // again; no animation frame is needed in an off-screen renderer.
        measured.getBoundingClientRect();
        await awaitSharedCaptureReadiness(document.fonts.ready, signal);
        throwIfCaptureAborted(signal);
        withoutDocumentStyles(() => apply(measured));
    } finally {
        wrapper.remove();
    }
};

const hideCollidingGanttDateLabels = async (
    svg: Element, width: number, signal: AbortSignal
): Promise<void> => {
    if (svg.getAttribute("aria-roledescription") !== "gantt") return;
    const axes = ganttDateAxes(svg);
    if (axes.every(labels => labels.length < 2)) return;
    await withGanttDateMeasurement(svg, width, signal, measured => {
        ganttDateAxes(measured).forEach((labels, axisIndex) => hideCollidingAxisDateLabels(axes[axisIndex], labels));
    });
};

const captureSvg = async (source: string, signal: AbortSignal): Promise<PresentationCapture> => {
    throwIfCaptureAborted(signal);
    const parsed = new DOMParser().parseFromString(source, "image/svg+xml");
    const svg = parsed.documentElement;
    if (svg.localName !== "svg" || parsed.querySelector("parsererror")) {
        throw new Error("renderer SVG could not be parsed");
    }

    const viewBox = parseViewBox(svg.getAttribute("viewBox"));
    const staticWidth = parsePositiveDimension(svg.getAttribute("width")) ?? viewBox?.width;
    const staticHeight = parsePositiveDimension(svg.getAttribute("height")) ?? viewBox?.height;
    const rawDimensions = staticWidth != null && staticHeight != null
        ? {width: staticWidth, height: staticHeight}
        : await measureSvgDimensions(svg, signal);
    const dimensions = boundedDimensions(rawDimensions.width, rawDimensions.height);
    svg.setAttribute("width", String(dimensions.width));
    svg.setAttribute("height", String(dimensions.height));
    await hideCollidingGanttDateLabels(svg, dimensions.width, signal);

    const serialized = new XMLSerializer().serializeToString(svg);
    return rasterizeSvg(serialized, dimensions.width, dimensions.height, signal);
};

const measureSvgDimensions = async (svg: Element, signal: AbortSignal): Promise<{width: number; height: number}> => {
    throwIfCaptureAborted(signal);
    const wrapper = document.createElement("div");
    wrapper.style.position = "fixed";
    wrapper.style.left = "-100000px";
    wrapper.style.top = "0";
    wrapper.style.width = `${MAX_CAPTURE_DIMENSION}px`;
    wrapper.style.height = "auto";
    wrapper.style.visibility = "hidden";
    wrapper.style.pointerEvents = "none";

    const measured = document.importNode(svg, true);
    wrapper.appendChild(measured);
    document.body.appendChild(wrapper);
    try {
        await awaitSharedCaptureReadiness(document.fonts.ready, signal);
        await nextAnimationFrame(signal);
        throwIfCaptureAborted(signal);
        const rect = measured.getBoundingClientRect();
        if (!Number.isFinite(rect.width) || !Number.isFinite(rect.height) ||
            !(rect.width > 0) || !(rect.height > 0)) {
            throw new Error("renderer SVG has no measurable layout bounds");
        }
        return {width: rect.width, height: rect.height};
    } finally {
        wrapper.remove();
    }
};

const captureKatex = async (
    source: string,
    config: Readonly<Record<string, unknown>>,
    signal: AbortSignal
): Promise<PresentationCapture> => {
    throwIfCaptureAborted(signal);
    const wrapper = document.createElement("div");
    wrapper.style.position = "fixed";
    wrapper.style.left = "-100000px";
    wrapper.style.top = "0";
    wrapper.style.display = "inline-block";
    wrapper.style.width = "max-content";
    wrapper.style.maxWidth = "none";
    wrapper.style.background = "transparent";
    wrapper.style.color = safeHexColor(config.foreground) ?? "currentColor";
    const baseFontSizePx = finiteNumber(config.baseFontSizePx);
    if (baseFontSizePx != null) wrapper.style.fontSize = `${Math.min(Math.max(baseFontSizePx, 8), 96)}px`;
    wrapper.innerHTML = source;

    // #554: Strip KaTeX's outer .katex-display vertical margin (1em 0) so the PNG raster
    // captures tight formula bounds; the native host block inlay owns vertical rhythm and centering.
    for (const displayEl of wrapper.querySelectorAll<HTMLElement>(".katex-display")) {
        displayEl.style.setProperty("margin", "0");
    }
    if (config.displayDensity === "COMPACT") {
        for (const katexEl of wrapper.querySelectorAll<HTMLElement>(".katex")) {
            katexEl.style.setProperty("line-height", "1.1");
        }
    }

    document.body.appendChild(wrapper);
    try {
        await awaitSharedCaptureReadiness(document.fonts.ready, signal);
        await nextAnimationFrame(signal);
        throwIfCaptureAborted(signal);
        const rect = wrapper.getBoundingClientRect();
        if (!(rect.width > 0) || !(rect.height > 0)) {
            throw new Error("KaTeX capture has no layout bounds");
        }
        const dimensions = boundedDimensions(rect.width, rect.height);
        const styledClone = cloneWithComputedStyles(wrapper);
        styledClone.style.position = "static";
        styledClone.style.left = "auto";
        styledClone.style.top = "auto";
        styledClone.style.margin = "0";
        styledClone.style.width = `${rect.width}px`;
        styledClone.style.height = `${rect.height}px`;
        const xhtml = new XMLSerializer().serializeToString(styledClone);
        const foreignObjectSvg = [
            `<svg xmlns="http://www.w3.org/2000/svg" width="${dimensions.width}" height="${dimensions.height}" viewBox="0 0 ${rect.width} ${rect.height}">`,
            `<foreignObject x="0" y="0" width="${rect.width}" height="${rect.height}">`,
            xhtml,
            "</foreignObject></svg>"
        ].join("");
        return rasterizeSvg(foreignObjectSvg, dimensions.width, dimensions.height, signal);
    } finally {
        wrapper.remove();
    }
};

const cloneWithComputedStyles = (source: HTMLElement): HTMLElement => {
    const clone = source.cloneNode(false) as HTMLElement;
    copyComputedStyle(source, clone);
    for (const child of source.childNodes) {
        if (child instanceof HTMLElement) {
            clone.appendChild(cloneWithComputedStyles(child));
        } else if (child instanceof SVGElement) {
            clone.appendChild(child.cloneNode(true));
        } else {
            clone.appendChild(child.cloneNode(true));
        }
    }
    return clone;
};

const copyComputedStyle = (source: Element, target: HTMLElement) => {
    const style = getComputedStyle(source);
    for (const property of style) {
        target.style.setProperty(property, style.getPropertyValue(property), style.getPropertyPriority(property));
    }
};

const rasterizeSvg = async (
    source: string, width: number, height: number, signal: AbortSignal
): Promise<PresentationCapture> => {
    throwIfCaptureAborted(signal);
    const image = new Image();
    image.decoding = "sync";
    await loadImage(image, `data:image/svg+xml;charset=utf-8,${encodeURIComponent(source)}`, signal);
    throwIfCaptureAborted(signal);

    const canvas = document.createElement("canvas");
    canvas.width = width;
    canvas.height = height;
    const context = canvas.getContext("2d", {alpha: true});
    if (!context) throw new Error("2D capture context unavailable");
    context.clearRect(0, 0, width, height);
    context.drawImage(image, 0, 0, width, height);
    const dataUrl = canvas.toDataURL("image/png");
    const comma = dataUrl.indexOf(",");
    if (comma < 0) throw new Error("PNG capture encoding failed");
    return {
        mediaType: "image/png",
        contentBase64: dataUrl.slice(comma + 1),
        width,
        height
    };
};

const loadImage = (image: HTMLImageElement, source: string, signal: AbortSignal): Promise<void> =>
    new Promise((resolve, reject) => {
        const cleanup = () => {
            image.onload = null;
            image.onerror = null;
            signal.removeEventListener("abort", onAbort);
        };
        const onAbort = () => {
            cleanup();
            image.removeAttribute("src");
            reject(new Error("native presentation image load cancelled"));
        };
        image.onload = () => { cleanup(); resolve(); };
        image.onerror = () => { cleanup(); reject(new Error("native presentation image load failed")); };
        if (signal.aborted) onAbort();
        else {
            signal.addEventListener("abort", onAbort, {once: true});
            try {
                image.src = source;
            } catch (error) {
                cleanup();
                reject(error);
            }
        }
    });

const nextAnimationFrame = (signal: AbortSignal): Promise<void> =>
    new Promise((resolve, reject) => {
        if (signal.aborted) {
            reject(new Error("renderer layout wait cancelled"));
            return;
        }
        const onAbort = () => {
            cancelAnimationFrame(frameId);
            signal.removeEventListener("abort", onAbort);
            reject(new Error("renderer layout wait cancelled"));
        };
        const frameId = requestAnimationFrame(() => {
            signal.removeEventListener("abort", onAbort);
            resolve();
        });
        signal.addEventListener("abort", onAbort, {once: true});
    });


const parsePositiveDimension = (raw: string | null): number | null => {
    if (!raw || raw.trim().endsWith("%")) return null;
    const parsed = Number.parseFloat(raw);
    return Number.isFinite(parsed) && parsed > 0 ? parsed : null;
};

const parseViewBox = (raw: string | null): {width: number; height: number} | null => {
    if (!raw) return null;
    const values = raw.trim().split(/[\s,]+/).map(Number);
    if (values.length !== 4 || values.some((value) => !Number.isFinite(value))) return null;
    const width = values[2];
    const height = values[3];
    return width > 0 && height > 0 ? {width, height} : null;
};

const finiteNumber = (value: unknown): number | null =>
    typeof value === "number" && Number.isFinite(value) ? value : null;

const safeHexColor = (value: unknown): string | null =>
    typeof value === "string" && /^(?:#[0-9a-fA-F]{3}|#[0-9a-fA-F]{6}|#[0-9a-fA-F]{8})$/.test(value)
        ? value
        : null;

const decodeWireRequest = (encoded: string): WireRequest => {
    const bytes = Uint8Array.from(atob(encoded), (value) => value.charCodeAt(0));
    const raw = new TextDecoder().decode(bytes);
    const parsed = JSON.parse(raw) as Partial<WireRequest>;
    if (!parsed.requestId || (parsed.kind !== "mermaid" && parsed.kind !== "katex")) {
        throw new Error("invalid renderer request envelope");
    }
    if (typeof parsed.source !== "string" || typeof parsed.configJson !== "string") {
        throw new Error("invalid renderer request payload");
    }
    if (!parsed.sourceGeneration || !parsed.configGeneration) {
        throw new Error("invalid renderer request identity");
    }
    return parsed as WireRequest;
};

host.__markflowDerivedRendererRenderBase64 = (encoded: string) => {
    let request: WireRequest;
    try {
        request = decodeWireRequest(encoded);
    } catch {
        failure({}, "INVALID_REQUEST", false, "renderer request envelope was rejected");
        return;
    }

    let config: Readonly<Record<string, unknown>>;
    try {
        const parsed = JSON.parse(request.configJson) as unknown;
        if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
            throw new Error("renderer config must be an object");
        }
        config = parsed as Readonly<Record<string, unknown>>;
    } catch {
        failure(request, "INVALID_REQUEST", false, "renderer config was rejected");
        return;
    }

    const previous = activeControllers.get(request.requestId);
    if (!previous && activeControllers.size >= MAX_ACTIVE_RENDER_REQUESTS) {
        failure(request, "BACKEND_UNAVAILABLE", true, "renderer request admission reached its configured bound");
        return;
    }
    previous?.abort();
    const controller = new AbortController();
    activeControllers.set(request.requestId, controller);

    void rendererService.render({
        kind: request.kind,
        source: request.source,
        config,
        identity: {
            sourceGeneration: request.sourceGeneration,
            configGeneration: request.configGeneration
        },
        signal: controller.signal
    }).then(async (result) => {
        if (activeControllers.get(request.requestId) !== controller) return;
        await emitResult(request, config, result, controller);
        if (activeControllers.get(request.requestId) !== controller) return;
        activeControllers.delete(request.requestId);
    }).catch(() => {
        if (activeControllers.get(request.requestId) !== controller) return;
        activeControllers.delete(request.requestId);
        failure(request, "RENDER_FAILED", true, "renderer request failed");
    });
};

host.__markflowDerivedRendererCancel = (requestId: string) => {
    activeControllers.get(requestId)?.abort();
    activeControllers.delete(requestId);
};

host.__markflowDerivedRendererHostReady = () => {
    host.__markflowDerivedRendererReady?.();
};

window.addEventListener("beforeunload", () => {
    for (const controller of activeControllers.values()) controller.abort();
    activeControllers.clear();
    rendererService.dispose();
});

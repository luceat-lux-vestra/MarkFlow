import {resolveRuntimeSettings} from "../src/app/runtime-settings.ts";

const customGantt = `---
config:
  gantt:
    topAxis: true
---
gantt
    title Narrow dates
    dateFormat YYYY-MM-DD
    axisFormat %Y/%m/%d
    tickInterval 1day
    section Editor
    A :a, 2026-04-04, 10d
    B :b, 2026-04-08, 4d
`;

const ambientPageCss = `
    body > div[style*="-100000px"] { font: 1px monospace !important; }
    body > div[style*="-100000px"] g.grid g.tick text {
        font-size: 1px !important; font-family: monospace !important;
    }`;

type Dimensions = Readonly<{width: number; height: number}>;
type LabelObservation = Readonly<{text: string | null; left: number; right: number; visible: boolean}>;
type GanttObservation = Readonly<{original: LabelObservation[][]; shown: LabelObservation[][]}>;
type CaptureRunner = (name: string, source: string, width: number, pageCss?: string) => Promise<GanttObservation>;
type RenderBase64 = (encoded: string) => void;

type CaptureResponse = {
    requestId: string;
    status: string;
    code?: string;
    message?: string;
    content: string;
    presentationMediaType?: string | null;
    presentationContentBase64?: string | null;
    presentationWidth?: number | null;
    presentationHeight?: number | null;
};

type CaptureTestWindow = Window & {
    __markflowDerivedRendererResult?: (raw: string) => void;
    __markflowDerivedRendererRenderBase64?: RenderBase64;
};

const check: (condition: unknown, message: string) => asserts condition = (condition, message) => {
    if (!condition) throw new Error(message);
};

const axisLabels = (svg: Element): SVGTextElement[][] => [...svg.querySelectorAll(":scope > g.grid")].map(
    grid => [...grid.querySelectorAll<SVGTextElement>(":scope > g.tick > text")]
);

const parseSvg = (content: string): Element => {
    const documentSvg = new DOMParser().parseFromString(content, "image/svg+xml");
    check(documentSvg.documentElement.localName === "svg", "Native capture did not consume valid SVG");
    check(!documentSvg.querySelector("parsererror"), "Native capture did not consume valid SVG");
    return documentSvg.documentElement;
};

const observeLabel = (label: SVGTextElement): LabelObservation => {
    const {left, right, width: labelWidth} = label.getBoundingClientRect();
    const style = getComputedStyle(label);
    check(Number.isFinite(left) && Number.isFinite(right) && labelWidth > 0, "Unmeasurable date label");
    return {
        text: label.textContent,
        left, right,
        visible: style.visibility === "visible" && style.display !== "none"
    };
};

const measure = (svg: Element, {width, height}: Dimensions): LabelObservation[][] => {
    const wrapper = document.createElement("div");
    Object.assign(wrapper.style, {
        position: "fixed", left: "-100000px", top: "0",
        width: `${width}px`, height: `${height}px`, opacity: "0", pointerEvents: "none"
    });
    const live = document.importNode(svg, true);
    live.setAttribute("width", String(width));
    live.setAttribute("height", String(height));
    wrapper.appendChild(live);
    document.body.appendChild(wrapper);
    try {
        return axisLabels(live).map(labels => labels.map(observeLabel));
    } finally {
        wrapper.remove();
    }
};

const collisions = (labels: LabelObservation[]): boolean => {
    const visible = labels.filter(label => label.visible).sort((a, b) => a.left - b.left);
    return visible.some((label, i) => i > 0 && visible[i - 1].right > label.left);
};

const nonVisibilityStyles = (label: SVGTextElement) => [...label.style]
    .filter(property => property !== "visibility").sort()
    .map(property => [property, label.style.getPropertyValue(property), label.style.getPropertyPriority(property)]);

const verifyAndRestoreLabel = (original: SVGTextElement, actual: SVGTextElement, name: string): void => {
    check(original.textContent === actual.textContent, `${name}: date text changed`);
    check(JSON.stringify(nonVisibilityStyles(original)) === JSON.stringify(nonVisibilityStyles(actual)),
        `${name}: a non-visibility date style changed`);
    // Only the raster presentation's date visibility may differ.
    const style = original.getAttribute("style");
    if (style !== null) actual.setAttribute("style", style);
    else actual.removeAttribute("style");
};

const verifyOnlyLabelsChanged = (raw: Element, captured: Element, name: string): void => {
    const original = axisLabels(raw);
    const modified = axisLabels(captured);
    check(original.length === modified.length, `${name}: axis count changed`);
    for (const [axis, labels] of original.entries()) {
        check(labels.length === modified[axis].length, `${name}: tick label count changed`);
        labels.forEach((label, index) => verifyAndRestoreLabel(label, modified[axis][index], name));
    }
    for (const svg of [raw, captured]) {
        svg.removeAttribute("width");
        svg.removeAttribute("height");
    }
    const serializer = new XMLSerializer();
    check(serializer.serializeToString(raw) === serializer.serializeToString(captured),
        `${name}: non-label native raster SVG changed (grid, task bars, other text or geometry)`);
};

const withPageStyle = async <T>(pageCss: string | undefined, action: () => Promise<T>): Promise<T> => {
    if (!pageCss) return action();
    const style = document.createElement("style");
    style.textContent = pageCss;
    document.head.appendChild(style);
    try {
        return await action();
    } finally {
        style.remove();
    }
};

const requestNativeCapture = (
    host: CaptureTestWindow, render: RenderBase64, requestId: string, name: string,
    source: string, width: number, pageCss?: string
): Promise<CaptureResponse> => {
    const request = JSON.stringify({
        requestId, kind: "mermaid", source,
        sourceGeneration: name, configGeneration: String(width),
        configJson: JSON.stringify({
            runtimeSettings: resolveRuntimeSettings({}), presentationWidthPx: width
        })
    });
    return withPageStyle(pageCss, () => new Promise<CaptureResponse>(resolve => {
        host.__markflowDerivedRendererResult = raw => {
            const response = JSON.parse(raw) as CaptureResponse;
            if (response.requestId === requestId) resolve(response);
        };
        render(btoa(String.fromCharCode(...new TextEncoder().encode(request))));
    }));
};

const positiveDimension = (value: number | null | undefined, name: string): number => {
    check(typeof value === "number" && Number.isInteger(value) && value > 0, name);
    return value;
};

const validateCaptureResult = (result: CaptureResponse, name: string, capturedCount: number): Dimensions => {
    const details = JSON.stringify({
        status: result.status, code: result.code, message: result.message,
        mediaType: result.presentationMediaType, width: result.presentationWidth, height: result.presentationHeight,
        captured: capturedCount
    });
    check(result.status === "success", `${name}: actual native PNG capture failed: ${details}`);
    check(result.presentationMediaType === "image/png", `${name}: expected PNG: ${details}`);
    check(typeof result.presentationContentBase64 === "string", `${name}: missing PNG bytes: ${details}`);
    const png = atob(result.presentationContentBase64);
    check(png.startsWith("\x89PNG\r\n\x1a\n") && png.slice(12, 16) === "IHDR",
        `${name}: invalid PNG signature or IHDR`);
    const width = positiveDimension(result.presentationWidth, `${name}: invalid reported PNG width`);
    const height = positiveDimension(result.presentationHeight, `${name}: invalid reported PNG height`);
    const header = new DataView(Uint8Array.from(png.slice(0, 24), value => value.charCodeAt(0)).buffer);
    check(header.getUint32(16) === width && header.getUint32(20) === height,
        `${name}: reported and real PNG dimensions differ`);
    return {width, height};
};

const createCaptureRunner = (
    host: CaptureTestWindow, render: RenderBase64, capturedSources: string[]
): CaptureRunner => {
    let sequence = 0;
    return async (name, source, width, pageCss) => {
        const requestId = `gantt-capture-${++sequence}`;
        const before = capturedSources.length;
        const result = await requestNativeCapture(host, render, requestId, name, source, width, pageCss);
        const dimensions = validateCaptureResult(result, name, capturedSources.length - before);
        check(capturedSources.length === before + 1, `${name}: expected exactly one SVG image input`);
        const raw = parseSvg(result.content);
        const captured = parseSvg(capturedSources[before]);
        const original = measure(raw, dimensions);
        const shown = measure(captured, dimensions);
        verifyOnlyLabelsChanged(raw, captured, name);
        return {original, shown};
    };
};

const verifyNarrowAxis = (original: LabelObservation[], shown: LabelObservation[], name: string): void => {
    check(collisions(original), `${name}: baseline narrow label collision not reproduced`);
    const visible = shown.filter(label => label.visible);
    const hidden = shown.filter(label => !label.visible);
    check(visible.length > 0 && hidden.length > 0, `${name}: expected visible and omitted date labels`);
    check(!collisions(visible), `${name}: native narrow date labels still overlap`);
    check(hidden.every(label => visible.some(kept => label.left < kept.right && kept.left < label.right)),
        `${name}: a readable noncolliding date label was suppressed`);
};

const verifyWideAxis = (original: LabelObservation[], shown: LabelObservation[], name: string): void => {
    check(!collisions(original), `${name}: wide fixture itself has colliding date labels`);
    check(shown.every(label => label.visible), `${name}: wide resize did not restore readable date labels`);
};

const verifyRepeatAxis = (narrow: LabelObservation[], repeated: LabelObservation[], name: string): void => {
    check(repeated.map(label => label.visible).join() === narrow.map(label => label.visible).join(),
        `${name}: narrowing again changed suppression`);
    check(!collisions(repeated), `${name}: narrowed-again labels overlap`);
};

const verifyResizeCycle = async (
    run: CaptureRunner, name: string, source: string, axisCount: number, dailyDates?: string[]
): Promise<GanttObservation> => {
    const narrow = await run(name, source, 350);
    const wide = await run(name, source, 1000);
    const narrowedAgain = await run(name, source, 350);
    for (const observation of [narrow, wide, narrowedAgain]) {
        check(observation.original.length === axisCount, `${name}: expected bottom and configured top axis count`);
    }
    if (dailyDates) {
        check(narrow.original.every(labels => labels.map(label => label.text).join() === dailyDates.join()),
            "Explicit daily tick interval or axis format changed");
    }
    for (const [axis, labels] of narrow.original.entries()) {
        verifyNarrowAxis(labels, narrow.shown[axis], name);
        verifyWideAxis(wide.original[axis], wide.shown[axis], name);
        verifyRepeatAxis(narrow.shown[axis], narrowedAgain.shown[axis], name);
    }
    return narrow;
};

const verifyAmbientStyleIsolation = async (
    run: CaptureRunner, source: string, narrow: GanttObservation
): Promise<void> => {
    // Renderer-page CSS does not enter the serialized standalone image.
    // Perturb only offscreen measurement; remove the rule before the oracle.
    const ambient = await run("ambient-page-style", source, 350, ambientPageCss);
    check(JSON.stringify(ambient.original) === JSON.stringify(narrow.original),
        "Ambient test changed the raw Mermaid date geometry");
    check(JSON.stringify(ambient.shown) === JSON.stringify(narrow.shown),
        "Ambient page styles leaked into native date measurement");
};

/**
 * Drive the actual packaged renderer's host-call entrypoint. Observe the SVG data URL
 * given to the real image decoder; leave the decoder and PNG rasterization intact.
 */
export const verifyGanttNativeCapture = async (maintainedSource: string): Promise<void> => {
    await import("../src/renderer/derived-renderer-bootstrap.ts");
    const imageSrc = Object.getOwnPropertyDescriptor(HTMLImageElement.prototype, "src");
    check(imageSrc?.set, "Cannot observe native capture image source");
    const originalImageSetter = imageSrc.set;
    const host = window as CaptureTestWindow;
    const render = host.__markflowDerivedRendererRenderBase64;
    check(render, "Production native renderer entrypoint missing");
    const originalResult = host.__markflowDerivedRendererResult;
    const capturedSources: string[] = [];
    Object.defineProperty(HTMLImageElement.prototype, "src", {
        ...imageSrc,
        set(value: string) {
            const prefix = "data:image/svg+xml;charset=utf-8,";
            if (typeof value === "string" && value.startsWith(prefix)) {
                capturedSources.push(decodeURIComponent(value.slice(prefix.length)));
            }
            originalImageSetter.call(this, value);
        }
    });
    try {
        const run = createCaptureRunner(host, render, capturedSources);
        const narrow = await verifyResizeCycle(run, "maintained", maintainedSource, 1);
        await verifyAmbientStyleIsolation(run, maintainedSource, narrow);
        const days = Array.from({length: 11}, (_, i) => `2026/04/${String(i + 4).padStart(2, "0")}`);
        await verifyResizeCycle(run, "custom", customGantt, 2, days);
        const otherDiagram = await run("non-gantt", "flowchart LR\nA --> B", 350);
        check(otherDiagram.original.length === 0 && otherDiagram.shown.length === 0,
            "Non-Gantt control unexpectedly had a date axis");
    } finally {
        Object.defineProperty(HTMLImageElement.prototype, "src", imageSrc);
        host.__markflowDerivedRendererResult = originalResult;
    }
};

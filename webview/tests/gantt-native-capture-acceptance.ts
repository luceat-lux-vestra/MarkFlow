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
type LabelObservation = Readonly<{text: string | null; left: number; right: number; visible: boolean; fontFamily: string}>;
type GanttObservation = Readonly<{original: LabelObservation[][]; shown: LabelObservation[][]}>;
type CaptureRunner = (name: string, source: string, width: number, pageCss?: string) => Promise<GanttObservation>;
type NativeGanttObservation = GanttObservation & Readonly<{rawSvg: string; capturedSvg: string; dimensions: Dimensions}>;
type NativeCaptureRunner = (name: string, source: string, width: number, pageCss?: string) => Promise<NativeGanttObservation>;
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

const observeLabel = (label: SVGTextElement, view: Window = window): LabelObservation => {
    const {left, right, width: labelWidth} = label.getBoundingClientRect();
    const style = view.getComputedStyle(label);
    check(Number.isFinite(left) && Number.isFinite(right) && labelWidth > 0, "Unmeasurable date label");
    return {
        text: label.textContent,
        left, right,
        visible: style.visibility === "visible" && style.display !== "none",
        fontFamily: style.fontFamily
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
        return axisLabels(live).map(labels => labels.map(label => observeLabel(label)));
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
): NativeCaptureRunner => {
    let sequence = 0;
    return async (name, source, width, pageCss) => {
        const requestId = `gantt-capture-${++sequence}`;
        const before = capturedSources.length;
        const result = await requestNativeCapture(host, render, requestId, name, source, width, pageCss);
        const dimensions = validateCaptureResult(result, name, capturedSources.length - before);
        check(capturedSources.length === before + 1, `${name}: expected exactly one SVG image input`);
        const raw = parseSvg(result.content);
        const capturedSvg = capturedSources[before];
        const captured = parseSvg(capturedSvg);
        const original = measure(raw, dimensions);
        const shown = measure(captured, dimensions);
        verifyOnlyLabelsChanged(raw, captured, name);
        return {original, shown, rawSvg: result.content, capturedSvg, dimensions};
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
    check(original.length > 0 && shown.length === original.length,
        `${name}: wide date axis is empty or incomplete`);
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
        check(observation.original.length === axisCount && observation.shown.length === axisCount,
            `${name}: expected bottom and configured top axis count`);
        if (dailyDates) {
            check([...observation.original, ...observation.shown].every(
                labels => labels.map(label => label.text).join() === dailyDates.join()),
                `${name}: explicit daily tick interval or axis format changed`);
        }
    }
    for (const [axis, labels] of narrow.original.entries()) {
        verifyNarrowAxis(labels, narrow.shown[axis], name);
        verifyWideAxis(wide.original[axis], wide.shown[axis], name);
        verifyRepeatAxis(narrow.shown[axis], narrowedAgain.shown[axis], name);
    }
    return narrow;
};

// Verify the real acceptance oracle rejects malformed observations, not only
// that the current renderer happens to produce complete axes.
const verifyResizeOracle = async (): Promise<void> => {
    const dates = ["2026/04/04", "2026/04/05"];
    const label = (text: string, left: number, right: number, visible: boolean): LabelObservation =>
        ({text, left, right, visible, fontFamily: "sans-serif"});
    const narrow: GanttObservation = {
        original: [[label(dates[0], 0, 10, true), label(dates[1], 5, 15, true)]],
        shown: [[label(dates[0], 0, 10, true), label(dates[1], 5, 15, false)]]
    };
    const complete = [label(dates[0], 0, 10, true), label(dates[1], 20, 30, true)];
    const runCycle = (wide: LabelObservation[], expectedDates?: string[], shown = wide) => {
        const observations = [narrow, {original: [wide], shown: [shown]}, narrow];
        return verifyResizeCycle(() => {
            const next = observations.shift();
            check(next, "Unexpected additional oracle capture");
            return Promise.resolve(next);
        }, "oracle", "unused", 1, expectedDates);
    };
    await runCycle(complete);
    await runCycle(complete, dates);
    const cases = [
        {name: "empty default", wide: [], error: "wide date axis is empty or incomplete"},
        {name: "missing shown", wide: complete, shown: [], error: "wide date axis is empty or incomplete"},
        {name: "empty daily", wide: [], dates, error: "explicit daily tick interval or axis format changed"},
        {name: "truncated daily", wide: complete.slice(0, 1), dates, error: "explicit daily tick interval or axis format changed"},
        {name: "wrong daily", wide: [label("WRONG", 0, 10, true), complete[1]], dates,
            error: "explicit daily tick interval or axis format changed"}
    ];
    for (const invalid of cases) {
        let rejected = false;
        try {
            await runCycle(invalid.wide, invalid.dates, invalid.shown);
        } catch (error) {
            check(error instanceof Error && error.message.includes(invalid.error), `Unexpected oracle failure: ${error}`);
            rejected = true;
        }
        check(rejected, `Wide resize oracle accepted ${invalid.name} date labels`);
    }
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

type PixelInterval = Readonly<{left: number; right: number}>;

const isDiagnosticInk = (pixels: Uint8ClampedArray, index: number): boolean =>
    pixels[index] > 170 && pixels[index + 1] < 80 && pixels[index + 2] > 170 && pixels[index + 3] > 100;

const diagnosticInkInterval = (pixels: Uint8ClampedArray, width: number): PixelInterval => {
    let left = width;
    let right = -1;
    for (let index = 0; index < pixels.length; index += 4) {
        if (isDiagnosticInk(pixels, index)) {
            const x = (index / 4) % width;
            left = Math.min(left, x);
            right = Math.max(right, x);
        }
    }
    check(right >= left, "Standalone date label produced no measurable ink");
    return {left, right};
};

const standaloneDatePixels = async (
    svg: Element, {width, height}: Dimensions, axisIndex: number, labelIndex: number
): Promise<PixelInterval> => {
    // Inspect actual standalone Image-decoder ink rather than DOM/page font
    // geometry. Only this diagnostic copy is tinted and other ink suppressed.
    const copy = svg.cloneNode(true) as SVGElement;
    const target = axisLabels(copy)[axisIndex][labelIndex];
    copy.style.setProperty("visibility", "hidden", "important");
    target.style.setProperty("visibility", "visible", "important");
    target.style.setProperty("fill", "#ff00ff", "important");
    target.style.setProperty("stroke", "none", "important");
    const image = new Image();
    image.src = `data:image/svg+xml;charset=utf-8,${encodeURIComponent(new XMLSerializer().serializeToString(copy))}`;
    await image.decode();
    const canvas = document.createElement("canvas");
    canvas.width = width;
    canvas.height = height;
    const context = canvas.getContext("2d");
    check(context, "Standalone label pixel oracle canvas unavailable");
    context.drawImage(image, 0, 0, width, height);
    const pixels = context.getImageData(0, 0, width, height).data;
    return diagnosticInkInterval(pixels, width);
};

const measurePageFont = (font: string): number => {
    const canvas = document.createElement("canvas");
    const context = canvas.getContext("2d");
    check(context, "Page font witness canvas unavailable");
    context.font = `10px ${font}`;
    return context.measureText("2026/04/04").width;
};

const pageStyles = () => [...document.styleSheets, ...document.adoptedStyleSheets]
    .map(style => ({style, disabled: style.disabled}));

const verifyStyleState = (states: ReturnType<typeof pageStyles>, name: string): void => {
    check(states.every(({style, disabled}) => style.disabled === disabled),
        `${name}: stylesheet enabled/disabled state changed after capture`);
};

const verifyStyleSuspensionException = async (
    host: CaptureTestWindow, render: RenderBase64, capturedSources: string[]
): Promise<void> => {
    const styles = pageStyles();
    const enabled = styles.filter(({disabled}) => !disabled);
    check(enabled.length > 0, "Expected active document stylesheet for suspension failure witness");
    const original = Element.prototype.getBoundingClientRect;
    let reached = false;
    let suspended = false;
    Element.prototype.getBoundingClientRect = function () {
        if (this.localName === "text" && this.getRootNode() instanceof ShadowRoot) {
            reached = true;
            suspended = enabled.every(({style}) => style.disabled);
            throw new Error("intentional test-only Gantt geometry failure");
        }
        return original.call(this);
    };
    const before = capturedSources.length;
    try {
        const failed = await requestNativeCapture(host, render, "gantt-style-exception", "style-exception", customGantt, 650);
        check(reached && suspended, "Did not exercise geometry failure during document stylesheet suspension");
        check(failed.status === "success" && failed.presentationMediaType === null &&
            failed.presentationContentBase64 === null && capturedSources.length === before,
            "Geometry exception did not preserve the raw artifact and suppress the failed capture");
        verifyStyleState(styles, "geometry exception");
    } finally {
        Element.prototype.getBoundingClientRect = original;
    }
};

// Test-only independent layout reference: a separate sandboxed blank document
// has no renderer-page @font-face rules. The application itself still forbids
// frames; only this acceptance harness uses one to observe the platform's
// actual fallback metrics, which are not constant across macOS and Linux.
const measureStandaloneCapture = async (capture: NativeGanttObservation): Promise<GanttObservation> => {
    const {width, height} = capture.dimensions;
    const frame = document.createElement("iframe");
    frame.sandbox.add("allow-same-origin");
    frame.style.cssText = `position:fixed;left:-100000px;top:0;width:${width}px;height:${height}px;border:0;opacity:0`;
    frame.srcdoc = `<!doctype html><meta http-equiv="Content-Security-Policy"
        content="default-src 'none'; style-src 'unsafe-inline'; font-src 'none'">
        <body style="margin:0;overflow:hidden"></body>`;
    const loaded = new Promise<void>(resolve => frame.addEventListener("load", () => resolve(), {once: true}));
    document.body.appendChild(frame);
    try {
        await loaded;
        const isolated = frame.contentDocument;
        const view = frame.contentWindow;
        check(isolated && view && isolated.fonts.size === 0, "Standalone font reference did not start with an empty font set");
        const measureArtifact = (source: string): LabelObservation[][] => {
            const live = isolated.importNode(parseSvg(source), true);
            live.setAttribute("width", String(width));
            live.setAttribute("height", String(height));
            isolated.body.replaceChildren(live);
            return axisLabels(live).map(labels => labels.map(label => observeLabel(label, view)));
        };
        const original = measureArtifact(capture.rawSvg);
        const shown = measureArtifact(capture.capturedSvg);
        check(isolated.fonts.size === 0, "Standalone font reference imported page-only fonts");
        return {original, shown};
    } finally {
        frame.remove();
    }
};

const verifyStandaloneAxisSelection = (
    original: LabelObservation[], shown: LabelObservation[], name: string, requireAll: boolean
): void => {
    check(original.length > 0 && shown.length === original.length, `${name}: standalone date sequence incomplete`);
    if (requireAll || !collisions(original)) verifyWideAxis(original, shown, name);
    else verifyNarrowAxis(original, shown, name);
};

const verifyStandaloneAxes = async (
    capture: NativeGanttObservation, standalone: GanttObservation, font: string
): Promise<void> => {
    const svg = parseSvg(capture.capturedSvg);
    for (const [axisIndex, axis] of axisLabels(svg).entries()) {
        const pixels: PixelInterval[] = [];
        for (const labelIndex of axis.keys()) {
            if (standalone.shown[axisIndex][labelIndex].visible) {
                pixels.push(await standaloneDatePixels(svg, capture.dimensions, axisIndex, labelIndex));
            }
        }
        check(pixels.length > 0, `${font}: standalone native date ink missing`);
        pixels.sort((a, b) => a.left - b.left);
        check(pixels.every((label, index) => index === 0 || pixels[index - 1].right < label.left),
            `${font}: standalone pixel date labels overlap`);
    }
};

const verifyExplicitFontAxes = (capture: NativeGanttObservation, font: string, dates: string[]): void => {
    check(capture.original.length === 2 && capture.shown.length === 2,
        `${font}: explicit bottom/top date axis count changed`);
    const allAxes = [...capture.original, ...capture.shown];
    check(allAxes.every(labels => labels.map(label => label.text).join() === dates.join()),
        `${font}: explicit bottom/top date sequence changed`);
    check(allAxes.every(labels => labels.every(label => label.fontFamily === font)),
        `${font}: Mermaid did not honor the page-only font override on its date axis`);
};

const verifyStandaloneFontSelection = (standalone: GanttObservation, font: string, width: number): string[] => {
    check(standalone.original.length === 2 && standalone.shown.length === 2,
        `${font}: standalone font reference lost an axis`);
    return standalone.original.map((labels, index) => {
        const shown = standalone.shown[index];
        verifyStandaloneAxisSelection(labels, shown, `${font}:${width}:${index}`, width === 1000);
        return `${collisions(labels) ? "overlap" : "clear"}/${shown.filter(label => label.visible).length}`;
    });
};

const verifyStandaloneFontCapture = async (
    run: NativeCaptureRunner, font: string, dates: string[], width: number
): Promise<string> => {
    await document.fonts.load(`10px ${font}`);
    check([...document.fonts].some(face => face.family === font && face.status === "loaded"),
        `Page-only ${font} was not loaded for the actual witness`);
    const before = measurePageFont(font);
    const sheets = pageStyles();
    const source = customGantt.replace("config:\n", `config:\n  fontFamily: ${font}\n`);
    const capture = await run(font, source, width);
    verifyStyleState(sheets, font);
    check(measurePageFont(font) === before, `${font}: page font state changed after capture`);
    verifyExplicitFontAxes(capture, font, dates);
    const standalone = await measureStandaloneCapture(capture);
    const axes = verifyStandaloneFontSelection(standalone, font, width);
    await verifyStandaloneAxes(capture, standalone, font);
    return `${font}:${width}:${axes.join(",")}`;
};

const verifyPageFontIsolation = async (
    run: NativeCaptureRunner, dates: string[], host: CaptureTestWindow, render: RenderBase64,
    capturedSources: string[]
): Promise<void> => {
    const sentinel = document.createElement("style");
    sentinel.textContent = "body { color: magenta }";
    document.head.appendChild(sentinel);
    const sheet = sentinel.sheet;
    check(sheet, "Disabled stylesheet sentinel absent");
    sheet.disabled = true;
    const previousAdopted = [...document.adoptedStyleSheets];
    const adopted = new CSSStyleSheet();
    adopted.replaceSync(".markflow-unused-test-class { color: green }");
    document.adoptedStyleSheets = [...previousAdopted, adopted];
    try {
        await verifyStyleSuspensionException(host, render, capturedSources);
        const witnesses: string[] = [];
        for (const font of ["KaTeX_Main", "KaTeX_Typewriter"]) {
            for (const width of [350, 650, 1000]) {
                witnesses.push(await verifyStandaloneFontCapture(run, font, dates, width));
            }
        }
        document.documentElement.dataset.ganttFontWitness = witnesses.join(";");
    } finally {
        document.adoptedStyleSheets = previousAdopted;
        sentinel.remove();
    }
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
        await verifyResizeOracle();
        await verifyPageFontIsolation(run, days, host, render, capturedSources);
        const otherDiagram = await run("non-gantt", "flowchart LR\nA --> B", 350);
        check(otherDiagram.original.length === 0 && otherDiagram.shown.length === 0,
            "Non-Gantt control unexpectedly had a date axis");
    } finally {
        Object.defineProperty(HTMLImageElement.prototype, "src", imageSrc);
        host.__markflowDerivedRendererResult = originalResult;
    }
};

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

const axisLabels = svg => [...svg.querySelectorAll(":scope > g.grid")].map(
    grid => [...grid.querySelectorAll(":scope > g.tick > text")]
);
const parseSvg = content => {
    const documentSvg = new DOMParser().parseFromString(content, "image/svg+xml");
    if (documentSvg.querySelector("parsererror") || documentSvg.documentElement.localName !== "svg") {
        throw new Error("Native capture did not consume valid SVG");
    }
    return documentSvg.documentElement;
};
const check = (condition, message) => {
    if (!condition) throw new Error(message);
};

function measure(svg, {width, height}) {
    const wrapper = document.createElement("div");
    Object.assign(wrapper.style, {
        position: "fixed", left: "-100000px", top: "0",
        width: width + "px", height: height + "px", opacity: "0", pointerEvents: "none"
    });
    const live = document.importNode(svg, true);
    live.setAttribute("width", String(width));
    live.setAttribute("height", String(height));
    wrapper.appendChild(live);
    document.body.appendChild(wrapper);
    try {
        return axisLabels(live).map(labels => labels.map(label => {
            const {left, right, width: labelWidth} = label.getBoundingClientRect();
            const style = getComputedStyle(label);
            check(Number.isFinite(left) && Number.isFinite(right) && labelWidth > 0, "Unmeasurable date label");
            return {
                text: label.textContent,
                left, right,
                visible: style.visibility === "visible" && style.display !== "none"
            };
        }));
    } finally {
        wrapper.remove();
    }
}

function collisions(labels) {
    const visible = labels.filter(label => label.visible).sort((a, b) => a.left - b.left);
    return visible.some((label, i) => i > 0 && visible[i - 1].right > label.left);
}

const nonVisibilityStyles = label => [...label.style]
    .filter(property => property !== "visibility").sort()
    .map(property => [property, label.style.getPropertyValue(property), label.style.getPropertyPriority(property)]);

function verifyOnlyLabelsChanged(raw, captured, name) {
    const original = axisLabels(raw);
    const modified = axisLabels(captured);
    check(original.length === modified.length, name + ": axis count changed");
    for (const [axis, labels] of original.entries()) {
        check(labels.length === modified[axis].length, name + ": tick label count changed");
        for (const [i, label] of labels.entries()) {
            const actual = modified[axis][i];
            check(label.textContent === actual.textContent, name + ": date text changed");
            check(JSON.stringify(nonVisibilityStyles(label)) === JSON.stringify(nonVisibilityStyles(actual)),
                name + ": a non-visibility date style changed");
            // Only the raster presentation's date visibility may differ.
            if (label.hasAttribute("style")) actual.setAttribute("style", label.getAttribute("style"));
            else actual.removeAttribute("style");
        }
    }
    for (const svg of [raw, captured]) {
        svg.removeAttribute("width");
        svg.removeAttribute("height");
    }
    const serializer = new XMLSerializer();
    check(serializer.serializeToString(raw) === serializer.serializeToString(captured),
        name + ": non-label native raster SVG changed (grid, task bars, other text or geometry)");
}

/**
 * Drive the actual packaged renderer's host-call entrypoint. Observe the SVG data URL
 * given to the real image decoder; leave the decoder and PNG rasterization intact.
 */
export async function verifyGanttNativeCapture(maintainedSource) {
    await import("../src/renderer/derived-renderer-bootstrap.ts");
    const imageSrc = Object.getOwnPropertyDescriptor(HTMLImageElement.prototype, "src");
    check(imageSrc?.set, "Cannot observe native capture image source");
    const originalResult = window.__markflowDerivedRendererResult;
    const capturedSources = [];
    let sequence = 0;
    Object.defineProperty(HTMLImageElement.prototype, "src", {
        ...imageSrc,
        set(value) {
            const prefix = "data:image/svg+xml;charset=utf-8,";
            if (typeof value === "string" && value.startsWith(prefix)) {
                capturedSources.push(decodeURIComponent(value.slice(prefix.length)));
            }
            imageSrc.set.call(this, value);
        }
    });
    try {
        const run = async (name, source, width) => {
            const requestId = "gantt-capture-" + ++sequence;
            const request = JSON.stringify({
                requestId, kind: "mermaid", source,
                sourceGeneration: name, configGeneration: String(width),
                configJson: JSON.stringify({
                    runtimeSettings: resolveRuntimeSettings({}), presentationWidthPx: width
                })
            });
            const before = capturedSources.length;
            const result = await new Promise(resolve => {
                window.__markflowDerivedRendererResult = raw => {
                    const response = JSON.parse(raw);
                    if (response.requestId === requestId) resolve(response);
                };
                window.__markflowDerivedRendererRenderBase64(btoa(String.fromCharCode(...new TextEncoder().encode(request))));
            });
            check(result.status === "success" && result.presentationMediaType === "image/png" &&
                typeof result.presentationContentBase64 === "string", name + ": actual native PNG capture failed: " +
                JSON.stringify({status: result.status, code: result.code, message: result.message,
                    mediaType: result.presentationMediaType, width: result.presentationWidth, height: result.presentationHeight,
                    captured: capturedSources.length - before}));
            check(atob(result.presentationContentBase64).startsWith("\x89PNG\r\n\x1a\n"),
                name + ": invalid PNG signature");
            check(capturedSources.length === before + 1, name + ": expected exactly one SVG image input");
            const raw = parseSvg(result.content);
            const captured = parseSvg(capturedSources[before]);
            const dimensions = {width: result.presentationWidth, height: result.presentationHeight};
            const original = measure(raw, dimensions);
            const shown = measure(captured, dimensions);
            verifyOnlyLabelsChanged(raw, captured, name);
            return {original, shown};
        };

        for (const [name, source] of [["maintained", maintainedSource], ["custom", customGantt]]) {
            const widthSequence = [350, 1000, 350];
            const observations = [];
            for (const width of widthSequence) observations.push(await run(name, source, width));
            const [narrow, wide, narrowedAgain] = observations;
            const axisCount = name === "custom" ? 2 : 1;
            check(narrow.original.length === axisCount && wide.original.length === axisCount,
                name + ": expected bottom and configured top axis count");
            if (name === "custom") {
                const days = Array.from({length: 11}, (_, i) => "2026/04/" + String(i + 4).padStart(2, "0"));
                check(narrow.original.every(labels => labels.map(label => label.text).join() === days.join()),
                    "Explicit daily tick interval or axis format changed");
            }
            for (const [axis, labels] of narrow.original.entries()) {
                check(collisions(labels), name + ": baseline narrow label collision not reproduced");
                const visible = narrow.shown[axis].filter(label => label.visible);
                const hidden = narrow.shown[axis].filter(label => !label.visible);
                check(visible.length > 0 && hidden.length > 0 && !collisions(visible),
                    name + ": native narrow date labels still overlap");
                check(hidden.every(label => visible.some(kept => label.left < kept.right && kept.left < label.right)),
                    name + ": a readable noncolliding date label was suppressed");
                check(!collisions(wide.original[axis]) && wide.shown[axis].every(label => label.visible),
                    name + ": wide resize did not restore readable date labels");
                check(narrowedAgain.shown[axis].map(label => label.visible).join() ===
                    narrow.shown[axis].map(label => label.visible).join(), name + ": narrowing again changed suppression");
                check(!collisions(narrowedAgain.shown[axis]), name + ": narrowed-again labels overlap");
            }
        }
        const otherDiagram = await run("non-gantt", "flowchart LR\nA --> B", 350);
        check(otherDiagram.original.length === 0 && otherDiagram.shown.length === 0,
            "Non-Gantt control unexpectedly had a date axis");
    } finally {
        Object.defineProperty(HTMLImageElement.prototype, "src", imageSrc);
        window.__markflowDerivedRendererResult = originalResult;
    }
}

export const MAX_CAPTURE_DIMENSION = 4096;
export const MAX_CAPTURE_PIXELS = 8 * 1024 * 1024;

export const boundedDimensions = (rawWidth: number, rawHeight: number): {width: number; height: number} => {
    if (!Number.isFinite(rawWidth) || rawWidth <= 0 || !Number.isFinite(rawHeight) || rawHeight <= 0) {
        throw new Error("renderer capture has invalid dimensions");
    }

    let width = Math.max(1, rawWidth);
    let height = Math.max(1, rawHeight);
    const dimensionScale = Math.min(1, MAX_CAPTURE_DIMENSION / width, MAX_CAPTURE_DIMENSION / height);
    width *= dimensionScale;
    height *= dimensionScale;
    const pixelScale = Math.min(1, Math.sqrt(MAX_CAPTURE_PIXELS / (width * height)));
    width *= pixelScale;
    height *= pixelScale;

    const clamp = (value: number): number => Math.min(MAX_CAPTURE_DIMENSION, Math.max(1, value));
    const roundedWidth = clamp(Math.ceil(width));
    const roundedHeight = clamp(Math.ceil(height));
    if (roundedWidth * roundedHeight <= MAX_CAPTURE_PIXELS) {
        return {width: roundedWidth, height: roundedHeight};
    }

    // The host enforces the area of the actual integer raster, not its
    // pre-rounding dimensions. Keep ordinary captures unchanged but round a
    // pixel-limited capture inward if ceiling would cross that boundary.
    let integerWidth = clamp(Math.floor(width));
    let integerHeight = clamp(Math.floor(height));
    if (integerWidth * integerHeight > MAX_CAPTURE_PIXELS) {
        if (integerWidth >= integerHeight) {
            integerWidth = Math.floor(MAX_CAPTURE_PIXELS / integerHeight);
        } else {
            integerHeight = Math.floor(MAX_CAPTURE_PIXELS / integerWidth);
        }
    }
    return {width: integerWidth, height: integerHeight};
};

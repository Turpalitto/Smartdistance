// A small, local sample of the already masked preview. Never sent to a server.
export const WIDTH = 96, HEIGHT = 56;
export class MotionMap {
  private prior?: Uint8ClampedArray;
  private active = 0;
  private steady = 0;
  mode: "motion" | "detail" | "idle" = "detail";

  sample(pixels: Uint8ClampedArray) {
    if (pixels.length !== WIDTH * HEIGHT * 4) throw Error("Unexpected preview size");
    const previous = this.prior;
    this.prior = pixels;
    if (!previous) return;
    const cols = WIDTH / 8;
    const tiles = new Uint8Array(cols * HEIGHT / 8);
    let count = 0, peak = 0;
    for (let y = 0, i = 0; y < HEIGHT; y++) {
      for (let x = 0; x < WIDTH; x++, i += 4) {
        const delta = Math.abs(pixels[i] - previous[i]) +
          Math.abs(pixels[i+1] - previous[i+1]) + Math.abs(pixels[i+2] - previous[i+2]);
        if (delta > peak) peak = delta;
        if (delta > 36 && ++tiles[(y >> 3) * cols + (x >> 3)] === 3) count++;
      }
    }
    this.active = count >= 24 ? this.active + 1 : 0;
    // One strong sample can be a caret, a digit or a pointer. Wake up even
    // when that tile is too small to count as scrolling.
    const localChange = count > 0 || peak >= 96;
    this.steady = !localChange ? this.steady + 1 : 0;
    if (this.active >= 2) this.mode = "motion";
    else if (this.steady >= 7) this.mode = "idle";
    else if (count < 12 && (localChange || this.steady >= 3)) this.mode = "detail";
  }
}

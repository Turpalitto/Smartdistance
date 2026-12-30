// Fixed geometry bounds both work and memory. Pixels come from the masked canvas.
export const SIDE = 32, WIDTH = 192, HEIGHT = 96;
export const COUNT = WIDTH * HEIGHT / (SIDE * SIDE);
const PIXELS = SIDE * SIDE;
const LENGTH = WIDTH * HEIGHT * 4;

function offset(id: number, i: number) {
  const x = id % (WIDTH / SIDE) * SIDE + i % SIDE;
  const y = Math.floor(id / (WIDTH / SIDE)) * SIDE + Math.floor(i / SIDE);
  return (y * WIDTH + x) * 4;
}

export function changedTiles(pixels: Uint8ClampedArray, previous?: Uint8ClampedArray) {
  if (pixels.length !== LENGTH || (previous && previous.length !== LENGTH)) throw Error("Bad size");
  const tiles = [];
  for (let id=0; id<COUNT; id++) {
    if (previous) {
      let same = true;
      for (let row=0; row<SIDE && same; row++) {
        const start = offset(id,row*SIDE);
        for (let j=start;j<start+SIDE*4;j++) {
          if (pixels[j] !== previous[j]) { same=false; break; }
        }
      }
      if (same) continue;
    }
    // Run-length RGB for flat areas. Fall back to RGB for noisy photographs.
    const raw = new Uint8Array(PIXELS*3);
    const runs: number[] = [];
    for (let i=0;i<PIXELS;i++) {
      const o=offset(id,i);
      const r=pixels[o], g=pixels[o+1], b=pixels[o+2];
      raw[3*i]=r; raw[3*i+1]=g; raw[3*i+2]=b;
      const n=runs.length;
      if (n && runs[n-4]<255 && runs[n-3]===r && runs[n-2]===g && runs[n-1]===b) runs[n-4]++;
      else runs.push(1,r,g,b);
    }
    const compressed = runs.length < raw.length;
    const body = btoa(String.fromCharCode(...(compressed ? runs : raw)));
    tiles.push(id + ":" + (compressed ? "r" : "p") + body);
  }
  return tiles;
}

// Decode only into a private staging buffer. The viewer publishes complete batches.
export function applyTile(target: Uint8ClampedArray, packet: string) {
  if (target.length !== LENGTH || packet.length > 4100) throw Error("Bad tile");
  const match = /^(\d{1,2}):([rp])([A-Za-z0-9+/]+=*)$/.exec(packet);
  if (!match || +match[1] >= COUNT) throw Error("Bad index");
  const id = +match[1], stride = match[2] === "r" ? 4 : 3;
  const bytes = atob(match[3]);
  if (bytes.length % stride) throw Error("Truncated tile");
  let i=0;
  for (let pos=0;pos<bytes.length;pos+=stride) {
    const count = stride === 4 ? bytes.charCodeAt(pos) : 1;
    if (!count || i+count>PIXELS) throw Error("Invalid run");
    for (let j=0;j<count;j++) {
      const o=offset(id,i++);
      for (let c=0;c<3;c++) target[o+c]=bytes.charCodeAt(pos+stride-3+c);
      target[o+3]=255;
    }
  }
  if (i!==PIXELS) throw Error("Incomplete tile");
  return id;
}

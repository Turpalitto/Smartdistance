import {test} from "node:test";
import assert from "node:assert/strict";
import {changedTiles,applyTile,WIDTH,HEIGHT,COUNT} from "../src/tiles.ts";

function image(noisy=false) {
  const bytes=new Uint8ClampedArray(WIDTH*HEIGHT*4);
  for (let i=0;i<bytes.length;i+=4) {
    bytes[i]=noisy ? (i/4)%251 : 16;
    bytes[i+1]=24; bytes[i+2]=44; bytes[i+3]=255;
  }
  return bytes;
}

test("flat and noisy regions round-trip exactly and stay within the channel budget",()=>{
  for (const noisy of [true,false]) {
    const source=image(noisy);
    const tiles=changedTiles(source);
    assert.equal(tiles.length,COUNT);
    const dest=new Uint8ClampedArray(source.length);
    for(const tile of tiles) {
      assert.ok(tile.length<=4100);
      assert.ok(tile.includes(noisy ? ":p" : ":r"));
      applyTile(dest,tile);
    }
    assert.deepEqual(dest,source);
    assert.deepEqual(changedTiles(dest,source),[]);
  }
});

test("a caret within one tile sends only that tile, including the last pixel",()=>{
  const base=image(true);
  const next=base.slice();
  for(let y=HEIGHT-12;y<HEIGHT;y++) {
    for(let x=WIDTH-2;x<WIDTH;x++) next[4*(y*WIDTH+x)]=255;
  }
  const tiles=changedTiles(next,base);
  assert.equal(tiles.length,1);
  assert.equal(applyTile(base,tiles[0]),COUNT-1);
  assert.deepEqual(base,next);
  console.log("tile payload bytes",tiles[0].length,"vs",changedTiles(next).join("").length);
});

test("a change crossing tile boundaries updates four neighbours",()=>{
  const base=image(), next=base.slice();
  for(const x of [31,32]) for(const y of [31,32]) next[4*(y*WIDTH+x)]=255;
  const delta=changedTiles(next,base);
  assert.deepEqual(delta.map(t=>applyTile(base,t)),[0,1,6,7]);
  assert.deepEqual(base,next);
});

test("invalid size, run, index and truncated payloads are rejected",()=>{
  for(const bad of ["18:rAAAA","0:rAAAAAA==","1:r/////w==","0:rAQID","0:pAAA","0:p"+"x".repeat(4200)]) {
    assert.throws(()=>applyTile(image(),bad));
  }
  assert.throws(()=>changedTiles(new Uint8ClampedArray(128)));
});

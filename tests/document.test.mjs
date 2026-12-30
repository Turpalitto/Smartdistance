import {test} from "node:test";
import assert from "node:assert/strict";
import {deflateSync} from "node:zlib";
import {delta,restore,pack,unpack,geometry,MAX_BYTES} from "../src/documentDelta.ts";

function page(w,h) {
  const pixels=new Uint8ClampedArray(w*h*4).fill(255);
  for(let y=18;y<h;y+=17) for(let x=10;x<w-10;x++) {
    if((x*y)%17<11) pixels.fill(24,(y*w+x)*4,(y*w+x)*4+3);
  }
  return pixels;
}

test("1080p first frame, single caret and zero-change round trip",async()=>{
  const w=1920,h=1080;
  const image=page(w,h);
  const first=delta(image,w,h);
  assert.equal(first.tiles,510);
  const initial=await pack(first.bytes);
  const copy=restore(await unpack(initial,w,h),w,h);
  assert.deepEqual(copy,image);
  assert.equal(delta(image,w,h,copy).tiles,0);
  for(let y=100;y<114;y++) image[(y*w+73)*4]=0;
  const update=delta(image,w,h,copy);
  assert.equal(update.tiles,1);
  const zip=await pack(update.bytes);
  console.log("1080p deflate bytes",initial.length,"caret",zip.length);
  assert.ok(zip.length<initial.length);
  assert.deepEqual(restore(await unpack(zip,w,h),w,h,copy),image);
});

test("portrait and clipped right and bottom tiles are exact",()=>{
  for(const [w,h] of [[1,1],[63,65],[67,141],[1080,1920]]) {
    const source=page(w,h);
    const dest=restore(delta(source,w,h).bytes,w,h);
    source[source.length-2]=22;
    const patch=delta(source,w,h,dest);
    assert.deepEqual(restore(patch.bytes,w,h,dest),source);
  }
});

test("large change requests fallback; malformed data cannot modify the previous frame",()=>{
  const image=page(400,200);
  const before=image.slice();
  assert.equal(delta(new Uint8ClampedArray(image.length),400,200,image),null);
  const bytes=delta(image,400,200).bytes;
  for(const bad of [bytes.slice(0,-1),new Uint8Array([0,0]),new Uint8Array([255,255]),new Uint8Array()]) {
    assert.throws(()=>restore(bad,400,200,image));
  }
  assert.throws(()=>restore(bytes.slice(0,12290),400,200));
  const duplicate=bytes.slice();
  duplicate[12291]=0;
  assert.throws(()=>restore(duplicate,400,200));
  assert.deepEqual(image,before);
});

test("compressed and expanded size, invalid geometry and corrupt zlib checks",async()=>{
  for(const size of [[0,12],[1920,1920],[1,1921],[NaN,1]]) assert.throws(()=>geometry(...size));
  assert.throws(()=>unpack(new Uint8Array(MAX_BYTES+1),32,32));
  await assert.rejects(unpack(deflateSync(new Uint8Array(100000)),1,1));
  await assert.rejects(unpack(new Uint8Array([1,2]),40,40));
});

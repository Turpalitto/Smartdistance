// Wire format: sorted 16-bit tile indices followed by RGB pixels in row order.
// Edge tiles are clipped rather than padded. Only opaque, already masked input.
const SIDE = 64;
export const MAX_BYTES = 96 * 1024;

export function geometry(w:number,h:number) {
  if (!Number.isInteger(w) || !Number.isInteger(h) || w<1 || h<1 ||
      w>1920 || h>1920 || w*h>1920*1080) throw Error("Invalid document size");
  const cols=Math.ceil(w/SIDE);
  return {cols,count:cols*Math.ceil(h/SIDE)};
}

function bounds(id:number, cols:number, w:number, h:number) {
  const x=id%cols*SIDE, y=Math.floor(id/cols)*SIDE;
  return {x,y,right:Math.min(x+SIDE,w),bottom:Math.min(y+SIDE,h)};
}

export function delta(pixels:Uint8ClampedArray,w:number,h:number,prior?:Uint8ClampedArray) {
  const {cols,count}=geometry(w,h);
  if (pixels.length!==w*h*4 || (prior && prior.length!==pixels.length)) throw Error("Wrong image size");
  const now=new Uint32Array(pixels.buffer,pixels.byteOffset,w*h);
  const old=prior && new Uint32Array(prior.buffer,prior.byteOffset,w*h);
  const ids:number[]=[];
  let size=0;
  for(let id=0;id<count;id++) {
    const {x,y,right,bottom}=bounds(id,cols,w,h);
    if (old) {
      let same=true;
      for(let j=y;j<bottom && same;j++) {
        for(let i=j*w+x;i<j*w+right;i++) {
          if(now[i]!==old[i]) { same=false; break; }
        }
      }
      if(same) continue;
    }
    ids.push(id);
    size+=2+3*(right-x)*(bottom-y);
    if(old && ids.length>Math.max(4,count/4)) return null;
  }
  const bytes=new Uint8Array(size);
  let p=0;
  for(const id of ids) {
    bytes[p++]=id>>>8; bytes[p++]=id&255;
    const {x,y,right,bottom}=bounds(id,cols,w,h);
    for(let j=y;j<bottom;j++) for(let i=(j*w+x)*4;i<(j*w+right)*4;i+=4) {
      bytes[p++]=pixels[i]; bytes[p++]=pixels[i+1]; bytes[p++]=pixels[i+2];
    }
  }
  return {bytes,tiles:ids.length};
}

export function restore(bytes:Uint8Array,w:number,h:number,prior?:Uint8ClampedArray) {
  const {cols,count}=geometry(w,h);
  if (prior && prior.length!==w*h*4) throw Error("Size changed");
  const result=prior ? prior.slice() : new Uint8ClampedArray(w*h*4);
  let cursor=0,last=-1,tiles=0;
  while(cursor<bytes.length) {
    if(cursor+2>bytes.length) throw Error("Missing index");
    const id=bytes[cursor++]*256+bytes[cursor++];
    if(id<=last || id>=count) throw Error("Bad tile order");
    last=id; tiles++;
    const {x,y,right,bottom}=bounds(id,cols,w,h);
    if(cursor+3*(right-x)*(bottom-y)>bytes.length) throw Error("Short tile");
    for(let j=y;j<bottom;j++) for(let i=(j*w+x)*4;i<(j*w+right)*4;i+=4) {
      result[i]=bytes[cursor++]; result[i+1]=bytes[cursor++]; result[i+2]=bytes[cursor++]; result[i+3]=255;
    }
  }
  if(!tiles || (!prior && tiles!==count)) throw Error("Incomplete document");
  return result;
}

async function transform(input:Uint8Array<ArrayBuffer>,stream:CompressionStream|DecompressionStream,limit:number) {
  const reader=new Blob([input]).stream().pipeThrough(stream).getReader();
  const parts:Uint8Array[]=[];
  let total=0;
  try {
    while(true) {
      const {done,value}=await reader.read();
      if(done) break;
      total+=value.byteLength;
      if(total>limit) throw Error("Document too large");
      parts.push(value);
    }
    const result=new Uint8Array(total);
    let at=0;
    for(const chunk of parts) {result.set(chunk,at); at+=chunk.length;}
    return result;
  } finally { void reader.cancel().catch(()=>{}); }
}
export const pack=(input:Uint8Array<ArrayBuffer>)=>transform(input,new CompressionStream("deflate"),MAX_BYTES);
export function unpack(input:Uint8Array<ArrayBuffer>,w:number,h:number) {
  if(input.length>MAX_BYTES) throw Error("Compressed document too large");
  return transform(input,new DecompressionStream("deflate"),3*w*h+2*geometry(w,h).count);
}

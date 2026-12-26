import test from "node:test";
import assert from "node:assert/strict";
import {setImmediate as flush} from "node:timers/promises";
import {realtimeVideo} from "../src/realtimeVideo.ts";

function setup(t, interval) {
  let feed, release, failures = 0;
  const writes = [], frames = [];
  class Frame {
    constructor(source, {timestamp} = {}) {
      this.id = typeof source === "number" ? source : "blank";
      this.timestamp = timestamp ?? source;
      this.released = 0;
      frames.push(this);
    }
    close() { this.released++; }
  }
  class Processor {
    readable = new ReadableStream({start(controller) { feed = controller; }});
  }
  class Generator {
    writable = new WritableStream({write(frame) {
      writes.push(frame.id);
      return new Promise(resolve => { release = resolve; });
    }});
    stop() {}
  }
  const globals = {MediaStreamTrackProcessor:Processor, MediaStreamTrackGenerator:Generator,
    VideoFrame:Frame, MediaStream:class {}, window:globalThis,
    document:{createElement:()=>({getContext:()=>({fillRect(){}})})}};
  for(const [name,value] of Object.entries(globals)){
    const old = Object.getOwnPropertyDescriptor(globalThis,name);
    Object.defineProperty(globalThis,name,{value,configurable:true});
    t.after(()=>old ? Object.defineProperty(globalThis,name,old) : delete globalThis[name]);
  }
  const session = realtimeVideo({}, input=>new Frame(input.id), ()=>failures++, interval);
  return {session,writes,frames,
    async send(id){feed.enqueue(new Frame(id)); await flush();},
    async finish(){release(); await flush();},
    async check(){
      session.close();
      await flush();
      assert.equal(failures,0);
      for(const f of frames) assert.equal(f.released,1);
    }};
}

test("a blocked writer retains only the newest input and delivers the last change",async t=>{
  const p = setup(t);
  await p.send(1);
  for(let i=2;i<=50;i++) await p.send(i);
  assert.deepEqual(p.writes,[1]);
  assert.equal(p.frames.filter(f=>!f.released).length,2);
  await p.finish();
  assert.deepEqual(p.writes,[1,50]);
  await p.finish();
  await p.check();
});

test("pause discards a waiting input before the black frame",async t=>{
  const p = setup(t);
  await p.send(1);
  await p.send(2);
  p.session.blank();
  await p.finish();
  assert.deepEqual(p.writes,[1,"blank"]);
  await p.finish();
  await p.check();
});

test("closing during idle frees the deferred frame",async t=>{
  const p = setup(t,()=>10000);
  await p.send(1);
  await p.finish();
  await p.send(2);
  await p.check();
  assert.deepEqual(p.writes,[1]);
});

test("a frame captured while paused cannot trail the blank into a resumed session", async t=>{
  const p = setup(t);
  await p.send(1);
  p.session.blank();
  await p.send(2);
  p.session.discard();
  await p.finish();
  await p.finish();
  await p.send(3);
  await p.finish();
  assert.deepEqual(p.writes,[1,"blank",3]);
  await p.check();
});

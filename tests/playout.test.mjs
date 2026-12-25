import test from "node:test";
import assert from "node:assert/strict";
import {Playout,setPlayout} from "../src/playout.ts";
import {VideoBudget} from "../src/videoBudget.ts";

const stats = (n, changes={}) => ({ id:"a", time:1000*n, packets:100*n, lost:0,
  emitted:50*n, delay:n, jitter:.003, freezes:0, ...changes });

test("two impaired windows raise a bounded buffer and clean windows drain it",()=>{
  const p = new Playout();
  p.read(stats(0));
  p.read(stats(1,{jitter:.08}));
  assert.equal(p.target,0);
  p.read(stats(2,{jitter:.08}));
  assert.equal(p.target,60);
  for(let i=3;i<=6;i++) p.read(stats(i));
  assert.equal(p.target,60);
  p.read(stats(7));
  assert.equal(p.target,50);
  for(let i=8;i<=32;i++) p.read(stats(i));
  assert.equal(p.target,0);
});

test("measure interval delay and loss, tolerate late arrivals",()=>{
  const p = new Playout();
  p.read(stats(0));
  const sample = p.read(stats(1,{lost:2,jitter:.012}));
  assert.equal(sample.delay,20);
  assert.equal(sample.loss,2/102);
  p.read(stats(2,{lost:4,jitter:.012}));
  assert.equal(p.target,20);
  assert.equal(p.read(stats(3,{lost:3})).loss,0);
});

test("sparse, stale, reset or missing samples cannot compound a transient spike",()=>{
  for(const gap of [{packets:100},{id:"b"},{jitter:undefined},{lost:undefined},
    {time:8000},{emitted:0},{delay:0},{packets:0}]) {
    const p = new Playout();
    p.read(stats(0));
    p.read(stats(1,{jitter:.04}));
    p.read(stats(2,{jitter:.04,...gap}));
    assert.equal(p.target,0);
  }
});

test("independent route and no network evidence reset the buffer",()=>{
  const p = new Playout();
  for(let i=0;i<=3;i++) p.read(stats(i,{jitter:.012,freezes:i}));
  assert.equal(p.target,20);
  p.read(stats(4,{id:"new"}));
  assert.equal(p.target,0);
  for(let i=5;i<30;i++) p.read(stats(i,{id:"new",freezes:i}));
  assert.equal(p.target,0);
});

test("video receiver capability checks and unchanged values",()=>{
  let calls=0;
  const track={kind:"video"};
  const r={track,get jitterBufferTarget(){return 0},set jitterBufferTarget(v){calls++;throw Error()}};
  assert.equal(setPlayout(r,0),true);
  assert.equal(calls,0);
  assert.equal(setPlayout(r,20),false);
  assert.equal(calls,1);
  assert.equal(setPlayout({track},0),false);
  assert.equal(setPlayout({track:{kind:"audio"},jitterBufferTarget:0},10),false);
});

test("CPU pressure alone preserves bitrate, network pressure can still reduce it",()=>{
  const b = new VideoBudget(1920*1080);
  const start = b.bitrate;
  const slow = {route:"wlan",packets:150,queue:.002,cpu:true,encode:.021,sent:3e6,available:8e6,rtt:.02};
  for(let i=0;i<60;i++) assert.equal(b.sample(slow),start);
  assert.ok(b.sample({...slow,queue:.07})<start);
});

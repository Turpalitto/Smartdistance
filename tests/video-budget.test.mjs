import test from "node:test";
import assert from "node:assert/strict";
import { VideoBudget, VideoSampler } from "../src/videoBudget.ts";
const clean = {route:"a", packets: 120, rtt:.05, queue:.01, encode:.009, available: 9e6, sent: 5e6, cpu:false};
test("preemptively reduces bitrate when RTT and send queue grow together", () => {
  const b = new VideoBudget(1920*1080);
  const initial = b.bitrate;
  b.sample(clean);
  b.sample({...clean,rtt:.07,queue:.016});
  assert.equal(b.bitrate,initial);
  b.sample({...clean,rtt:.09,queue:.022});
  assert.ok(b.bitrate < initial);
});
test("reserves capacity and recovers gradually after eight valid samples", () => {
  const b = new VideoBudget(1920*1080);
  b.sample({...clean,available:1e6});
  assert.equal(b.bitrate,800000);
  for(let i=0;i<7;i++) b.sample(clean);
  assert.equal(b.bitrate,800000);
  b.sample(clean);
  assert.equal(b.bitrate,896000);
  for(let i=0;i<30;i++) b.sample({...clean,sent:100000});
  assert.equal(b.bitrate,896000);
  for(let i=0;i<1000;i++) b.sample(clean);
  assert.ok(b.bitrate <= 1920*1080*2.5);
});
test("static screens, route changes and missing stats break trend and recovery", () => {
  const b = new VideoBudget(1280*720);
  const initial = b.bitrate;
  b.sample(clean);
  b.sample({...clean,rtt:.07,queue:.016});
  b.sample({...clean,route:"b",rtt:.09,queue:.022});
  for(let i=0;i<20;i++) b.sample({...clean,route:"b",packets:0,rtt:.4});
  assert.equal(b.bitrate,initial);
});
test("stats use selected pair and cumulative counter deltas, reject stale route", () => {
  const s = new VideoSampler();
  function report(t,p,f,route="a") {
    return new Map([
      ["v",{id:"v",type:"outbound-rtp",kind:"video",transportId:"t",timestamp:t,packetsSent:p,
        framesEncoded:f,bytesSent:p*1000,totalPacketSendDelay:p*.02,totalEncodeTime:f*.01}],
      ["t",{id:"t",type:"transport",selectedCandidatePairId:route}],
      [route,{id:route,type:"candidate-pair",currentRoundTripTime:.05,availableOutgoingBitrate:3e6}],
      ["stale",{id:"stale",type:"candidate-pair",currentRoundTripTime:.9}]
    ]);
  }
  assert.equal(s.read(report(1000,100,60)),undefined);
  const next=s.read(report(2000,200,120));
  assert.equal(next.packets,100);
  assert.equal(next.rtt,.05);
  assert.equal(next.sent,800000);
  assert.ok(Math.abs(next.queue-.02)<1e-8);
  assert.ok(Math.abs(next.encode-.01)<1e-8);
  assert.equal(s.read(report(3000,300,180,"b")),undefined);
  assert.equal(s.read(report(4000,10,5,"b")),undefined);
});

test("long stable routes do not collapse to the minimum bitrate", () => {
  const b = new VideoBudget(1280*720);
  const initial = b.bitrate;
  for(let i=0;i<60;i++) b.sample({...clean,rtt:.29});
  assert.equal(b.bitrate,initial);
});

import {MotionScale} from "../src/videoBudget.ts";
test("scale only sustained encoder pressure during high resolution motion", () => {
  const scale = new MotionScale(), pixels = 1920*1080;
  const hot = {...clean,encodedFps:36,encode:.021};
  for(let i=0;i<5;i++) assert.equal(scale.sample(hot,false,pixels),1);
  for(let i=0;i<5;i++) assert.equal(scale.sample(hot,true,1280*720),1);
  assert.equal(scale.sample(hot,true,pixels),1);
  assert.equal(scale.sample(hot,true,pixels),1);
  assert.equal(scale.sample(undefined,true,pixels),1);
  for(let i=0;i<2;i++) assert.equal(scale.sample(hot,true,pixels),1);
  assert.equal(scale.sample(hot,true,pixels),1.5);
  for(let i=0;i<11;i++) assert.equal(scale.sample({...clean,encodedFps:60},true,pixels),1.5);
  assert.equal(scale.sample({...clean,encodedFps:60},true,pixels),1);
  for(let i=0;i<3;i++) scale.sample(hot,true,pixels);
  assert.equal(scale.sample(hot,false,pixels),1);
});

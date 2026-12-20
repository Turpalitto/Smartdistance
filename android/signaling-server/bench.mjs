// Local signaling benchmark. No outside hosts and no actual screen, microphone or ICE traffic.
import WebSocket from "ws";
import { once } from "node:events";
import { createServer } from "./server.js";
const count = Number(process.argv[2] || 100);
if (!Number.isInteger(count) || count < 1 || count > 200) throw Error("Use 1..200 pairs");
const server = createServer({port:0, trustCaddy:true, host:"127.0.0.1"});
await once(server,"listening");
const url = "ws://127.0.0.1:" + server.address().port;
const timeout = setTimeout(() => { console.error("Timeout"); process.exit(1); },30000);
const sockets = [];
async function client(i) {
  const ws = new WebSocket(url, {headers:{"X-Forwarded-For":"192.0.2." + i}});
  sockets.push(ws);
  await once(ws,"open");
  const reply = async (target, message, expected) => {
    const next = once(target,"message");
    ws.send(JSON.stringify(message));
    const data = JSON.parse((await next)[0]);
    if (data.type !== expected) throw Error(data.type);
    return data;
  };
  return {ws,reply,id:(await reply(ws,{type:"register"},"registered")).id};
}
try {
  const start = performance.now();
  const pairs = await Promise.all(Array.from({length:count}, (_,i) => Promise.all([client(i+1),client(i+1)])));
  const opened = performance.now();
  const times = await Promise.all(pairs.map(async ([viewer,host]) => {
    const t = performance.now();
    await viewer.reply(host.ws,{type:"connect",to:host.id,pass:"123456"},"connect");
    await host.reply(viewer.ws,{type:"accepted",to:viewer.id},"accepted");
    for (let i=0;i<2;i++) {
      await viewer.reply(host.ws,{type:"offer",to:host.id,sdp:"x".repeat(4096)},"offer");
      await host.reply(viewer.ws,{type:"answer",to:viewer.id,sdp:"y".repeat(4096)},"answer");
    }
    return performance.now()-t;
  }));
  times.sort((a,b)=>a-b);
  console.log(JSON.stringify({pairs:count,openMs:opened-start,p50Ms:times[Math.ceil(count*.5)-1],
    p95Ms:times[Math.ceil(count*.95)-1],rssMiB:process.memoryUsage().rss/1048576}));
} finally {
  clearTimeout(timeout);
  for (const ws of sockets) ws.terminate();
  server.close();
}

import test from "node:test";
import assert from "node:assert/strict";
import { once } from "node:events";
import WebSocket from "ws";
import { createServer } from "./server.js";

async function setup(t, timeout, trustCaddy = false) {
  const server = createServer({port:0, timeout, trustCaddy});
  await once(server,"listening");
  t.after(() => {
    for (const socket of server.clients) socket.terminate();
    server.close();
  });
  return Promise.all([0,1,2].map(async (i) => {
    const ws = new WebSocket("ws://127.0.0.1:" + server.address().port,
      {headers: {"X-Forwarded-For": "192.0.2." + (i + 1)}});
    await once(ws,"open");
    const queue = [], reads = [];
    ws.on("message", raw => {
      const m = JSON.parse(raw);
      if (reads.length) reads.shift()(m);
      else queue.push(m);
    });
    const read = () => queue.length ? Promise.resolve(queue.shift()) : new Promise(resolve => reads.push(resolve));
    const send = (type,to,extra={}) => ws.send(JSON.stringify({type,to,...extra}));
    send("register");
    const {id} = await read();
    return {ws,id,read,send};
  }));
}

test("pairing requires consent, binds sender and ends on disconnect", {timeout:3000}, async t => {
  const [a,b,c] = await setup(t);
  a.ws.send("null");
  a.send("connect",b.id,{pass:"123456"});
  assert.equal((await b.read()).from,a.id);
  a.send("offer",b.id,{sdp:"early"});
  c.send("connect",b.id,{pass:"123456"});
  assert.equal((await c.read()).reason,"busy");
  b.send("accepted",a.id);
  assert.equal((await a.read()).type,"accepted");
  c.send("bye",b.id);
  a.send("offer",b.id,{from:c.id,sdp:"confirmed"});
  assert.deepEqual(await b.read(),{type:"offer",from:a.id,sdp:"confirmed"});
  a.ws.close();
  assert.equal((await b.read()).type,"bye");
});

test("expired requests release both devices", {timeout:3000}, async t => {
  const [a,b] = await setup(t,60);
  a.send("connect",b.id,{pass:"123456"});
  await b.read();
  assert.equal((await b.read()).type,"bye");
  assert.equal((await a.read()).reason,"timeout");
  a.send("connect",b.id,{pass:"123456"});
  assert.equal((await b.read()).type,"connect");
  b.send("rejected",a.id);
  assert.equal((await a.read()).type,"rejected");
});

for (const trust of [false, true]) {
  test("forwarded IP requires explicit proxy trust " + trust, {timeout:3000}, async t => {
    const [a,b] = await setup(t, 45000, trust);
    for (let i=0; i<13; i++) {
      a.send("connect",a.id);
      assert.equal((await a.read()).reason, i < 12 ? "not_found" : "rate_limited");
    }
    b.send("connect",b.id);
    assert.equal((await b.read()).reason, trust ? "not_found" : "rate_limited");
  });
}

test("voice needs both peers to opt in", {timeout:3000}, async t => {
  const [a,b] = await setup(t);
  for (const [ask, accept] of [[false,true],[true,false],[true,true]]) {
    a.send("connect",b.id,{pass:"123456",voice:ask});
    assert.equal((await b.read()).voice,ask);
    b.send("accepted",a.id,{voice:accept});
    assert.equal((await a.read()).voice,ask && accept);
    a.send("bye",b.id);
    assert.equal((await b.read()).type,"bye");
  }
});

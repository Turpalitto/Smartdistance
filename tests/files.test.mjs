// Node 22.18+ with native TypeScript type stripping.
import test from "node:test";
import assert from "node:assert/strict";
import { setTimeout as sleep } from "node:timers/promises";
import { createTransfer, MAX_BYTES } from "../src/fileTransfer.ts";

function pair(t) {
  const endpoints = [{}, {}];
  for (const [i, side] of endpoints.entries()) {
    const other = endpoints[1-i];
    side.frames = [];
    side.view = {phase:"idle"};
    side.transfer = createTransfer({
      subscribe(fn) {
        side.receive = fn;
        return () => { side.receive = undefined; };
      },
      buffered: () => side.buffer ?? 0,
      send(frame) {
        const data = JSON.parse(frame.slice(5));
        side.frames.push(data);
        side.modify?.(data);
        if (!side.skip?.(data)) queueMicrotask(() => other.receive?.("file:" + JSON.stringify(data)));
      },
    }, view => { side.view = view; });
    t.after(() => side.transfer.dispose());
  }
  return endpoints;
}

async function until(predicate) {
  for (let i=0; i<200; i++) {
    if (predicate()) return;
    await sleep(5);
  }
  assert.fail("Transfer did not reach expected state");
}

async function start(a,b,bytes) {
  a.transfer.offer(new File([bytes], "проба.bin"));
  await until(() => b.view.phase === "offer");
  assert.deepEqual(a.frames.map(f=>f.type), ["offer"]);
  b.transfer.accept(b.view.id);
}

for (const length of [0,1,9216,1048579]) {
  test("Consent and byte-for-byte integrity for " + length + " bytes", async t => {
    const [a,b] = pair(t);
    const bytes = Uint8Array.from({length}, (_,i) => i%256);
    await start(a,b,bytes);
    await until(() => b.view.phase === "ready" && a.view.phase === "idle");
    assert.match(a.view.notice,/SHA-256/);
    const link = b.view.url;
    const response = await fetch(link);
    assert.deepEqual(new Uint8Array(await response.arrayBuffer()), bytes);
    b.transfer.cancel(b.view.id);
    await assert.rejects(() => fetch(link));
  });
}

test("Invalid offers and data before acceptance do not allocate a download", async t => {
  const [a,b] = pair(t);
  const id = crypto.randomUUID();
  for (const size of [-1,0.5,MAX_BYTES+1,"3"]) {
    b.receive("file:" + JSON.stringify({id,type:"offer",name:"bad",size}));
    assert.equal(b.view.phase, "idle");
  }
  a.transfer.offer(new File(["x"],"../file\u202etest"));
  await until(() => b.view.phase === "offer");
  assert.equal(b.view.name, "_file_test");
  b.receive("file:" + JSON.stringify({id:b.view.id,type:"part",bytes:"eA==",offset:0}));
  assert.equal(b.view.phase,"offer");
  b.transfer.cancel(b.view.id);
  await until(() => a.view.phase === "idle");
  assert.deepEqual(a.frames.map(f=>f.type), ["offer"]);
});

test("Flow control bounds unacknowledged chunks and honors remote cancellation", async t => {
  const [a,b] = pair(t);
  a.buffer = 512 * 1024;
  b.skip = f => f.type === "ack";
  await start(a,b,new Uint8Array(1024*1024));
  await until(() => a.view.phase === "sending");
  await sleep(50);
  assert.equal(a.frames.length,1);
  a.buffer = 0;
  await until(() => a.frames.length === 13);
  b.transfer.cancel(b.view.id);
  await until(() => a.view.phase === "idle");
  assert.equal(a.frames.filter(f => f.type === "part").length,12);
});

for (const fault of ["hash","offset"]) {
  test("Rejects corrupt " + fault, async t => {
    const [a,b] = pair(t);
    a.modify = f => {
      if (f.type === "part") {
        if (fault === "offset") f.offset++;
        else f.bytes = "AQ==";
      }
    };
    await start(a,b,new Uint8Array([0]));
    await until(() => b.view.phase === "idle" && a.view.phase === "idle");
    assert.equal(b.view.url, undefined);
    assert.match(b.view.notice, fault==="hash" ? /сумма/ : /Ошибка/);
  });
}

test("queue waits for release and requires a separate acceptance", async t => {
  const [a,b] = pair(t);
  a.transfer.enqueue([new File(["1"],"one"),new File(["2"],"two"),new File(["3"],"three")]);
  await until(() => b.view.phase === "offer");
  assert.equal(a.view.pending,2);
  b.transfer.accept(b.view.id);
  await until(() => b.view.phase === "ready" && a.view.phase === "idle");
  assert.equal(a.frames.filter(m=>m.type==="offer").length,1);
  b.transfer.cancel(b.view.id);
  await until(() => b.view.phase === "offer");
  assert.equal(b.view.name,"two");
  assert.equal(a.view.pending,1);
  b.transfer.cancel(b.view.id);
  await until(() => a.view.phase === "idle");
  assert.equal(a.view.pending,0);
  assert.equal(a.frames.filter(m=>m.type==="offer").length,2);
});

test("clearing queue leaves current transfer intact", async t => {
  const [a,b] = pair(t);
  a.transfer.enqueue([new File(["A"],"a"),new File(["B"],"b")]);
  a.transfer.clearQueue();
  await until(()=>b.view.phase==="offer");
  b.transfer.accept(b.view.id);
  await until(()=>b.view.phase==="ready");
  assert.equal(await (await fetch(b.view.url)).text(),"A");
  b.transfer.cancel(b.view.id);
  await sleep(20);
  assert.equal(a.frames.filter(m=>m.type==="offer").length,1);
});

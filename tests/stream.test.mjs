import test from "node:test";
import assert from "node:assert/strict";
import {createHash} from "node:crypto";
import {setTimeout as wait} from "node:timers/promises";
import {createTransfer, MAX_BYTES} from "../src/fileTransfer.ts";

function setup(t, select, alter = () => {}) {
  const endpoints = [{},{}];
  for (const [i, side] of endpoints.entries()) {
    side.link = createTransfer({
      subscribe(fn) { side.recv = fn; return () => { side.recv = undefined; }; },
      buffered: () => 0,
      send(frame) {
        const updated = alter(frame) ?? frame;
        queueMicrotask(() => endpoints[1-i].recv?.(updated));
      },
    }, v => { side.view = v; }, select);
    t.after(() => side.link.dispose());
  }
  return endpoints;
}

async function until(fn, timeout = 10000) {
  const deadline = Date.now()+timeout;
  while (!fn()) {
    if (Date.now() > deadline) assert.fail("stream timeout");
    await wait(5);
  }
}

test("streaming never reads the entire file and commits only after validation", async t => {
  const size = (process.env.SD_LARGE_TEST === "1" ? 2**31 : MAX_BYTES)+17;
  let received = 0, committed = false, aborted = false, read = 0;
  const incoming = createHash("sha256"), expected = createHash("sha256");
  const [a,b] = setup(t, async () => ({
    async write(bytes) { incoming.update(bytes); received += bytes.length; },
    async close() { committed = true; },
    async abort() { aborted = true; }
  }));
  a.link.offer({size,name:"demo.bin",slice(start,end) {
    assert.equal(start,read);
    assert.ok(end-start <= 12*9216);
    const bytes = new Uint8Array(end-start).fill(Math.floor(start/9216)%251);
    expected.update(bytes);
    read = end;
    return { async arrayBuffer() { return bytes.buffer; } };
  }});
  await until(() => b.view?.phase === "offer");
  assert.equal(read,0);
  await b.link.accept(b.view.id);
  await until(() => a.view.phase === "idle", 600000);
  assert.equal(received,size);
  assert.equal(read,size);
  assert.ok(committed && !aborted);
  assert.equal(incoming.digest("hex"),expected.digest("hex"));
  console.log("Verified stream bytes",size);
});

test("cancel pending picker aborts late sink and does not read the file", async t => {
  let open, aborted = false;
  const [a,b] = setup(t, () => new Promise(resolve => {open = resolve;}));
  a.link.offer({size:MAX_BYTES+1,name:"a.bin",slice() { assert.fail(); }});
  await until(() => b.view?.phase === "offer");
  const pending = b.link.accept(b.view.id);
  b.link.cancel(b.view.id);
  open({ async abort(){ aborted = true; } });
  await pending;
  assert.ok(aborted);
  await until(() => a.view.phase === "idle");
});

test("write errors abort the pending file", async t => {
  let aborted = false;
  const [a,b] = setup(t, async () => ({
    async write() { throw Error("disk full"); },
    async close() { assert.fail(); },
    async abort() { aborted = true; }
  }));
  a.link.offer({size:MAX_BYTES+1,name:"b.bin",slice(start,end) {return new Blob([new Uint8Array(end-start)]);}});
  await until(() => b.view?.phase === "offer");
  await b.link.accept(b.view.id);
  await until(() => a.view.phase === "idle");
  assert.ok(aborted);
  assert.match(b.view.notice,/записи/);
});

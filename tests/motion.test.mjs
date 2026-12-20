import test from "node:test";
import assert from "node:assert/strict";
import { MotionMap, WIDTH, HEIGHT } from "../src/motion.ts";

const frame = value => new Uint8ClampedArray(WIDTH * HEIGHT * 4).fill(value);
test("static content, isolated changes and scrolling get distinct modes", () => {
  const m = new MotionMap();
  for (let i=0;i<8;i++) m.sample(frame(i%2));
  assert.equal(m.mode, "idle");
  const local = frame(0);
  local.fill(255,0,20);
  m.sample(local);
  assert.equal(m.mode,"detail");
  m.sample(frame(255));
  assert.equal(m.mode,"detail");
  m.sample(frame(0));
  assert.equal(m.mode,"motion");
  for (let i=0;i<3;i++) m.sample(frame(0));
  assert.equal(m.mode,"detail");
  assert.throws(() => m.sample(new Uint8ClampedArray(0)));
});

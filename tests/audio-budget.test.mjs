import test from "node:test";
import assert from "node:assert/strict";
import { AudioBudget } from "../src/audioBudget.ts";
test("brief loss, missing observations, sustained pressure and recovery", () => {
  const b = new AudioBudget();
  assert.equal(b.sample(.1,.2),40000);
  b.sample();
  assert.equal(b.sample(.1,.2),40000);
  assert.equal(b.sample(.1,.2),28000);
  for(let i=0;i<20;i++) b.sample(.08,.2);
  assert.equal(b.rate,16000);
  for(let i=0;i<5;i++) b.sample(0,.1);
  assert.equal(b.rate,16000);
  assert.equal(b.sample(0,.1),22000);
  for(let i=0;i<40;i++) b.sample(0,.1);
  assert.equal(b.rate,40000);
});

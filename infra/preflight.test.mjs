import test from "node:test";
import assert from "node:assert/strict";
import { check, health } from "./preflight.mjs";
const host = "assist.my-domain.org", ip = "8.8.8.8";
const local = () => ({eth0:[{address:ip, internal:false}]});
test("deployment requires matching single public A record and local interface", async () => {
  await check(host,ip,async()=>[ip],local);
  await assert.rejects(check(host,ip,async()=>[ip],()=>({})),/интерфейсу/);
  await assert.rejects(check(host,ip,async()=>[ip,"8.8.4.4"],local),/A-запись/);
  await assert.rejects(check(host,"127.0.0.1",async()=>[],local),/public IPv4/);
});
test("health probe checks HTTPS response body and refuses redirects", async () => {
  await health(host,async (url,options) => {
    assert.equal(url,"https://"+host+"/healthz");
    assert.equal(options.redirect,"error");
    return Response.json({ok:true});
  });
  await assert.rejects(health(host, async()=>Response.json({ok:false})));
  await assert.rejects(health(host, async()=>new Response(null,{status:503})));
});

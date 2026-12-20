import test from "node:test";
import assert from "node:assert/strict";
import { createServer } from "node:http";
import { once } from "node:events";
import { makeIssuer } from "./issuer.mjs";
import { render } from "./config.mjs";

const domain = "relay.demo.ru";
const secret = "a".repeat(64);

test("reject non-public relay addresses and config injection", () => {
  for (const ip of ["10.1.1.1", "127.0.0.1", "169.254.169.254", "::1", "0.0.0.0", "224.1.2.3"]) {
    assert.throws(() => render(domain, ip, secret));
  }
  assert.throws(() => render(domain + "\nno-auth", "8.8.8.8", secret));
  assert.match(render(domain, "8.8.8.8", secret), /denied-peer-ip=10\.0\.0\.0-/);
});

test("invites are short lived, single use and bound to the web origin", async t => {
  let now = 100000;
  const issuer = makeIssuer(domain, secret, () => now);
  const server = createServer(issuer.handle).listen(0, "127.0.0.1");
  t.after(() => server.close());
  await once(server, "listening");
  const url = "http://127.0.0.1:" + server.address().port;
  const exchange = (token, origin = "https://" + domain) =>
    fetch(url + "/api/ice", {method:"POST", headers:{origin, authorization:"Bearer " + token}});
  assert.equal((await fetch(url + "/healthz")).status, 200);
  assert.equal((await fetch(url + "/invite", { method:"POST" })).status, 404);
  const token = issuer.mint();
  assert.equal((await exchange(token, "https://other.demo.ru")).status, 403);
  const response = await exchange(token);
  assert.equal(response.status, 200);
  assert.equal(response.headers.get("cache-control"), "no-store");
  const body = await response.json();
  assert.equal(body.expiresAt, now + 3600);
  assert.ok(body.iceServers[0].username.startsWith(body.expiresAt + ":"));
  assert.ok(!JSON.stringify(body).includes(secret));
  assert.equal((await exchange(token)).status, 401);
  const expired = issuer.mint();
  now += 300;
  assert.equal((await exchange(expired)).status, 401);
  for (let i=0; i<29; i++) assert.equal((await exchange("invalid")).status, 401);
  const next = issuer.mint();
  assert.equal((await exchange(next)).status, 429);
  now += 60;
  assert.equal((await exchange(next)).status, 200);
});

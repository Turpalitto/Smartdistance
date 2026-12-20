import { createServer } from "node:http";
import { randomBytes, createHmac } from "node:crypto";
import { pathToFileURL } from "node:url";
import { isIP } from "node:net";
import { readConfig } from "./config.mjs";

export function credentials(domain, secret, now) {
  const expiresAt = now + 3600;
  const username = expiresAt + ":" + randomBytes(12).toString("hex");
  const credential = createHmac("sha1", secret).update(username).digest("base64");
  return {
    expiresAt,
    iceServers: [
      { urls: ["turn:" + domain + ":3478?transport=udp", "turn:" + domain + ":3478?transport=tcp"],
        username, credential },
      { urls: "stun:" + domain + ":3478" }
    ]
  };
}

export function makeIssuer(domain, secret, now = () => Math.floor(Date.now() / 1000)) {
  const tickets = new Map(), attempts = new Map();
  function prune(map, time) {
    for (const [key, record] of map) if (record.exp <= time) map.delete(key);
  }

  function mint() {
    const time = now();
    prune(tickets, time);
    if (tickets.size >= 256) return null;
    const token = randomBytes(24).toString("base64url");
    tickets.set(token, { exp: time + 300 });
    return token;
  }

  function handle(req, res) {
    const respond = (code, payload = {}) => {
      res.writeHead(code, { "content-type": "application/json", "cache-control": "no-store" });
      res.end(JSON.stringify(payload));
    };
    if (req.method === "GET" && req.url === "/healthz") return respond(200, { ok: true });
    if (req.url !== "/api/ice") return respond(404);
    if (req.method !== "POST") return respond(405);
    if (req.headers.origin && req.headers.origin !== "https://" + domain) return respond(403);
    const time = now();
    const forwarded = req.headers["x-forwarded-for"];
    const ip = isIP(forwarded || "") ? forwarded : req.socket.remoteAddress;
    let bucket = attempts.get(ip);
    if (!bucket || bucket.exp <= time) {
      if (attempts.size >= 10000) {
        prune(attempts, time);
        if (attempts.size >= 10000) return respond(429);
      }
      bucket = { exp: time + 60, count: 0 };
      attempts.set(ip, bucket);
    }
    if (++bucket.count > 30) return respond(429);

    const token = /^Bearer ([A-Za-z0-9_-]{32})$/.exec(req.headers.authorization || "")?.[1];
    const record = tickets.get(token);
    if (!record || record.exp <= time) return respond(401);
    tickets.delete(token);
    return respond(200, credentials(domain, secret, time));
  }
  return { mint, handle };
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  if (process.argv[2] === "invite") {
    const response = await fetch("http://127.0.0.1:9091/invite", { method: "POST" });
    if (!response.ok) throw new Error("No more invites available");
    console.log(await response.text());
  } else {
    const { DOMAIN, PUBLIC_IP } = process.env;
    const secret = readConfig("/run/turnserver.conf", DOMAIN, PUBLIC_IP);
    const issuer = makeIssuer(DOMAIN, secret);
    // Never publish the admin port. Only accessible inside this container.
    createServer((req, res) => {
      const token = req.method === "POST" && req.url === "/invite" && issuer.mint();
      res.writeHead(token ? 200 : 403, { "cache-control": "no-store" });
      res.end(token || "");
    }).listen(9091, "127.0.0.1");
    createServer(issuer.handle).listen(9090, "0.0.0.0");
  }
}

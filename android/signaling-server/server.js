// WebSocket signaling only. Terminate TLS at a trusted reverse proxy.
// Never log frames, which include temporary pairing codes.
import { WebSocketServer, WebSocket } from "ws";
import { isIP } from "node:net";
import { randomInt } from "node:crypto";
import { pathToFileURL } from "node:url";

const idPattern = /^[1-9][0-9]{8}$/;
const messages = new Set(["offer", "answer", "ice", "bye", "error", "accepted", "rejected"]);

export function createServer({port = 8080, timeout = 45000, trustCaddy = false, host, capacity = 500} = {}) {
  if (!Number.isInteger(capacity) || capacity < 2 || capacity > 50000) throw Error("Invalid capacity");
  const wss = new WebSocketServer({port, host, maxPayload: 65536});
  const clients = new Map(), attempts = new Map();
  function send(ws, data) {
    if (ws.readyState !== WebSocket.OPEN) return;
    if (ws.bufferedAmount > 512 * 1024) return ws.terminate();
    ws.send(JSON.stringify(data));
  }
  function unlink(ws, notify = false) {
    const pair = ws.pair;
    if (!pair) return;
    clearTimeout(pair.timer);
    const other = pair.host === ws ? pair.viewer : pair.host;
    ws.pair = other.pair = null;
    if (notify) send(other, {type:"bye", from:ws.id});
  }
  function allow(ip) {
    const now = Date.now();
    const bucket = attempts.get(ip);
    if (!bucket || now >= bucket.expires) {
      if (!bucket && attempts.size >= 10000) return false;
      attempts.set(ip, {expires: now + 60000, count:1});
      return true;
    }
    return ++bucket.count <= 12;
  }
  wss.on("connection", (ws, req) => {
    if (clients.size >= capacity) return ws.close(1013, "Server busy");
    const forwarded = req.headers["x-forwarded-for"];
    const ip = trustCaddy && isIP(forwarded || "") ? forwarded : req.socket.remoteAddress;
    do { ws.id = String(randomInt(100000000, 1000000000)); } while (clients.has(ws.id));
    clients.set(ws.id, ws);
    ws.alive = true;
    ws.on("pong", () => { ws.alive = true; });
    ws.on("error", () => ws.terminate());
    ws.on("close", () => {
      unlink(ws, true);
      clients.delete(ws.id);
    });
    ws.on("message", (raw, binary) => {
      if (binary) return;
      let m;
      try { m = JSON.parse(raw.toString()); } catch { return; }
      if (!m || typeof m.type !== "string") return;
      const type = m.type;
      if (type === "register") return send(ws, {type:"registered", id:ws.id});
      if (typeof m.to !== "string" || !idPattern.test(m.to)) return;
      const target = clients.get(m.to);
      const error = reason => send(ws, {type:"error", reason});
      if (type === "connect") {
        if (!allow(ip)) return error("rate_limited");
        if (!target || target === ws) return error("not_found");
        if (ws.pair || target.pair) return error("busy");
        if (typeof m.pass !== "string" || !/^[0-9]{6}$/.test(m.pass)) return error("bad_pass");
        const pair = {viewer: ws, host: target, accepted:false, voice:m.voice === true};
        ws.pair = target.pair = pair;
        pair.timer = setTimeout(() => {
          if (ws.pair === pair) { unlink(ws, true); error("timeout"); }
        }, timeout);
        return send(target, {type, from:ws.id, pass:m.pass, voice:pair.voice, name:typeof m.name === "string" ? m.name.slice(0,40) : ""});
      }
      const pair = ws.pair;
      if (!messages.has(type) || !pair || !target || target === ws || target.pair !== pair) return;
      if (type === "accepted" || type === "rejected") {
        if (pair.host !== ws || pair.accepted) return;
        clearTimeout(pair.timer);
        pair.accepted = true;
      }
      if (type === "bye" || type === "rejected" || type === "error") unlink(ws);
      else if (!pair.accepted) return;
      if ((type === "offer" && ws !== pair.viewer) || (type === "answer" && ws !== pair.host)) return;
      const {sdp, mid, idx, cand, reason} = m;
      send(target, {type, from:ws.id, ...(type === "accepted" ? {voice:pair.voice && m.voice === true, av1:m.av1 === true, hevc:m.hevc === true} : {}), sdp, mid, idx, cand, reason});
    });
  });
  const heartbeat = setInterval(() => {
    for (const [ip, b] of attempts) if (b.expires <= Date.now()) attempts.delete(ip);
    for (const ws of wss.clients) {
      if (!ws.alive) ws.terminate();
      else { ws.alive = false; ws.ping(); }
    }
  }, 20000);
  wss.on("close", () => clearInterval(heartbeat));
  return wss;
}
if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  const port = Number(process.env.PORT || 8080);
  createServer({port, capacity:Number(process.env.MAX_CLIENTS || 500), trustCaddy: process.env.TRUST_CADDY === "1"}).on("listening", () => console.log("Smartdistance signaling", port));
}

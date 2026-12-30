import type { DataConnection, PeerOptions } from "peerjs";

export const selfHosted = import.meta.env.VITE_SELF_HOSTED === "1";
export const defaultIce = () => [{ urls: "stun:" + location.hostname + ":3478" }];

export function peerOptions(): PeerOptions {
  if (import.meta.env.DEV && import.meta.env.VITE_LOCAL_PEER === "1") {
    return { host: "127.0.0.1", port: 9000, secure: false, config: { iceServers: [{ urls: "stun:127.0.0.1:3478" }] } };
  }
  if (!selfHosted) return {};
  return {
    host: location.hostname, port: Number(location.port) || 443,
    secure: true, path: "/peer/", config: { iceServers: defaultIce() },
  };
}

export async function exchangeTicket(ticket: string) {
  if (!selfHosted || location.protocol !== "https:" || !ticket.trim()) throw Error();
  const response = await fetch("/api/ice", {
    method: "POST", headers: { Authorization: "Bearer " + ticket.trim() },
    cache: "no-store", credentials: "omit", redirect: "error", signal: AbortSignal.timeout(10000),
  });
  if (!response.ok) throw Error();
  const { iceServers, expiresAt } = await response.json();
  if (!Number.isSafeInteger(expiresAt) || expiresAt <= Date.now() / 1000 ||
      !Array.isArray(iceServers) || !iceServers.length || iceServers.length > 8) throw Error();
  let turn = false;
  for (const entry of iceServers) {
    const urls = Array.isArray(entry.urls) ? entry.urls : [entry.urls];
    if (!urls.length || urls.length > 8) throw Error();
    for (const url of urls) {
      if (typeof url !== "string" || !/^(?:turns?|stun):[a-z0-9.-]+:\d{1,5}(?:\?transport=(?:udp|tcp))?$/i.test(url)
        || url.split(":")[1].toLowerCase() !== location.hostname.toLowerCase()) throw Error();
      if (url.startsWith("turn")) {
        if (!entry.username || !entry.credential) throw Error();
        turn = true;
      }
    }
  }
  if (!turn) throw Error();
  return { iceServers: iceServers as RTCIceServer[], expiresAt: expiresAt as number };
}

// Each link belongs to a single accepted connection, including queued callbacks.
export function sessionLink(c: DataConnection, allowed: () => boolean) {
  const handlers = new Set<(frame: string) => void>();
  function valid(frame: string) {
    return (frame.startsWith("file:") && frame.length <= 14000)
      || (frame.startsWith("doc:") && frame.length <= 12100)
      || (frame.startsWith("lens:") && frame.length <= 4200)
      || (frame.startsWith("ink:") && frame.length <= 1024);
  }
  return {
    send(frame: string) {
      if (!allowed() || !c.open || !valid(frame)) return;
      c.send(frame);
    },
    subscribe(handler: (frame: string) => void) {
      handlers.add(handler);
      return () => { handlers.delete(handler); };
    },
    receive(frame: string) {
      if (allowed() && valid(frame)) for (const handler of handlers) handler(frame);
    },
    buffered: () => allowed() && c.open ? c.dataChannel.bufferedAmount : Infinity,
  };
}

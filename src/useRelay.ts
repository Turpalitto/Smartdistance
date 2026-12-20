import { defaultIce, exchangeTicket, peerOptions, selfHosted, sessionLink } from "./SessionLink";
import { useEffect, useRef, useState } from "react";
import Peer, { type DataConnection, type MediaConnection } from "peerjs";
const prefix = "relay-web-v1-";
export const format = (s: string) => s.replace(/(\d{3})(?=\d)/g, "$1 ");
function readHistory() {
  try {
    const rows: unknown = JSON.parse(localStorage.relayHistory || "[]");
    return Array.isArray(rows) ? rows.filter(row => typeof row?.id === "string" && /^\d{9}$/.test(row.id) && typeof row.date === "string").slice(0,30) : [];
  } catch { return []; }
}
export function useRelay(notify: (s: string) => void) {
  const [id] = useState(() =>
    String(
      100000000 + (crypto.getRandomValues(new Uint32Array(1))[0] % 900000000),
    ),
  );
  const [online, setOnline] = useState(false),
    [phase, setPhase] = useState(""),
    [other, setOther] = useState(""),
    [received, setReceived] = useState(""),
    [stream, setStream] = useState<MediaStream>();
  const [source, setSource] = useState<MediaStream>();
  const [channel, setChannel] = useState<ReturnType<typeof sessionLink>>();
  const [relayExpiry, setRelayExpiry] = useState(0);
  const picking = useRef(false);
  const [history, setHistory] = useState<{ id: string; date: string }[]>(() =>
    readHistory(),
  );
  const peer = useRef<Peer | null>(null),
    conn = useRef<DataConnection | null>(null),
    media = useRef<MediaConnection | null>(null),
    capture = useRef<MediaStream | null>(null),
    accepted = useRef(false),
    outgoing = useRef(false);
  function end(message = "") {
    const c = conn.current;
    conn.current = null;
    setChannel(undefined);
    accepted.current = false;
    c?.close();
    const call = media.current;
    media.current = null;
    call?.close();
    setSource(undefined);
    capture.current?.getTracks().forEach((t) => t.stop());
    capture.current = null;
    setReceived("");
    setStream(undefined);
    setPhase("");
    if (message) notify(message);
  }
  function bind(c: DataConnection, out: boolean) {
    if (conn.current || !/^relay-web-v1-\d{9}$/.test(c.peer)) {
      c.close();
      return;
    }
    conn.current = c;
    const link = sessionLink(c, () => conn.current === c && accepted.current);
    setChannel(link);
    outgoing.current = out;
    setOther(c.peer.slice(prefix.length));
    if (out) setPhase("wait");
    else if (c.open) setPhase("incoming");
    else {
      setPhase("opening");
      c.on("open", () => { if (conn.current === c) setPhase("incoming"); });
    }
    c.on("close", () => {
      if (conn.current === c) end("Соединение закрыто");
    });
    c.on("error", () => {
      if (conn.current === c) end("Ошибка соединения");
    });
    c.on("data", (d) => {
      if (conn.current !== c) return;
      if (d === "ok" && out && !accepted.current) {
        accepted.current = true;
        setPhase("active");
      } else if (
        accepted.current &&
        typeof d === "string" &&
        d.startsWith("text:")
      )
        setReceived(d.slice(5, 4005));
      else if (typeof d === "string") link.receive(d);
    });
  }
  useEffect(() => {
    // React development remounts must not register the same peer twice.
    let dispose: (() => void) | undefined;
    const start = window.setTimeout(() => {
      const p = new Peer(prefix + id, peerOptions());
      peer.current = p;
      p.on("open", () => setOnline(true));
      p.on("disconnected", () => setOnline(false));
      p.on("connection", (c) => bind(c, false));
      p.on("error", (e) => {
        if (conn.current && !accepted.current)
          end("Устройство недоступно. Проверьте ID.");
        if (e.type === "network") setOnline(false);
      });
      p.on("call", (m) => {
        if (m.metadata?.kind === "voice-v1") {
          if (!accepted.current || conn.current?.peer !== m.peer) m.close();
          return;
        }
        if (
          !accepted.current ||
          !outgoing.current ||
          conn.current?.peer !== m.peer ||
          media.current
        ) {
          m.close();
          return;
        }
        media.current = m;
        m.on("stream", (s) => {
          if (media.current !== m) return;
          for (const receiver of m.peerConnection.getReceivers()) {
            if (receiver.track.kind !== "video" || !("jitterBufferTarget" in receiver)) continue;
            try { receiver.jitterBufferTarget = 0; } catch { /* browser controls playout */ }
          }
          setStream(s);
        });
        m.on("close", () => {
          if (media.current !== m) return;
          media.current = null;
          setStream(undefined);
        });
        m.answer();
      });
      const timer = setInterval(() => {
        if (p.disconnected && !p.destroyed) p.reconnect();
      }, 6000);
      const stop = () => end();
      window.addEventListener("pagehide", stop);
      dispose = () => {
        window.removeEventListener("pagehide", stop);
        clearInterval(timer);
        end();
        p.destroy();
      };
    }, 0);
    return () => {
      clearTimeout(start);
      dispose?.();
    };
  }, [id]);
  useEffect(() => {
    if (phase === "wait" || phase === "incoming" || phase === "opening") {
      const t = setTimeout(() => end("Время ожидания истекло"), 45000);
      return () => clearTimeout(t);
    }
    if (phase === "active")
      setHistory((h) =>
        [{ id: other, date: new Date().toLocaleString("ru") }, ...h].slice(
          0,
          30,
        ),
      );
  }, [phase, other]);
  useEffect(() => {
    try { localStorage.relayHistory = JSON.stringify(history); } catch { /* private browsing */ }
  }, [history]);
  useEffect(() => {
    if (!relayExpiry) return;
    const timer = window.setTimeout(() => {
      const p = peer.current;
      if (p) p.options.config = { iceServers: defaultIce() };
      setRelayExpiry(0);
    }, Math.max(0, relayExpiry * 1000 - Date.now()));
    return () => clearTimeout(timer);
  }, [relayExpiry]);

  async function enableRelay(ticket: string) {
    const p = peer.current;
    if (!p || conn.current) throw Error();
    const result = await exchangeTicket(ticket);
    if (peer.current !== p || conn.current) throw Error();
    p.options.config = { iceServers: result.iceServers };
    setRelayExpiry(result.expiresAt);
  }

  function connect(target: string) {
    if (target.length !== 9) return notify("Введите 9 цифр ID");
    if (target === id) return notify("Введите ID другого устройства");
    if (!online) return notify("Нет связи с сервером. Повторите позже.");
    bind(peer.current!.connect(prefix + target, { reliable: true }), true);
  }
  function accept() {
    if (!conn.current?.open) return notify("Канал ещё не готов");
    accepted.current = true;
    conn.current.send("ok");
    setPhase("active");
  }
  async function share() {
    const c = conn.current;
    if (!accepted.current || outgoing.current || picking.current || capture.current) return;
    if (!navigator.mediaDevices?.getDisplayMedia)
      return notify(
        "Этот браузер не поддерживает показ экрана. Попробуйте с компьютера.",
      );
    try {
      picking.current = true;
      const s = await navigator.mediaDevices.getDisplayMedia({
        video: { frameRate: { ideal: 60, max: 60 } },
        audio: false,
      });
      if (!c || conn.current !== c) {
        s.getTracks().forEach((t) => t.stop());
        return;
      }
      capture.current = s;
      setSource(s);
      s.getVideoTracks()[0].onended = () => {
        if (capture.current === s) stopShare();
      };
    } catch {
      notify("Показ экрана не начат");
    } finally {
      picking.current = false;
    }
  }
  function stopShare() {
    const call = media.current;
    media.current = null;
    call?.close();
    capture.current?.getTracks().forEach(t => t.stop());
    capture.current = null;
    setSource(undefined);
  }
  function broadcast(filtered: MediaStream) {
    const c = conn.current;
    if (!c?.open || !accepted.current || outgoing.current || !capture.current || media.current) return false;
    const call = peer.current?.call(c.peer, filtered);
    if (!call) return false;
    media.current = call;
    const pc = call.peerConnection;
    const tune = async () => {
      if (pc.connectionState !== "connected" || media.current !== call) return;
      const sender = pc.getSenders().find(s => s.track?.kind === "video");
      if (!sender?.track) return;
      const settings = sender.track.getSettings();
      const pixels = (settings.width || 1280) * (settings.height || 720);
      const params = sender.getParameters();
      if (params.encodings.length !== 1) return;
      params.degradationPreference = "maintain-resolution";
      params.encodings[0].maxBitrate = Math.round(Math.max(550000, Math.min(3500000, pixels * 1.25)));
      await sender.setParameters(params);
    };
    pc.addEventListener("connectionstatechange", () => {
      void tune().catch(() => { /* preserve browser defaults if unsupported */ });
    });
    const closed = () => { if (media.current === call) stopShare(); };
    call.on("close", closed);
    call.on("error", closed);
    return true;
  }
  return {
    source, stopShare, broadcast,
    channel, voiceConnection: conn.current, voicePeer: peer.current,
    selfHosted, relayExpiry, enableRelay,
    id,
    online,
    phase,
    other,
    received,
    setReceived,
    stream,
    history,
    setHistory,
    end,
    connect,
    accept,
    share,
    outgoing: outgoing.current,
    send: (s: string) => conn.current?.send("text:" + s),
  };
}

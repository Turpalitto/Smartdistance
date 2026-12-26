import { useLayoutEffect, useRef, useState, type PointerEvent, type ReactNode } from "react";
import { MousePointer2, PencilLine, Trash2, Undo2 } from "lucide-react";
import "./ink.css";

export type InkChannel = {
  send: (frame: string) => void;
  subscribe: (listener: (frame: string) => void) => () => void;
};

type Stroke = { id: number; points: number[] };
type Board = { own: Stroke[]; remote: Stroke[] };
type Props = { channel: InkChannel; live?: boolean; host?: boolean; children: ReactNode };
const units = 10000;
const maxLines = 32;
const maxCoords = 2048;
const batch = 96;

// Only the author can erase their strokes. Retain the same bounded history at both ends.
function append(lines: Stroke[], id: number, points: number[]) {
  let line = lines[lines.length - 1];
  if (!line || id > line.id) {
    line = { id, points: [] };
    lines.push(line);
    if (lines.length > maxLines) lines.shift();
  }
  if (line.id !== id) return;
  line.points.push(...points.slice(0, maxCoords - line.points.length));
}

function Lines({ lines, host }: { lines: Stroke[]; host: boolean }) {
  return <g className={host ? "ink-owner" : "ink-helper"}>
    {lines.map(({ id, points }) => {
      // A single tap is a dot, drawn with a round cap on a zero-length segment.
      const path = points.length === 2 ? [...points, ...points] : points;
      const d = "M" + path.join(" ");
      return <g key={id}>
        <path d={d} stroke="#13233c" strokeWidth="6" vectorEffect="non-scaling-stroke" />
        <path d={d} stroke="currentColor" strokeWidth="3" vectorEffect="non-scaling-stroke" />
      </g>;
    })}
  </g>;
}

export function Ink({ children, channel, host = false, live = true }: Props) {
  const stage = useRef<HTMLDivElement>(null);
  const surface = useRef<SVGSVGElement>(null);
  const board = useRef<Board>({ own: [], remote: [] });
  const session = useRef("");
  const pointer = useRef<number | null>(null);
  const nextId = useRef(0);
  const pending = useRef<number[]>([]);
  const timer = useRef<number | undefined>(undefined);
  const [enabled, setEnabled] = useState(false);
  const [drawing, setDrawing] = useState(false);
  const [pointing, setPointing] = useState(false);
  const [localDot, setLocalDot] = useState<number[]>();
  const [peerDot, setPeerDot] = useState<number[]>();
  const localExpiry = useRef<number | undefined>(undefined);
  const lastPoint = useRef(-Infinity);
  const [, refresh] = useState(0);

  // The sticky session header can cover the top of a mobile drawing surface.
  useLayoutEffect(() => {
    const layer = surface.current;
    if (!layer || !enabled || !(drawing || pointing)) return;
    const bounds = layer.getBoundingClientRect();
    const header = layer.closest(".session")?.querySelector(".session-head");
    const top = Math.max(0, header?.getBoundingClientRect().bottom ?? 0);
    if (bounds.top < top || bounds.bottom > window.innerHeight) {
      layer.scrollIntoView({block:"center", behavior:"instant"});
    }
  }, [enabled, drawing, pointing]);

  // The receiving video may be letterboxed. Match the actual picture, excluding bars.
  useLayoutEffect(() => {
    const area = stage.current!;
    const media = area.querySelector("video, canvas");
    if (!(media instanceof HTMLVideoElement || media instanceof HTMLCanvasElement)) return;
    function fit() {
      const layer = surface.current;
      if (!layer || !(media instanceof HTMLVideoElement || media instanceof HTMLCanvasElement)) return;
      const width = media instanceof HTMLVideoElement ? media.videoWidth : media.width;
      const height = media instanceof HTMLVideoElement ? media.videoHeight : media.height;
      if (!width || !height) return;
      const bounds = media.getBoundingClientRect();
      const scale = Math.min(bounds.width / width, bounds.height / height);
      layer.style.width = width * scale + "px";
      layer.style.height = height * scale + "px";
    }
    const observer = new ResizeObserver(fit);
    observer.observe(media);
    media.addEventListener("resize", fit);
    fit();
    return () => {
      observer.disconnect();
      media.removeEventListener("resize", fit);
    };
  }, []);

  useLayoutEffect(() => {
    let repaint = 0, peerExpiry = 0;
    let received = 0;
    let since = performance.now();

    function reset(key: string) {
      session.current = key;
      pointer.current = null;
      pending.current = [];
      window.clearTimeout(timer.current);
      timer.current = undefined;
      board.current = { own: [], remote: [] };
      setEnabled(Boolean(key));
      setDrawing(false);
      setPointing(false);
      setPeerDot(undefined);
      setLocalDot(undefined);
      clearTimeout(peerExpiry);
      clearTimeout(localExpiry.current);
      refresh(n => n + 1);
    }
    function announce() {
      channel.send(session.current ? "ink:open:" + session.current : "ink:idle");
    }
    function receive(frame: string) {
      if (!frame.startsWith("ink:") || frame.length > 1024) return;
      const now = performance.now();
      if (now - since >= 1000) { since = now; received = 0; }
      if (++received > 120) return;
      if (host && frame === "ink:join") { announce(); return; }
      if (!host && frame === "ink:idle") { reset(""); return; }
      if (!host && /^ink:open:[a-f0-9]{16}$/.test(frame)) {
        const key = frame.slice(9);
        if (key !== session.current) reset(key);
        return;
      }
      const prefix = "ink:" + session.current + ":";
      if (!session.current || !frame.startsWith(prefix)) return;
      const payload = frame.slice(prefix.length);
      if (payload.startsWith("dot:")) {
        const match = /^dot:(\d{1,5}):(\d{1,5})$/.exec(payload);
        if (!match || +match[1] > units || +match[2] > units) return;
        setPeerDot([+match[1],+match[2]]);
        clearTimeout(peerExpiry);
        peerExpiry = window.setTimeout(() => setPeerDot(undefined), 1400);
        return;
      }
      const lines = board.current.remote;
      if (payload === "clear") lines.length = 0;
      else if (payload === "undo") lines.pop();
      else {
        let data;
        try { data = JSON.parse(payload); } catch { return; }
        if (!Array.isArray(data) || data.length < 3 || data.length > batch + 1 ||
            data.length % 2 !== 1 || !Number.isSafeInteger(data[0]) || data[0] <= 0) return;
        const points = data.slice(1);
        if (points.some(n => !Number.isInteger(n) || n < 0 || n > units)) return;
        append(lines, data[0], points);
      }
      if (!repaint) repaint = requestAnimationFrame(() => { repaint = 0; refresh(n => n + 1); });
    }

    // A fresh epoch on every resume prevents old strokes appearing on a new screen.
    const unsubscribe = channel.subscribe(receive);
    reset(host && live ? Array.from(crypto.getRandomValues(new Uint8Array(8)), n => n.toString(16).padStart(2, "0")).join("") : "");
    if (host) announce();
    else channel.send("ink:join");
    return () => {
      unsubscribe();
      clearTimeout(peerExpiry);
      clearTimeout(localExpiry.current);
      cancelAnimationFrame(repaint);
      window.clearTimeout(timer.current);
      if (host && session.current) channel.send("ink:idle");
    };
  }, [channel, host, live]);

  function send(payload: string) {
    if (session.current) channel.send("ink:" + session.current + ":" + payload);
  }
  function flush() {
    window.clearTimeout(timer.current);
    timer.current = undefined;
    if (pending.current.length) {
      send(JSON.stringify([nextId.current, ...pending.current]));
      pending.current = [];
    }
  }
  function move(e: PointerEvent<SVGSVGElement>) {
    if (e.pointerId !== pointer.current || !session.current) return;
    const rect = e.currentTarget.getBoundingClientRect();
    if (!rect.width || !rect.height) return;
    const coord = (value: number) => Math.round(units * Math.max(0, Math.min(1, value)));
    if (pointing) {
      const now = performance.now();
      if (e.type === "pointermove" && now - lastPoint.current < 35) return;
      lastPoint.current = now;
      const x = coord((e.clientX - rect.left) / rect.width);
      const y = coord((e.clientY - rect.top) / rect.height);
      setLocalDot([x,y]);
      send("dot:" + x + ":" + y);
      clearTimeout(localExpiry.current);
      localExpiry.current = window.setTimeout(() => setLocalDot(undefined), 1400);
      return;
    }
    const events = e.nativeEvent.getCoalescedEvents?.() || [];
    const lines = board.current.own;
    for (const point of events.length ? events : [e.nativeEvent]) {
      const x = coord((point.clientX - rect.left) / rect.width);
      const y = coord((point.clientY - rect.top) / rect.height);
      const line = lines[lines.length - 1];
      if (line?.id === nextId.current) {
        const p = line.points;
        if (p.length >= maxCoords) break;
        if (x === p[p.length - 2] && y === p[p.length - 1]) continue;
      }
      append(lines, nextId.current, [x, y]);
      pending.current.push(x, y);
      if (pending.current.length === batch) flush();
    }
    if (timer.current === undefined) timer.current = window.setTimeout(flush, 40);
    refresh(n => n + 1);
  }
  function finish() { pointer.current = null; flush(); }
  function erase(all: boolean) {
    finish();
    if (all) board.current.own.length = 0;
    else board.current.own.pop();
    send(all ? "clear" : "undo");
    refresh(n => n + 1);
  }

  return <div className="ink">
    <div className="ink-stage" ref={stage}>
      {children}
      <svg ref={surface} className="ink-surface" aria-hidden="true"
        data-drawing={enabled && (drawing || pointing)} viewBox="0 0 10000 10000" preserveAspectRatio="none"
        fill="none" strokeLinecap="round" strokeLinejoin="round"
        onPointerDown={e => {
          if (!enabled || (!drawing && !pointing) || !e.isPrimary || e.button !== 0 || pointer.current !== null) return;
          e.currentTarget.setPointerCapture(e.pointerId);
          pointer.current = e.pointerId;
          nextId.current++;
          move(e);
          flush();
        }}
        onPointerMove={move}
        onPointerUp={e => { if (pointer.current === e.pointerId) { move(e); finish(); } }}
        onPointerCancel={e => { if (pointer.current === e.pointerId) finish(); }}
        onLostPointerCapture={e => { if (pointer.current === e.pointerId) finish(); }}>
        <Lines lines={board.current.remote} host={!host}/>
        <Lines lines={board.current.own} host={host}/>
        {[peerDot,localDot].map((dot,i) => dot &&
          <g key={i} className={(i === 1) === host ? "ink-owner" : "ink-helper"} data-pointer={i ? "local" : "peer"}>
            <path d={"M"+dot.join(" ")+"l0 0"} stroke="#112944" strokeWidth="22" vectorEffect="non-scaling-stroke"/>
            <path d={"M"+dot.join(" ")+"l0 0"} stroke="currentColor" strokeWidth="16" vectorEffect="non-scaling-stroke"/>
            <path d={"M"+dot.join(" ")+"l0 0"} stroke="white" strokeWidth="6" vectorEffect="non-scaling-stroke"/>
          </g>)}
      </svg>
    </div>
    {enabled && <div className="ink-tools" role="group" aria-label="Совместное рисование">
      <button type="button" aria-pressed={drawing} onClick={() => { finish(); setPointing(false); setDrawing(!drawing); }}>
        <PencilLine aria-hidden="true"/>{drawing ? (host ? "К маскам" : "Готово") : "Рисовать"}
      </button>
      <button type="button" aria-pressed={pointing} onClick={() => { finish(); setDrawing(false); setPointing(!pointing); }}>
        <MousePointer2 aria-hidden="true"/>Указка
      </button>
      <button type="button" disabled={!board.current.own.length} onClick={() => erase(false)}
        title="Отменить штрих" aria-label="Отменить штрих"><Undo2/></button>
      <button type="button" disabled={!board.current.own.length} onClick={() => erase(true)}
        title="Стереть мои линии" aria-label="Стереть мои линии"><Trash2/></button>
    </div>}
  </div>;
}

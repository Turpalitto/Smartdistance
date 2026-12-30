import { useDocumentSender } from "./DocumentLayer";
import { ShareLens } from "./Lens";
import { realtimeVideo } from "./realtimeVideo";
import { MotionMap, WIDTH, HEIGHT } from "./motion";
import { Ink, type InkChannel } from "./Ink";
import { useCallback, useEffect, useRef, useState, type PointerEvent } from "react";
import { Pause, Play, ShieldCheck, Undo2 } from "lucide-react";

type Point = { x: number; y: number };
type Mask = { start: Point; end: Point };

export function PrivacyStudio({ channel, source, broadcast, stop }: {
  channel: InkChannel & { buffered: () => number };
  source: MediaStream;
  broadcast: (stream: MediaStream) => boolean;
  stop: () => void;
}) {
  const canvas = useRef<HTMLCanvasElement>(null);
  const masks = useRef<Mask[]>([]);
  const drawing = useRef<Mask | null>(null);
  const output = useRef<MediaStream | null>(null);
  const redraw = useRef<() => boolean>(() => false);
  const direct = useRef<ReturnType<typeof realtimeVideo>>(undefined);
  const start = useRef<() => ReturnType<typeof realtimeVideo>>(() => undefined);
  const paused = useRef(true);
  const economical = useRef(false);
  const textPriority = useRef(false);
  const [limited, setLimited] = useState(false);
  const [live, setLive] = useState(false);
  const [count, setCount] = useState(0);
  const [ready, setReady] = useState(false);
  const [error, setError] = useState("");

  const [lens,setLens] = useState(false);
  const lensEnabled = useRef(false);
  const lensActive = useCallback(()=>lensEnabled.current && !paused.current && !drawing.current &&
    source.active && source.getVideoTracks()[0]?.readyState === "live" && !source.getVideoTracks()[0].muted,[source]);
  const [documents,setDocuments] = useState(false);
  const documentEnabled = useRef(false);
  const moving = useRef(false);
  const canSendDocument = useCallback(()=>documentEnabled.current && !paused.current &&
    !moving.current && !drawing.current && source.active &&
    source.getVideoTracks()[0]?.readyState === "live" && !source.getVideoTracks()[0].muted,[source]);
  const documentStatus = useDocumentSender(channel,canvas,documents && live,canSendDocument);
  function closeLens() {
    lensEnabled.current = false;
    setLens(false);
  }
  function pause() {
    closeLens();
    documentEnabled.current = false;
    setDocuments(false);
    moving.current = false;
    paused.current = true;
    if (direct.current) direct.current.blank();
    else output.current?.getTracks().forEach(t => { t.enabled = false; });
    setLive(false);
  }

  useEffect(() => {
    const surface = canvas.current!;
    const ctx = surface.getContext("2d", { alpha: false })!;
    const video = document.createElement("video");
    video.muted = true;
    video.playsInline = true;
    video.srcObject = source;
    const probe = document.createElement("canvas");
    probe.width = WIDTH;
    probe.height = HEIGHT;
    let sampler = probe.getContext("2d", {willReadFrequently: true});
    let map = new MotionMap(), lastSample = 0;
    let width = 0, height = 0;
    function frame(input?: VideoFrame) {
      if (!input && (video.readyState < 2 || !video.videoWidth)) return false;
      const vw = input?.displayWidth ?? video.videoWidth;
      const vh = input?.displayHeight ?? video.videoHeight;
      const changed = width !== 0 && (width !== vw || height !== vh);
      if (width !== vw || height !== vh) {
        if (width) {
          pause();
          setError("Размер источника изменился. Проверьте скрытые области перед продолжением.");
        }
        width = vw;
        height = vh;
        const scale = Math.min(1, 1920 / Math.max(width, height));
        surface.width = Math.round(width * scale);
        surface.height = Math.round(height * scale);
        setReady(true);
      }
      const { width: w, height: h } = surface;
      ctx.drawImage(input ?? video, 0, 0, w, h);
      ctx.fillStyle = "#10182c";
      for (const { start, end } of masks.current) {
        ctx.fillRect(Math.floor(Math.min(start.x,end.x)*w)-2, Math.floor(Math.min(start.y,end.y)*h)-2,
          Math.ceil(Math.abs(start.x-end.x)*w)+4, Math.ceil(Math.abs(start.y-end.y)*h)+4);
      }
      if (changed || paused.current) {
        map = new MotionMap();
        lastSample = 0;
      }
      return !changed;
    }
    redraw.current = frame;
    void video.play().catch(() => setError("Не удалось открыть предпросмотр"));
    // Avoid redrawing identical frames on idle screens. Pointer changes also
    // request a preview refresh, even if the capture has stopped producing frames.
    let callback = 0, interval = 0, trailing = 0;
    function update() {
      clearTimeout(trailing);
      if (direct.current && !paused.current) return;
      const now = performance.now();
      // Never skip geometry checks, explicit redraws or pause transitions.
      if (map.mode === "idle" && !paused.current && now - lastSample < 90 &&
          width === video.videoWidth && height === video.videoHeight) {
        // A final change must reach the viewer even if capture goes quiet immediately.
        trailing = window.setTimeout(update, Math.ceil(90 - (now - lastSample)));
        return;
      }
      if (frame()) sampleMotion(now);
    }
    function sampleMotion(now: number) {
      if (paused.current || !sampler || now - lastSample < 90) return;
      lastSample = now;
      try {
        sampler.drawImage(surface, 0, 0, WIDTH, HEIGHT);
        map.sample(sampler.getImageData(0, 0, WIDTH, HEIGHT).data);
        moving.current = map.mode === "motion";
        const track = output.current?.getVideoTracks()[0];
        const hint = !textPriority.current && !economical.current && map.mode === "motion" && surface.width * surface.height > 1280 * 720 ? "motion" : "detail";
        if (track && track.contentHint !== hint) track.contentHint = hint;
      } catch {
        sampler = null;
        map = new MotionMap();
      }
    }
    if (typeof video.requestVideoFrameCallback === "function") {
      const next = () => {
        update();
        callback = video.requestVideoFrameCallback(next);
      };
      callback = video.requestVideoFrameCallback(next);
    } else interval = window.setInterval(update, 1000 / 30);
    const track = source.getVideoTracks()[0];
    let previewAt = 0;
    start.current = () => realtimeVideo(track, input => {
      if (paused.current || document.hidden || track.muted || drawing.current) return null;
      const changed = width !== input.displayWidth || height !== input.displayHeight;
      const composite = masks.current.length > 0 || surface.width !== input.displayWidth ||
        surface.height !== input.displayHeight;
      const now = performance.now();
      if (changed || composite || lensEnabled.current || (documentEnabled.current && !moving.current) || now - previewAt >= 100) {
        if (!frame(input)) return null;
        previewAt = now;
        sampleMotion(now);
      }
      if (paused.current) return null;
      // Only a mask-free, unscaled frame may bypass the canvas copy.
      return composite ? new VideoFrame(surface, {timestamp: input.timestamp}) : input.clone();
    }, () => {
      direct.current?.close();
      pause();
      setError("Видеоканал остановлен. Закройте показ и повторите в экономичном режиме.");
    }, input => !paused.current && map.mode === "idle" &&
      input.displayWidth === width && input.displayHeight === height ? 64 : 0);
    track.addEventListener("mute", pause);
    const hide = () => { if (document.hidden) pause(); };
    document.addEventListener("visibilitychange", hide);
    return () => {
      clearInterval(interval);
      clearTimeout(trailing);
      if (callback) video.cancelVideoFrameCallback(callback);
      track.removeEventListener("mute", pause);
      document.removeEventListener("visibilitychange", hide);
      direct.current?.close();
      direct.current = undefined;
      video.srcObject = null;
      output.current?.getTracks().forEach(t => t.stop());
      output.current = null;
    };
  }, [source]);

  function point(e: PointerEvent<HTMLCanvasElement>) {
    const rect = e.currentTarget.getBoundingClientRect();
    const clamp = (n: number) => Math.min(1, Math.max(0, n));
    return { x: clamp((e.clientX-rect.left)/rect.width), y: clamp((e.clientY-rect.top)/rect.height) };
  }
  function toggle() {
    if (!paused.current) return pause();
    if (drawing.current || document.hidden) return;
    if (!redraw.current()) return;
    if (!output.current) {
      try {
        if (!economical.current) {
          try { direct.current = start.current(); } catch { direct.current = undefined; }
        }
        const stream = direct.current?.stream ?? canvas.current!.captureStream(economical.current ? 24 : 60);
        stream.getVideoTracks()[0].contentHint = "detail";
        if (!broadcast(stream)) {
          direct.current?.close();
          direct.current = undefined;
          stream.getTracks().forEach(t => t.stop());
          return;
        }
        output.current = stream;
      } catch {
        setError("Браузер не поддерживает защищённый показ. Исходный экран не отправлен.");
        return;
      }
    }
    direct.current?.discard();
    paused.current = false;
    output.current.getTracks().forEach(t => { t.enabled = true; });
    setLive(true);
    setError("");
  }
  return <div className="studio">
    <strong role="status">{live ? "В эфире" : output.current ? "На паузе · зритель видит чёрный экран" : "Предпросмотр · виден только вам"}</strong>
    <p>Проведите по изображению, чтобы закрыть область. Маски закреплены на экране и не перемещаются за текстом. При скрытии вкладки показ приостановится.</p>
    <Ink channel={channel} live={live} host>
    <canvas ref={canvas} aria-label="Предпросмотр показа"
      onPointerDown={e => {
        if (!ready || !e.isPrimary || masks.current.length >= 24) return;
        pause();
        e.currentTarget.setPointerCapture(e.pointerId);
        drawing.current = { start: point(e), end: point(e) };
        masks.current.push(drawing.current);
        setCount(masks.current.length);
        redraw.current();
      }}
      onPointerMove={e => { if (drawing.current && e.isPrimary) { drawing.current.end = point(e); redraw.current(); } }}
      onPointerUp={e => { if (drawing.current && e.isPrimary) { drawing.current.end = point(e); drawing.current = null; redraw.current(); } }}
      onLostPointerCapture={() => { drawing.current = null; }}
    />
    </Ink>
    {error && <p role="alert">{error}</p>}
    {!output.current && <label className="studio-limit">
      <input type="checkbox" checked={limited} onChange={event => {
        economical.current = event.target.checked;
        setLimited(economical.current);
      }}/>
      Экономия трафика · до 24 кадров/с
    </label>}
    <label className="studio-limit">
      <input type="checkbox" defaultChecked={textPriority.current} onChange={event => {
        textPriority.current = event.target.checked;
        const track = output.current?.getVideoTracks()[0];
        if (track && textPriority.current) track.contentHint = "detail";
      }}/>
      Приоритет чёткости текста
    </label>
    {live && typeof CompressionStream !== "undefined" && <label className="studio-limit">
      <input type="checkbox" checked={documents} onChange={event=>{
        documentEnabled.current = event.target.checked;
        setDocuments(event.target.checked);
      }}/>
      Чёткий документ · весь экран, дополнительный трафик
    </label>}
    {live && documents && <small className="document-status">{documentStatus}</small>}
    {live && lens && <ShareLens channel={channel} surface={canvas} active={lensActive} stop={closeLens}/>}
    <div className="studio-tools">
      {live && !lens && <button type="button" onClick={()=>{lensEnabled.current=true; setLens(true);}}>
        Показать лупу
      </button>}
      <button disabled={!count} onClick={() => { pause(); masks.current.pop(); redraw.current(); setCount(masks.current.length); }}><Undo2/>Убрать маску ({count})</button>
      <button onClick={stop}>Закрыть показ</button>
    </div>
    <button className="primary" disabled={!ready} onClick={toggle}>
      {live ? <Pause/> : output.current ? <Play/> : <ShieldCheck/>}
      {live ? "Пауза" : output.current ? "Продолжить показ" : "Начать показ"}
    </button>
  </div>;
}

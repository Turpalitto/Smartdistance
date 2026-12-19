import { useEffect, useRef, useState, type PointerEvent } from "react";
import { Pause, Play, ShieldCheck, Undo2 } from "lucide-react";

type Point = { x: number; y: number };
type Mask = { start: Point; end: Point };

export function PrivacyStudio({ source, broadcast, stop }: {
  source: MediaStream;
  broadcast: (stream: MediaStream) => boolean;
  stop: () => void;
}) {
  const canvas = useRef<HTMLCanvasElement>(null);
  const masks = useRef<Mask[]>([]);
  const drawing = useRef<Mask | null>(null);
  const output = useRef<MediaStream | null>(null);
  const redraw = useRef<() => boolean>(() => false);
  const paused = useRef(true);
  const [live, setLive] = useState(false);
  const [count, setCount] = useState(0);
  const [ready, setReady] = useState(false);
  const [error, setError] = useState("");

  function pause() {
    paused.current = true;
    output.current?.getTracks().forEach(t => { t.enabled = false; });
    setLive(false);
  }

  useEffect(() => {
    const surface = canvas.current!;
    const ctx = surface.getContext("2d", { alpha: false })!;
    const video = document.createElement("video");
    video.muted = true;
    video.playsInline = true;
    video.srcObject = source;
    let width = 0, height = 0;
    function frame() {
      if (video.readyState < 2 || !video.videoWidth) return false;
      const changed = width !== 0 && (width !== video.videoWidth || height !== video.videoHeight);
      if (width !== video.videoWidth || height !== video.videoHeight) {
        if (width) {
          pause();
          setError("Размер источника изменился. Проверьте скрытые области перед продолжением.");
        }
        width = video.videoWidth;
        height = video.videoHeight;
        const scale = Math.min(1, 1920 / Math.max(width, height));
        surface.width = Math.round(width * scale);
        surface.height = Math.round(height * scale);
        setReady(true);
      }
      const { width: w, height: h } = surface;
      ctx.drawImage(video, 0, 0, w, h);
      ctx.fillStyle = "#10182c";
      for (const { start, end } of masks.current) {
        ctx.fillRect(Math.floor(Math.min(start.x,end.x)*w)-2, Math.floor(Math.min(start.y,end.y)*h)-2,
          Math.ceil(Math.abs(start.x-end.x)*w)+4, Math.ceil(Math.abs(start.y-end.y)*h)+4);
      }
      return !changed;
    }
    redraw.current = frame;
    void video.play().catch(() => setError("Не удалось открыть предпросмотр"));
    const interval = window.setInterval(frame, 1000 / 24);
    const hide = () => { if (document.hidden) pause(); };
    document.addEventListener("visibilitychange", hide);
    return () => {
      clearInterval(interval);
      document.removeEventListener("visibilitychange", hide);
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
        const stream = canvas.current!.captureStream(24);
        if (!broadcast(stream)) {
          stream.getTracks().forEach(t => t.stop());
          return;
        }
        output.current = stream;
      } catch {
        setError("Браузер не поддерживает защищённый показ. Исходный экран не отправлен.");
        return;
      }
    }
    paused.current = false;
    output.current.getTracks().forEach(t => { t.enabled = true; });
    setLive(true);
    setError("");
  }
  return <div className="studio">
    <strong role="status">{live ? "В эфире" : output.current ? "На паузе · зритель видит чёрный экран" : "Предпросмотр · виден только вам"}</strong>
    <p>Проведите по изображению, чтобы закрыть область. Маски закреплены на экране и не перемещаются за текстом. При скрытии вкладки показ приостановится.</p>
    <canvas ref={canvas} aria-label="Предпросмотр показа"
      onPointerDown={e => {
        if (!ready || !e.isPrimary || masks.current.length >= 24) return;
        pause();
        e.currentTarget.setPointerCapture(e.pointerId);
        drawing.current = { start: point(e), end: point(e) };
        masks.current.push(drawing.current);
        setCount(masks.current.length);
      }}
      onPointerMove={e => { if (drawing.current && e.isPrimary) drawing.current.end = point(e); }}
      onPointerUp={e => { if (drawing.current && e.isPrimary) { drawing.current.end = point(e); drawing.current = null; } }}
      onLostPointerCapture={() => { drawing.current = null; }}
    />
    {error && <p role="alert">{error}</p>}
    <div className="studio-tools">
      <button disabled={!count} onClick={() => { pause(); masks.current.pop(); setCount(masks.current.length); }}><Undo2/>Убрать маску ({count})</button>
      <button onClick={stop}>Закрыть показ</button>
    </div>
    <button className="primary" disabled={!ready} onClick={toggle}>
      {live ? <Pause/> : output.current ? <Play/> : <ShieldCheck/>}
      {live ? "Пауза" : output.current ? "Продолжить показ" : "Начать показ"}
    </button>
  </div>;
}

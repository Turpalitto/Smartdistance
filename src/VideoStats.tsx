import {useEffect, useState} from "react";
import {Activity} from "lucide-react";

type Snapshot = { codec:string; size:string; route:string; rtt:string; fps:string; rate:string; dropped:string };
const missing = "—";

export function VideoStats({pc, video}: {pc: RTCPeerConnection; video: React.RefObject<HTMLVideoElement | null>}) {
  const [values,set] = useState<Snapshot>();
  const [open,toggle] = useState(false);
  const [presented,showFps] = useState(missing);
  useEffect(() => {
    const player = video.current;
    showFps(missing);
    if (!open || !player?.requestVideoFrameCallback) return;
    let frames = 0, start = performance.now();
    const count: VideoFrameRequestCallback = (_, meta) => {
      frames = meta.presentedFrames;
      handle = player.requestVideoFrameCallback(count);
    };
    let handle = player.requestVideoFrameCallback(count);
    let previous: number | undefined;
    const interval = window.setInterval(() => {
      const now = performance.now(), elapsed = now - start;
      const valid = !document.hidden && previous != null && frames >= previous && elapsed > 0 && elapsed < 2500;
      showFps(valid ? ((frames - previous!) * 1000 / elapsed).toFixed(1) : missing);
      start = now;
      previous = document.hidden || !frames ? undefined : frames;
    }, 1000);
    return () => { player.cancelVideoFrameCallback(handle); window.clearInterval(interval); };
  },[pc,open,video]);
  useEffect(() => {
    if (!open) return;
    let cancelled = false, timer: number;
    let last: {id:string; time:number; bytes:number; frames:number; dropped:number} | undefined;
    async function read() {
      try {
        const report = await pc.getStats();
        if (cancelled) return;
        report.forEach(s => {
          if (s.type !== "inbound-rtp" || (s.kind ?? s.mediaType) !== "video") return;
          const pair = report.get(report.get(s.transportId)?.selectedCandidatePairId);
          const relay = pair && [pair.localCandidateId,pair.remoteCandidateId]
            .some(id => report.get(id)?.candidateType === "relay");
          const now = {id:s.id + "/" + s.ssrc + "/" + pair?.id, time:s.timestamp, bytes:s.bytesReceived,
            frames:s.framesDecoded, dropped:s.framesDropped};
          const duration = last && last.id === now.id ? (now.time - last.time) / 1000 : 0;
          const valid = duration > 0 && duration < 5;
          function delta(field:"frames"|"bytes"|"dropped", divisor:number, places:number) {
            if (!valid || !last) return missing;
            const value = (now[field] - last[field]) / divisor;
            return Number.isFinite(value) && value >= 0 ? value.toFixed(places) : missing;
          }
          set({
            codec:report.get(s.codecId)?.mimeType?.split("/")[1] ?? missing,
            size:s.frameWidth && s.frameHeight ? s.frameWidth+" × "+s.frameHeight : missing,
            route:pair ? relay ? "TURN" : "P2P" : missing,
            rtt:Number.isFinite(pair?.currentRoundTripTime) ? Math.round(pair.currentRoundTripTime*1000)+" мс" : missing,
            fps:delta("frames",duration,1), rate:delta("bytes",duration*125000,2),
            dropped:delta("dropped",1,0)
          });
          last = now;
        });
      } catch { if (!cancelled) { last = undefined; set(undefined); } }
      finally { if (!cancelled) timer = window.setTimeout(read,1000); }
    }
    void read();
    return () => { cancelled = true; clearTimeout(timer); };
  },[pc,open]);
  return <section className="video-metrics">
    <button type="button" aria-expanded={open} onClick={() => { set(undefined); toggle(!open); }}>
      <Activity size={18}/>Статистика видео
    </button>
    {open && (values ? <dl>
      {Object.entries({"На вывод, FPS":presented,"Декодировано, FPS":values.fps,"Поток, Мбит/с":values.rate,
        "Связь, RTT":values.rtt,"Разрешение":values.size,"Кодек":values.codec,
        "Маршрут":values.route,"Пропущено за интервал":values.dropped}).map(([label,value]) =>
          <div key={label}><dt>{label}</dt><dd>{value}</dd></div>)}
    </dl> : <p>Ожидаем статистику…</p>)}
  </section>;
}

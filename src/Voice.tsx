import { useEffect, useRef, useState } from "react";
import type Peer from "peerjs";
import type { DataConnection, MediaConnection } from "peerjs";
import { Mic, MicOff, Phone, PhoneOff, Volume2 } from "lucide-react";
import { tuneAudio } from "./audioBudget";
import "./voice.css";

type Phase = "idle" | "ringing" | "invited" | "permission" | "connecting" | "live";
type Props = { peer: Peer; connection: DataConnection; outgoing: boolean };
type Call = {
  id: string;
  caller: boolean;
  phase: Phase;
  local?: MediaStreamTrack;
  media?: MediaConnection;
  timer?: number;
  stopAudio?: () => void;
  drop?: number;
};

const labels: Record<Phase, string> = {
  idle: "Голосовая связь",
  ringing: "Ждём ответа…",
  invited: "Входящий звонок",
  permission: "Ожидаем доступ к микрофону…",
  connecting: "Соединяем…",
  live: "Разговор",
};

// Voice invitations travel over the already accepted data channel. Audio has
// its own PeerJS call so ending screen sharing never silently restarts a mic.
export function Voice({ peer, connection, outgoing }: Props) {
  const [phase, setPhase] = useState<Phase>("idle");
  const [note, setNote] = useState("");
  const [muted, setMuted] = useState(false);
  const [interrupted, setInterrupted] = useState(false);
  const [remoteMuted, setRemoteMuted] = useState(false);
  const [blocked, setBlocked] = useState(false);
  const player = useRef<HTMLAudioElement>(null);
  const controls = useRef<{
    invite: () => void;
    answer: () => void;
    end: () => void;
    mute: () => void;
    listen: () => void;
  } | null>(null);

  useEffect(() => {
    const audio = player.current!;
    let current: Call | undefined;
    function signal(call: Call, action: string) {
      if (connection.open) connection.send(`voice:${action}:${call.id}`);
    }

    function finish(message = "", notify = true) {
      const call = current;
      if (!call) return;
      current = undefined;
      window.clearTimeout(call.timer);
      window.clearTimeout(call.drop);
      call.stopAudio?.();
      call.local?.stop();
      audio.pause();
      audio.srcObject = null;
      call.media?.close();
      setPhase("idle");
      setNote(message);
      setMuted(false);
      setRemoteMuted(false);
      setInterrupted(false);
      setBlocked(false);
      if (notify) signal(call, "end");
    }

    function transition(call: Call, next: Phase) {
      call.phase = next;
      setPhase(next);
      window.clearTimeout(call.timer);
      if (next !== "live") {
        call.timer = window.setTimeout(() => {
          if (current === call) finish("Время ожидания истекло");
        }, 45000);
      }
    }

    function begin(id: string, caller: boolean) {
      setNote("");
      const call: Call = { id, caller, phase: "idle" };
      current = call;
      transition(call, caller ? "ringing" : "invited");
      if (caller) signal(call, "invite");
    }

    function listen() {
      const call = current;
      if (!call || call.phase !== "live") return;
      void audio.play().then(
        () => { if (call === current) setBlocked(false); },
        () => { if (call === current) setBlocked(true); },
      );
    }

    function attach(call: Call, media: MediaConnection) {
      call.media = media;
      const closed = () => { if (call === current) finish("Звонок завершён"); };
      media.on("close", closed);
      media.on("error", closed);
      media.on("iceStateChanged", state => {
        if (current !== call) return;
        if (state === "closed" || state === "failed") return closed();
        if (state === "disconnected" && call.phase === "live" && call.drop == null) {
          if (call.local) call.local.enabled = false;
          setMuted(true);
          setNote("Связь прервалась. Микрофон выключен.");
          call.drop = window.setTimeout(closed, 8000);
        }
        if ((state === "connected" || state === "completed") && call.drop != null) {
          window.clearTimeout(call.drop);
          call.drop = undefined;
          setNote("Связь восстановлена. Включите микрофон вручную.");
          signal(call, "mute");
        }
      });
      media.on("stream", stream => {
        if (current !== call || !call.local || call.phase !== "connecting") return;
        const remote = stream.getAudioTracks()[0];
        if (!remote || stream.getVideoTracks().length) return closed();
        remote.onended = closed;
        audio.srcObject = new MediaStream([remote]);
        call.local.enabled = call.drop == null;
        call.stopAudio = tuneAudio(media.peerConnection);
        transition(call, "live");
        listen();
      });
    }

    async function prepare(call: Call) {
      transition(call, "permission");
      if (!navigator.mediaDevices?.getUserMedia) {
        return finish("Для звонка нужен браузер с доступом к микрофону по HTTPS");
      }
      try {
        const stream = await navigator.mediaDevices.getUserMedia({
          audio: { echoCancellation: true, noiseSuppression: true, autoGainControl: true, channelCount: 1 },
          video: false,
        });
        // The permission dialog can outlive a call, the component or the session.
        if (current !== call || !connection.open) {
          stream.getTracks().forEach(track => track.stop());
          if (current === call) finish();
          return;
        }
        const track = stream.getAudioTracks()[0];
        if (!track || track.readyState !== "live") {
          stream.getTracks().forEach(t => t.stop());
          return finish("Микрофон недоступен");
        }
        track.enabled = false;
        call.local = track;
        track.onended = () => { if (call === current) finish("Микрофон отключён"); };
        track.onmute = () => { if (call === current) setInterrupted(true); };
        track.onunmute = () => { if (call === current) setInterrupted(false); };
        setInterrupted(track.muted);
        transition(call, "connecting");
        if (call.caller) {
          attach(call, peer.call(connection.peer, stream, { metadata: { kind: "voice-v1", id: call.id } }));
        } else {
          signal(call, "ready");
        }
      } catch (error) {
        if (current !== call) return;
        finish(error instanceof DOMException && error.name === "NotAllowedError"
          ? "Разрешите доступ к микрофону в браузере"
          : "Не удалось подключить микрофон или начать звонок");
      }
    }

    function onMedia(media: MediaConnection) {
      if (media.metadata?.kind !== "voice-v1") return;
      const call = current;
      if (!call || call.caller || call.media || !call.local || !connection.open ||
          call.phase !== "connecting" || media.peer !== connection.peer || media.metadata.id !== call.id) {
        media.close();
        return;
      }
      try {
        attach(call, media);
        media.answer(new MediaStream([call.local]));
      } catch {
        finish("Не удалось принять звонок");
      }
    }

    function onData(value: unknown) {
      if (typeof value !== "string" || value.length > 56 || !connection.open) return;
      const match = /^voice:(invite|ready|end|mute|unmute):([a-f0-9-]{36})$/.exec(value);
      if (!match) return;
      const [, action, id] = match;
      const call = current;
      if (action === "invite") {
        // Simultaneous invitations have a deterministic winner, but the
        // recipient still needs to accept before any microphone is opened.
        if (call?.phase === "ringing" && !outgoing && call.id !== id) finish();
        if (!current) begin(id, false);
        return;
      }
      if (!call || call.id !== id) return;
      if (action === "end") finish(call.phase === "ringing" ? "Вызов отклонён" : "Звонок завершён", false);
      if (action === "ready" && call.caller && call.phase === "ringing") void prepare(call);
      if (action === "mute" || action === "unmute") setRemoteMuted(action === "mute");
    }

    controls.current = {
      invite() {
        if (!connection.open || current) return;
        if (!window.isSecureContext) return setNote("Для звонка откройте сайт по HTTPS");
        begin(crypto.randomUUID(), true);
      },
      answer() {
        if (current?.phase === "invited") void prepare(current);
      },
      mute() {
        const call = current;
        if (!call?.local || call.phase !== "live" || call.drop != null) return;
        setNote("");
        call.local.enabled = !call.local.enabled;
        setMuted(!call.local.enabled);
        signal(call, call.local.enabled ? "unmute" : "mute");
      },
      end: () => finish(),
      listen,
    };
    const close = () => finish("", false);
    connection.on("data", onData);
    connection.on("close", close);
    connection.on("error", close);
    peer.on("call", onMedia);
    window.addEventListener("pagehide", close);
    return () => {
      connection.off("data", onData);
      connection.off("close", close);
      connection.off("error", close);
      peer.off("call", onMedia);
      window.removeEventListener("pagehide", close);
      controls.current = null;
      finish();
    };
  }, [peer, connection, outgoing]);

  return (
    <section className="voice" aria-label="Голосовая связь">
      <audio ref={player} />
      <div role="status">
        <strong>{labels[phase]}</strong>
        {phase === "live" ? (
          <span className="voice-status">
            {note || (muted ? "Микрофон выключен" : interrupted ? "Звук с микрофона прерван" : "Микрофон включён")}
            {remoteMuted && " · Собеседник выключил микрофон"}
          </span>
        ) : (
          <span>{note || (phase === "connecting" ? "Микрофон пока выключен"
            : phase === "permission" ? "Подтвердите запрос в браузере"
            : "После ответа у обоих участников включатся микрофоны")}</span>
        )}
      </div>
      <div className="voice-actions">
        {phase === "idle" && <button onClick={() => controls.current?.invite()}><Phone/>Позвонить</button>}
        {phase === "invited" && <button onClick={() => controls.current?.answer()}><Phone/>Ответить</button>}
        {phase === "live" && <>
          <button onClick={() => controls.current?.mute()}>
            {muted ? <MicOff/> : <Mic/>}{muted ? "Включить микрофон" : "Выключить микрофон"}
          </button>
          {blocked && <button onClick={() => controls.current?.listen()}><Volume2/>Включить звук</button>}
        </>}
        {phase !== "idle" && <button className="voice-stop" onClick={() => controls.current?.end()}>
          <PhoneOff/>{phase === "invited" ? "Отклонить" : phase === "live" ? "Завершить звонок" : "Отменить звонок"}
        </button>}
      </div>
    </section>
  );
}

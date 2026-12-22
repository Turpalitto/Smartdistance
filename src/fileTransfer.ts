import { sha256 } from "@noble/hashes/sha2.js";
import { bytesToHex } from "@noble/hashes/utils.js";

export const STREAM_LIMIT = 16 * 1024 ** 3;
type Sink = Pick<FileSystemWritableFileStream, "write" | "abort" | "close">;
type SelectSink = (name: string) => Promise<Sink>;
export const chooseSink: SelectSink = async name => {
  const api = window as Window & {showSaveFilePicker?: (opts: {suggestedName: string}) => Promise<FileSystemFileHandle>};
  if (!api.showSaveFilePicker) throw Error("unsupported");
  const handle = await api.showSaveFilePicker({suggestedName: name});
  return handle.createWritable();
};

/** A single consensual transfer over the existing ordered, reliable data channel. */
export type FileChannel = {
  send: (frame: string) => void;
  subscribe: (listener: (frame: string) => void) => () => void;
  buffered: () => number;
};

export const MAX_BYTES = 32 * 1024 * 1024;
// With base64 and the JSON envelope a chunk remains below 13 KB.
const CHUNK = 9 * 1024;
const WINDOW_BYTES = CHUNK * 12;
const HIGH_WATER = 128 * 1024;
const TIMEOUT = 60_000;

type Phase = "offer" | "waiting" | "preparing" | "sending" | "receiving" | "checking" | "ready";
type Info = { id: string; name: string; size: number };
export type Source = Pick<File, "name" | "size" | "arrayBuffer"> & {
  slice(start: number, end: number): Pick<Blob, "arrayBuffer">;
  dispose?: () => void;
};
type Job = Info & {
  phase: Phase;
  file?: Source;
  data?: Uint8Array<ArrayBuffer>;
  cursor: number;
  acknowledged: number;
  hash?: string;
  sink?: Sink;
  hasher?: ReturnType<typeof sha256.create>;
  writing?: Promise<void>;
  busy?: boolean;
  blockStart?: number;
  reportedAt?: number;
  url?: string;
};

export type FileView = {
  phase: Phase | "idle";
  id?: string;
  name?: string;
  size?: number;
  progress?: number;
  url?: string;
  notice?: string;
  pending?: number;
  nextName?: string;
};

function safeName(value: string) {
  return value.normalize("NFC").replace(/[\p{Cc}\p{Cf}<>:"/\\|?*]/gu, "_")
    .replace(/^[. ]+|[. ]+$/g, "") || "file.bin";
}

async function digest(bytes: Uint8Array<ArrayBuffer>) {
  const sha = await crypto.subtle.digest("SHA-256", bytes);
  return Array.from(new Uint8Array(sha), n => n.toString(16).padStart(2, "0")).join("");
}

export function createTransfer(channel: FileChannel, update: (view: FileView) => void, select: SelectSink = chooseSink) {
  let job: Job | undefined;
  let timeout: ReturnType<typeof setTimeout> | undefined;
  let retry: ReturnType<typeof setTimeout> | undefined;
  let closed = false;
  let queue: Source[] = [];
  let waitingForRelease: string | undefined;
  function publish(view: FileView) {
    update({...view, pending: queue.length, nextName: queue[0]?.name});
  }
  function clearQueue() {
    waitingForRelease = undefined;
    for (const item of queue) item.dispose?.();
    queue = [];
  }
  function next() {
    if (closed || job || !queue.length) return;
    waitingForRelease = undefined;
    offer(queue.shift()!);
  }
  function enqueue(files: Source[]) {
    if (closed || job || queue.length || !files.length) return;
    if (files.length > 1000 || files.some(f => f.size > STREAM_LIMIT || safeName(f.name).length > 255))
      return reset("До 1000 файлов, каждый до 16 ГиБ с именем до 255 символов");
    queue = files.slice();
    next();
  }

  function report(j: Job) {
    const { phase, name, size, url } = j;
    if (phase === "sending" || phase === "receiving") {
      const now = performance.now();
      if (j.reportedAt && now - j.reportedAt < 100) return;
      j.reportedAt = now;
    }
    const complete = phase === "sending" || j.sink ? j.acknowledged : j.cursor;
    publish({id: j.id, phase, name, size, url, progress: size ? complete / size : 0});
  }

  function send(id: string, type: string, extra: Record<string, unknown> = {}) {
    channel.send("file:" + JSON.stringify({id, type, ...extra}));
  }

  function reset(notice?: string, notify = false, delivered = false) {
    const old = job;
    job = undefined;
    old?.file?.dispose?.();
    if (!delivered) clearQueue();
    clearTimeout(timeout);
    clearTimeout(retry);
    if (old?.sink) void old.sink.abort().catch(() => {});
    old?.hasher?.destroy();
    if (old?.url) URL.revokeObjectURL(old.url);
    if (!closed) publish({phase: "idle", notice});
    if (notify && old?.phase === "ready") {
      try { send(old.id, "released"); } catch { /* disconnected */ }
    }
    if (notify && old && old.phase !== "ready") {
      try { send(old.id, "cancel"); } catch { /* disconnected */ }
    }
  }

  function touch() {
    clearTimeout(timeout);
    timeout = setTimeout(() => reset("Истекло время ожидания", true), TIMEOUT);
  }

  function offer(file: Source) {
    if (closed || job) return;
    if (!crypto.subtle) return reset("Для проверки файла нужен HTTPS");
    if (file.size > STREAM_LIMIT) return reset("Файл больше 16 ГиБ");
    const name = safeName(file.name);
    if (name.length > 255) return reset("Сократите имя файла до 255 символов");
    const id = crypto.randomUUID();
    job = {id, name, size: file.size, file, phase: "waiting", cursor: 0, acknowledged: 0};
    report(job);
    touch();
    try { send(id, "offer", {name, size: file.size, stream: file.size > MAX_BYTES}); }
    catch { reset("Не удалось предложить файл"); }
  }

  async function accept(id: string | undefined) {
    const j = job;
    if (!j || j.id !== id || j.phase !== "offer") return;
    try {
      if (j.size > MAX_BYTES) {
        j.phase = "preparing";
        report(j);
        const sink = await select(j.name);
        if (job !== j) { await sink.abort(); return; }
        j.sink = sink;
        j.hasher = sha256.create();
        j.writing = Promise.resolve();
      } else j.data = new Uint8Array(j.size);
      j.phase = "receiving";
      report(j);
      touch();
      send(j.id, "accept");
    } catch { if (job === j) reset("Для больших файлов выберите место сохранения в поддерживаемом браузере", true); }
  }

  // Cap both the local queue and unacknowledged data. ACKs resume the pump.
  async function pump(j: Job) {
    clearTimeout(retry);
    if (job !== j || j.phase !== "sending" || j.busy) return;
    j.busy = true;
    try {
      while (j.cursor < j.size) {
        if (j.cursor - j.acknowledged >= WINDOW_BYTES) return;
        if (channel.buffered() >= HIGH_WATER) {
          retry = setTimeout(() => pump(j), 40);
          return;
        }
        const offset = j.cursor;
        if (j.file && (!j.data || offset >= (j.blockStart ?? 0) + j.data.length)) {
          const end = Math.min(offset + WINDOW_BYTES, j.size);
          const data = new Uint8Array(await j.file.slice(offset, end).arrayBuffer());
          if (job !== j) return;
          if (data.length !== end - offset) throw Error("short read");
          j.blockStart = offset;
          j.data = data;
          j.hasher!.update(data);
        }
        const start = offset - (j.blockStart ?? 0);
        const part = j.data!.subarray(start, start + CHUNK);
        j.cursor += part.length;
        send(j.id, "part", {offset, bytes: (part as Uint8Array & {toBase64?: () => string}).toBase64?.() ?? btoa(String.fromCharCode(...part))});
        if (job !== j || j.phase !== "sending") return;
      }
      j.phase = "checking";
      j.data = undefined;
      report(j);
      if (j.hasher) j.hash = bytesToHex(j.hasher.digest());
      send(j.id, "finish", {hash: j.hash});
    } catch { if (job === j) reset("Передача прервана", true); }
    finally { j.busy = false; }
  }

  async function prepare(j: Job) {
    j.phase = "preparing";
    report(j);
    touch();
    try {
      if (j.size > MAX_BYTES) {
        j.hasher = sha256.create();
        j.phase = "sending";
        report(j);
        return void pump(j);
      }
      // Read once, and hash exactly the bytes that will be sent.
      const bytes = new Uint8Array(await j.file!.arrayBuffer());
      if (job !== j) return;
      j.file?.dispose?.();
      j.file = undefined;
      if (bytes.length !== j.size) throw new Error();
      const hash = await digest(bytes);
      if (job !== j) return;
      j.hash = hash;
      j.data = bytes;
      j.phase = "sending";
      report(j);
      pump(j);
    } catch { if (job === j) reset("Не удалось прочитать файл", true); }
  }

  async function verify(j: Job, expected: string) {
    j.phase = "checking";
    report(j);
    try {
      if (j.sink) {
        await j.writing;
        if (job !== j) return;
        const hash = bytesToHex(j.hasher!.digest());
        if (hash !== expected) return reset("Контрольная сумма не совпала. Запись отменена", true);
        await j.sink.close();
        j.sink = undefined;
        if (job !== j) return;
        send(j.id, "done", {hash});
        return reset("Файл сохранён · SHA-256 совпал");
      }
      const hash = await digest(j.data!);
      if (job !== j) return;
      if (hash !== expected) return reset("Контрольная сумма не совпала. Файл удалён", true);
      j.url = URL.createObjectURL(new Blob([j.data!], {type: "application/octet-stream"}));
      j.data = undefined;
      clearTimeout(timeout);
      j.phase = "ready";
      report(j);
      send(j.id, "done", {hash});
    } catch { if (job === j) reset("Не удалось проверить файл", true); }
  }

  function receive(frame: string) {
    if (closed || frame.length > 14_000 || !frame.startsWith("file:")) return;
    let m: Record<string, unknown>;
    try { m = JSON.parse(frame.slice(5)); } catch { return; }
    if (!m || typeof m.id !== "string" || !/^[0-9a-f-]{36}$/.test(m.id)) return;
    const j = job;
    if (m.type === "released" && m.id === waitingForRelease) return next();
    if (m.type === "offer") {
      if (m.id === j?.id) return;
      if (j || queue.length || !crypto.subtle || typeof m.name !== "string" || m.name.length > 255 ||
          typeof m.size !== "number" || !Number.isSafeInteger(m.size) || m.size < 0 || m.size > STREAM_LIMIT || (m.size > MAX_BYTES && m.stream !== true)) {
        try { send(m.id, "cancel"); } catch { /* disconnected */ }
        return;
      }
      job = {id: m.id, phase: "offer", name: safeName(m.name), size: m.size, cursor: 0, acknowledged: 0};
      report(job);
      touch();
      return;
    }
    if (!j || j.id !== m.id || j.phase === "ready") return;
    if (m.type === "cancel") return reset("Собеседник отклонил или отменил передачу");
    if (m.type === "accept" && j.phase === "waiting") return void prepare(j);
    if (m.type === "done" && j.phase === "checking" && j.hash && m.hash === j.hash) {
      if (queue.length && j.size <= MAX_BYTES) waitingForRelease = j.id;
      reset("Собеседник получил файл. SHA-256 совпал", false, true);
      if (!waitingForRelease) next();
      return;
    }
    if (m.type === "ack" && j.phase === "sending" && typeof m.offset === "number" &&
        Number.isSafeInteger(m.offset) && m.offset % CHUNK === 0 &&
        m.offset > j.acknowledged && m.offset <= j.cursor) {
      j.acknowledged = m.offset;
      report(j);
      touch();
      queueMicrotask(() => pump(j));
      return;
    }
    if (j.phase !== "receiving" || (!j.data && !j.sink)) return;
    if (m.type === "finish") {
      if (j.cursor !== j.size || typeof m.hash !== "string" || !/^[a-f0-9]{64}$/.test(m.hash))
        return reset("Файл получен не полностью", true);
      return void verify(j, m.hash);
    }
    if (m.type !== "part") return;
    try {
      const length = Math.min(CHUNK, j.size - j.cursor);
      if (!length || m.offset !== j.cursor || typeof m.bytes !== "string" ||
          m.bytes.length !== 4 * Math.ceil(length / 3)) throw new Error();
      const bytes = atob(m.bytes);
      if (bytes.length !== length) throw new Error();
      if (j.sink) {
        if (j.cursor - j.acknowledged + length > WINDOW_BYTES) throw Error("window exceeded");
        const block = new Uint8Array(length);
        for (let i = 0; i < length; i++) block[i] = bytes.charCodeAt(i);
        j.cursor += length;
        const offset = j.cursor;
        j.writing = j.writing!.then(async () => {
          if (job !== j) return;
          j.hasher!.update(block);
          await j.sink!.write(block);
          if (job !== j) return;
          if (offset % (4 * CHUNK) === 0 || offset === j.size) {
            j.acknowledged = offset;
            touch();
            report(j);
            send(j.id, "ack", {offset});
          }
        }).catch(() => { if (job === j) reset("Ошибка записи на диск", true); });
        return;
      }
      for (let i = 0; i < length; i++) j.data![j.cursor++] = bytes.charCodeAt(i);
      if (j.cursor % (4 * CHUNK) === 0 || j.cursor === j.size) {
        report(j);
        touch();
        send(j.id, "ack", {offset: j.cursor});
      }
    } catch { reset("Ошибка при получении файла", true); }
  }

  const unsubscribe = channel.subscribe(receive);
  return {
    offer, accept, enqueue, next,
    clearQueue: () => {
      clearQueue();
      if (job) { job.reportedAt = undefined; report(job); }
      else if (!closed) publish({phase:"idle"});
    },
    cancel: (id: string | undefined) => {
      if (job && job.id === id) reset(job.phase === "ready" ? undefined : "Передача отменена", true);
    },
    dispose: () => { closed = true; unsubscribe(); reset(); },
  };
}

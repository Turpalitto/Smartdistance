import { useEffect, useRef, useState } from "react";
import { Download, FileCheck2, Paperclip } from "lucide-react";
import { createTransfer, MAX_BYTES, type FileChannel, type FileView } from "./fileTransfer";
import { folderArchive } from "./folder";
import "./files.css";

const descriptions = {
  idle: "До 16 ГиБ · свыше 32 МиБ нужен браузер с записью на диск",
  waiting: "Ждём согласия получателя",
  offer: "Вам предлагают файл",
  preparing: "Подготовка файла",
  sending: "Отправка",
  receiving: "Получение",
  checking: "Проверка целостности",
  ready: "Файл получен · SHA-256 совпал",
};

function sizeLabel(size: number) {
  if (size < 1024) return size + " Б";
  const mib = size >= 1024 * 1024;
  return (size / (mib ? 1024 * 1024 : 1024)).toLocaleString("ru", {
    maximumFractionDigits: 2,
  }) + (mib ? " МиБ" : " КиБ");
}

export function Files({ channel }: { channel: FileChannel }) {
  const [view, setView] = useState<FileView>({phase: "idle"});
  const transfer = useRef<ReturnType<typeof createTransfer> | null>(null);
  const folder = useRef<HTMLInputElement>(null);
  const input = useRef<HTMLInputElement>(null);

  useEffect(() => {
    setView({phase: "idle"});
    const session = createTransfer(channel, setView);
    transfer.current = session;
    return () => {
      transfer.current = null;
      session.dispose();
    };
  }, [channel]);

  const { phase, size, name, url, progress = 0 } = view;
  const active = phase === "sending" || phase === "receiving";
  const ready = phase === "ready";
  return (
    <section className="sd-files" aria-label="Передача файлов">
      <div className="sd-files-info">
        {ready ? <FileCheck2 aria-hidden /> : <Paperclip aria-hidden />}
        <div>
          <strong role="status">{view.notice ?? descriptions[phase]}</strong>
          {name && <div><bdi>{name}</bdi> · {sizeLabel(size ?? 0)}</div>}
          {phase === "offer" && <div>Принимайте файлы только от знакомых людей. {(size ?? 0) > MAX_BYTES ? "Выберите место сохранения перед приёмом." : "Сохранение вручную."}</div>}
          {active && <div className="sd-files-bar">
            <progress aria-label={descriptions[phase]} value={progress} max={1} />
            <span>{Math.floor(progress * 100)}%</span>
          </div>}
        </div>
      </div>
      <div className="sd-files-actions">
        {!!view.pending && <>
          <span>В очереди {view.pending} · далее <bdi>{view.nextName}</bdi></span>
          <button type="button" onClick={() => transfer.current?.clearQueue()}>Очистить очередь</button>
        </>}
        {phase === "idle" && view.pending ? (
          <span>Ждём, пока получатель сохранит и уберёт файл</span>
        ) : phase === "idle" ? (
          <>
            <input ref={input} multiple hidden type="file" aria-label="Выбрать файл"
              onChange={event => {
                const files = Array.from(event.target.files ?? []);
                event.target.value = "";
                transfer.current?.enqueue(files);
              }} />
            <button type="button" onClick={() => input.current?.click()}>Выбрать файлы</button>
            <input ref={folder} hidden multiple type="file" aria-label="Выбрать папку"
              {...{webkitdirectory:""}} onChange={event => {
                const files = Array.from(event.target.files ?? []);
                event.target.value = "";
                if (!files.length) return;
                try { transfer.current?.enqueue([folderArchive(files)]); }
                catch (e) { setView({phase:"idle", notice: e instanceof Error ? e.message : "Ошибка выбора папки"}); }
              }} />
            {typeof document !== "undefined" && "webkitdirectory" in document.createElement("input") &&
              <button type="button" onClick={() => folder.current?.click()}>Папка в ZIP</button>}
          </>
        ) : (
          <>
            {phase === "offer" && <button type="button" onClick={() => transfer.current?.accept(view.id)}>Принять файл</button>}
            {ready && url && <a href={url} download={name}><Download aria-hidden /> Скачать файл</a>}
            <button type="button" className="sd-files-dismiss" onClick={() => transfer.current?.cancel(view.id)}>
              {ready ? "Убрать файл" : phase === "offer" ? "Отклонить файл" : "Отменить передачу"}
            </button>
          </>
        )}
      </div>
    </section>
  );
}

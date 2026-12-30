import { DocumentLayer } from "./DocumentLayer";
import { ViewLens } from "./Lens";
import { VideoStats } from "./VideoStats";
import { Ink } from "./Ink";
import { Voice } from "./Voice";
import { Files } from "./Files";
import { RelaySettings } from "./RelaySettings";
import { PrivacyStudio } from "./PrivacyStudio";
import { useEffect, useRef, useState } from "react";
import {
  ArrowRight,
  ArrowRightLeft,
  History,
  Settings,
  HelpCircle,
  Copy,
  QrCode,
  Link2,
  Clipboard,
  LockKeyhole,
  MonitorSmartphone,
  Hash,
  X,
  Check,
  ScreenShare,
  Trash2,
  Unplug,
  UserRound,
  ShieldCheck,
  ClipboardPaste,
} from "lucide-react";
import { QRCodeSVG } from "qrcode.react";
import Phone from "./Phone";
import { format, useRelay } from "./useRelay";
const labels = ["Подключение", "История", "Настройки"],
  tabs = ["По ID", "QR-код", "Ссылка"];
function App() {
  const [modal, show] = useState(""),
    [tab, select] = useState(0),
    [target, input] = useState(location.hash.match(/^#(\d{9})$/)?.[1] || ""),
    [full, expand] = useState(false),
    [msg, setMsg] = useState(""),
    [text, write] = useState(""),
    [name, rename] = useState(localStorage.relayName || "Мой профиль"),
    [motion, motionSet] = useState(localStorage.relayMotion !== "off");
  const timer = useRef(0),
    video = useRef<HTMLVideoElement>(null);
  function notify(s: string) {
    setMsg(s);
    clearTimeout(timer.current);
    timer.current = window.setTimeout(() => setMsg(""), 3500);
  }
  const r = useRelay(notify),
    url = location.href.split("#")[0] + "#" + r.id,
    active = r.phase === "active";
  useEffect(() => {
    if (video.current) video.current.srcObject = r.stream || null;
  }, [r.stream]);
  useEffect(() => {
    show("");
    expand(false);
    write("");
  }, [r.phase]);
  useEffect(() => {
    const esc = (e: KeyboardEvent) => {
      if (e.key === "Escape") {
        if (modal) show("");
        else expand(false);
      }
    };
    window.addEventListener("keydown", esc);
    return () => window.removeEventListener("keydown", esc);
  }, [modal]);
  async function copy(s: string) {
    try {
      await navigator.clipboard.writeText(s);
      notify("Скопировано");
    } catch {
      notify("Браузер не разрешил копирование");
    }
  }
  async function paste(fn: (s: string) => void) {
    try {
      fn(await navigator.clipboard.readText());
    } catch {
      notify("Разрешите доступ к буферу обмена или вставьте вручную");
    }
  }
  const update = (s: string) => input(s.replace(/\D/g, "").slice(0, 9));
  const qr = (
    <div className="qr">
      <QRCodeSVG value={url} size={144} />
      <p>Отсканируйте камерой второго устройства и нажмите «Подключиться».</p>
    </div>
  );
  const clip = "Буфер обмена",
    help = "Как подключиться?",
    code = "QR-код устройства",
    waiting = r.phase === "wait",
    incoming = r.phase === "incoming";
  return (
    <div className={motion ? "" : "still"}>
      <header>
        <div className="bar">
          <button
            className="brand"
            onClick={() => {
              show("");
              select(0);
              expand(false);
            }}
          >
            <span>
              <ArrowRightLeft strokeWidth={2.8} />
            </span>
            Smartdistance
          </button>
          <nav>
            {[MonitorSmartphone, History, Settings].map((I, i) => (
              <button
                key={i}
                className={
                  modal === labels[i] || (!labels.includes(modal) && !i)
                    ? "chosen"
                    : ""
                }
                onClick={() => show(i ? labels[i] : "")}
              >
                <I />
                {labels[i]}
              </button>
            ))}
          </nav>
          <div className="user">
            <button title="Помощь" onClick={() => show(help)}>
              <HelpCircle />
            </button>
            <button
              className="avatar"
              title={name || "Профиль"}
              onClick={() => show(labels[2])}
            >
              {name.trim() ? (
                name
                  .trim()
                  .split(/\s+/)
                  .slice(0, 2)
                  .map((s: string) => s[0])
                  .join("")
                  .toUpperCase()
              ) : (
                <UserRound />
              )}
            </button>
          </div>
        </div>
      </header>
      {!active || !r.channel ? (
        <main>
          <article>
            <h1>Удалённый доступ</h1>
            <p className="intro">
              Показывайте экран и обменивайтесь текстом в браузере
            </p>
            <section className="identity">
              <div className="idlogo">
                <MonitorSmartphone />
              </div>
              <div>
                <div className="idlabel">Ваш ID · {r.online ? "В сети" : "Нет связи"}</div>
                <div className="number">
                  {format(r.id)}
                  <button title="Скопировать ID" onClick={() => copy(r.id)}>
                    <Copy />
                  </button>
                </div>
              </div>
              <button
                className="qbutton"
                title={code}
                onClick={() => show(code)}
              >
                <QrCode />
              </button>
            </section>
            <section className="panel">
              <h2>Подключение к устройству</h2>
              <div className="tabs">
                {[Hash, QrCode, Link2].map((Icon, i) => (
                  <button
                    key={i}
                    className={tab === i ? "selected" : ""}
                    onClick={() => select(i)}
                  >
                    <Icon />
                    {tabs[i]}
                  </button>
                ))}
              </div>
              {tab === 0 ? (
                <form
                  onSubmit={(e) => {
                    e.preventDefault();
                    r.connect(target);
                  }}
                >
                  <div className="field">
                    <input
                      aria-label="ID устройства"
                      inputMode="numeric"
                      value={format(target)}
                      placeholder="Введите ID устройства"
                      onChange={(e) => update(e.target.value)}
                    />
                    <button
                      type="button"
                      title="Вставить ID"
                      onClick={() => paste(update)}
                    >
                      <ClipboardPaste />
                    </button>
                  </div>
                  <button className="primary">
                    Подключиться <ArrowRight />
                  </button>
                </form>
              ) : tab === 1 ? (
                qr
              ) : (
                <>
                  <p>Отправьте приглашение на второе устройство.</p>
                  <input
                    aria-label="Ссылка"
                    readOnly
                    value={url}
                    onFocus={(e) => e.target.select()}
                  />
                  <button className="primary" onClick={() => copy(url)}>
                    <Copy />
                    Скопировать ссылку
                  </button>
                </>
              )}
            </section>
            <div className="secure">
              <LockKeyhole />
              Подключение только с согласия владельца
            </div>
          </article>
          <Phone
            full={full}
            expand={() => expand(!full)}
            clip={() => show(clip)}
          />
        </main>
      ) : (
        <section className="session panel">
          <div className="session-head">
            <h2>Сеанс с {format(r.other)}</h2>
            <button className="exit-now" onClick={() => r.end()}>
              <Unplug /> Завершить сеанс
            </button>
          </div>
          <p>Собеседник не может управлять вашим устройством.</p>
          {r.source ? (
            <PrivacyStudio channel={r.channel} source={r.source} broadcast={r.broadcast} stop={r.stopShare}/>
          ) : r.stream ? (
            <Ink channel={r.channel}>
              <video autoPlay muted playsInline controls ref={video} />
              <DocumentLayer channel={r.channel}/>
            </Ink>
          ) : r.outgoing ? (
            <p>Ожидание трансляции собеседника…</p>
          ) : (
            <button className="primary" onClick={r.share}>
              <ScreenShare />
              Показать экран
            </button>
          )}
          {r.stream && <ViewLens channel={r.channel}/>}
          {r.stream && r.videoPeer && <VideoStats pc={r.videoPeer} video={video}/>}
          {r.voicePeer && r.voiceConnection && (
            <Voice key={r.other} peer={r.voicePeer} connection={r.voiceConnection} outgoing={r.outgoing}/>
          )}
          <Files channel={r.channel}/>
          <button className="primary" onClick={() => show(clip)}>
            <Clipboard />
            {clip}
          </button>
        </section>
      )}
      {(modal || waiting || incoming || r.received) && (
        <div
          className="overlay"
          onClick={() => {
            if (r.received) r.setReceived("");
            else show("");
          }}
        >
          <section
            role="dialog"
            aria-modal="true"
            className="dialog panel"
            onClick={(e) => e.stopPropagation()}
          >
            <div className="row">
              <h2>
                {r.received
                  ? "Полученный текст"
                  : waiting
                    ? "Ожидание подтверждения"
                    : incoming
                      ? "Запрос на подключение"
                      : modal}
              </h2>
              <button
                title="Закрыть"
                onClick={() => {
                  if (r.received) r.setReceived("");
                  else if (waiting || incoming) r.end();
                  else show("");
                }}
              >
                <X />
              </button>
            </div>
            {r.received ? (
              <>
                <textarea readOnly value={r.received} />
                <button className="primary" onClick={() => copy(r.received)}>
                  Копировать
                </button>
              </>
            ) : waiting || incoming ? (
              <>
                <p>Устройство {format(r.other)}</p>
                {incoming ? (
                  <>
                    <p>
                      Разрешить обмен текстом? Для показа экрана, голосового вызова и получения файлов потребуется отдельное согласие.
                      Подключайтесь только к знакомым устройствам.
                    </p>
                    <button className="primary" onClick={r.accept}>
                      Разрешить
                    </button>
                  </>
                ) : (
                  <p>Подтвердите запрос на втором устройстве.</p>
                )}
                <button className="danger" onClick={() => r.end()}>
                  {waiting ? "Отмена" : "Отклонить"}
                </button>
              </>
            ) : modal === code ? (
              qr
            ) : modal === clip ? (
              <>
                <p>
                  {active
                    ? "Текст передаётся только после отправки."
                    : "Локальный блокнот демо-режима"}
                </p>
                <textarea
                  value={text}
                  maxLength={4000}
                  placeholder="Введите текст"
                  onChange={(e) => write(e.target.value)}
                />
                <div className="row">
                  <button onClick={() => paste((s) => write(s.slice(0, 4000)))}>
                    Вставить
                  </button>
                  <button onClick={() => copy(text)}>Копировать</button>
                </div>
                {active && (
                  <button
                    disabled={!text}
                    className="primary"
                    onClick={() => {
                      r.send(text);
                      write("");
                      show("");
                      notify("Текст отправлен");
                    }}
                  >
                    Отправить
                  </button>
                )}
              </>
            ) : modal === help ? (
              <>
                <p>
                  1. Откройте Smartdistance на двух устройствах. На устройстве помощника
                  введите ID второго устройства. Или откройте его ссылку либо
                  QR-код.
                </p>
                <p>
                  2. Нажмите «Подключиться». Владелец второго устройства должен
                  подтвердить запрос и отдельно разрешить показ экрана.
                </p>
                <p>
                  3. Для звонка нажмите «Позвонить». Микрофон включится после
                  ответа и разрешения браузера. Получатель файла сам решает,
                  принимать ли его и сохранять ли на устройстве.
                </p>
                <p>
                  4. Во время показа нажмите «Рисовать», чтобы отметить нужное место.
                  Захват экрана доступен не во всех мобильных браузерах.
                  Управление касаниями в веб-версии показано только на демо-телефоне.
                </p>
                <p>Сервер связи: {r.online ? "подключён" : "нет соединения"}</p>
              </>
            ) : modal === labels[1] ? (
              <>
                {!r.history.length ? (
                  <p>
                    Здесь появятся завершённые и текущие подключения. Пока
                    сеансов нет.
                  </p>
                ) : (
                  <>
                    {r.history.map((h, i) => (
                      <button
                        className="record"
                        key={i}
                        onClick={() => {
                          select(0);
                          input(h.id);
                          show("");
                        }}
                      >
                        {format(h.id)}
                        <small>{h.date}</small>
                      </button>
                    ))}
                    <button className="danger" onClick={() => r.setHistory([])}>
                      <Trash2 />
                      Очистить историю
                    </button>
                  </>
                )}
              </>
            ) : (
              <>
                {r.selfHosted && !r.phase && (
                  <RelaySettings expires={r.relayExpiry} enable={r.enableRelay}/>
                )}
                <p>Имя в локальном профиле</p>
                <input
                  value={name}
                  maxLength={36}
                  onChange={(e) => {
                    rename(e.target.value);
                    localStorage.relayName = e.target.value;
                  }}
                />
                <label className="row">
                  Анимации
                  <input
                    type="checkbox"
                    checked={motion}
                    onChange={() => {
                      localStorage.relayMotion = motion ? "off" : "on";
                      motionSet(!motion);
                    }}
                  />
                </label>
                <p className="row">
                  <ShieldCheck />
                  Сервер связи: {r.online ? "подключён" : "нет соединения"}
                </p>
                <button className="primary" onClick={() => show("")}>
                  <Check />
                  Готово
                </button>
              </>
            )}
          </section>
        </div>
      )}
      {msg && (
        <div className="toast" role="status">
          {msg}
        </div>
      )}
    </div>
  );
}
export default App;

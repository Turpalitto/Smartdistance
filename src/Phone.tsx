import { useEffect, useState } from "react";
import {
  BatteryFull,
  Wifi,
  Signal,
  Cloud,
  Maximize,
  Minimize,
  RotateCw,
  Clipboard,
  Keyboard,
  Volume2,
  VolumeX,
  Power,
  Camera,
  MessageSquare,
  Phone as Call,
  ChevronLeft,
  Mic,
  ScanLine,
} from "lucide-react";
const names = [
  "Google Play",
  "Фото",
  "Gmail",
  "Карты",
  "Телефон",
  "Сообщения",
  "Chrome",
  "Камера",
];
function Icon({ i }: { i: number }) {
  return (
    <span className={"appicon i" + i}>
      {
        [
          <svg viewBox="0 0 40 40">
            <path fill="#39b6fa" d="M7 2v36L25 20Z" />
            <path fill="#21ba72" d="M7 2l22 12-7 7Z" />
            <path fill="#ffce30" d="M28 13l11 7-11 7-7-7Z" />
            <path fill="#fa4151" d="M7 38l21-11-7-7Z" />
          </svg>,
          <svg viewBox="0 0 40 40">
            {["#fbbc04", "#ea4335", "#4285f4", "#34a853"].map((c, j) => (
              <path
                key={c}
                transform={`rotate(${90 * j} 20 20)`}
                fill={c}
                d="M0 20a10 10 0 0 1 20 0Z"
              />
            ))}
          </svg>,
          <svg viewBox="0 0 40 40" strokeWidth="7" fill="none">
            <path stroke="#4285f4" d="M4 34V9" />
            <path stroke="#34a853" d="M36 34V9" />
            <path stroke="#ea4335" d="M2 9L20 22 38 9" />
          </svg>,
          <svg viewBox="0 0 40 40">
            <path
              fill="#30ac65"
              d="M20 39C18 30 5 25 5 15a15 15 0 1 1 30 0c0 10-13 15-15 24"
            />
            <path fill="#4285f4" d="M6 21Q0 4 20 0l8 2Z" />
            <path fill="#fbbc04" d="M6 21L27 1l4 4L10 26Z" />
            <circle cx="20" cy="15" r="6" fill="#ea4335" />
          </svg>,
          <Call fill="white" />,
          <MessageSquare fill="white" />,
          <b />,
          <Camera />,
        ][i]
      }
    </span>
  );
}
export default function Phone({
  full,
  expand,
  clip,
}: {
  full: boolean;
  expand: () => void;
  clip: () => void;
}) {
  const [app, set] = useState(""),
    [rot, rotate] = useState(false),
    [muted, mute] = useState(false),
    [off, power] = useState(false),
    [text, type] = useState(""),
    [time, tick] = useState(new Date());
  useEffect(() => {
    const t = setInterval(() => tick(new Date()), 10000);
    return () => clearInterval(t);
  }, []);
  const clock = time.toLocaleTimeString("ru", {
    hour: "2-digit",
    minute: "2-digit",
  });
  const tools = [
      full ? Minimize : Maximize,
      RotateCw,
      Clipboard,
      Keyboard,
      muted ? VolumeX : Volume2,
      Power,
    ],
    labels = [
      full ? "Свернуть" : "На весь экран",
      "Повернуть",
      "Буфер обмена",
      "Клавиатура",
      muted ? "Включить звук" : "Отключить звук",
      off ? "Включить" : "Выключить",
    ];
  return (
    <section className={"stage " + (full ? "expanded" : "")}>
      <div className="orbits" />
      <div className={"device " + (rot ? "rot" : "")}>
        <div className={"screen " + (off ? "off" : "")}>
          {!off && (
            <>
              <div className="status">
                <span>{clock}</span>
                <span>
                  {muted && <VolumeX />}
                  <Wifi />
                  <Signal fill="white" />
                  <BatteryFull />
                </span>
              </div>
              {!app ? (
                <div className="home">
                  <div className="clock">{clock}</div>
                  <div className="date">
                    {time.toLocaleDateString("ru", {
                      weekday: "short",
                      day: "numeric",
                      month: "short",
                    })}
                    <i />{" "}
                    <span className="weather">
                      <Cloud fill="white" />
                    </span>{" "}
                    23°
                  </div>
                  <div className="apps">
                    {names.map((name, i) => (
                      <button
                        title={name}
                        key={name}
                        onClick={() => {
                          type("");
                          set(name);
                        }}
                      >
                        <Icon i={i} />
                        {i < 4 && <small>{name}</small>}
                      </button>
                    ))}
                  </div>
                  <button className="search" onClick={() => set("Поиск")}>
                    <strong>G</strong>
                    <Mic />
                    <ScanLine />
                  </button>
                </div>
              ) : (
                <div className="opened">
                  <button onClick={() => set("")}>
                    <ChevronLeft />
                    {app}
                  </button>
                  {app === "Фото" ? (
                    <img src="/wallpaper.jpg" />
                  ) : app === "Телефон" ? (
                    <>
                      <h3>{text}</h3>
                      <div className="dial">
                        {"123456789*0#".split("").map((n) => (
                          <button key={n} onClick={() => type((t) => t + n)}>
                            {n}
                          </button>
                        ))}
                      </div>
                      <button onClick={() => type("")}>Сбросить</button>
                    </>
                  ) : [
                      "Поиск",
                      "Клавиатура",
                      "Chrome",
                      "Gmail",
                      "Сообщения",
                    ].includes(app) ? (
                    <>
                      <textarea
                        autoFocus
                        placeholder="Введите текст…"
                        value={text}
                        onChange={(e) => type(e.target.value)}
                      />
                      <button
                        onClick={() => navigator.clipboard?.writeText(text)}
                      >
                        Копировать
                      </button>
                    </>
                  ) : (
                    <>
                      <Icon i={names.indexOf(app)} />
                      <p>Демо-режим</p>
                    </>
                  )}
                </div>
              )}
              <button
                className="gesture"
                title="Домой"
                onClick={() => set("")}
              />
            </>
          )}
        </div>
      </div>
      <div className="tools">
        {tools.map((Tool, i) => (
          <button
            title={labels[i]}
            aria-label={labels[i]}
            key={i}
            onClick={() =>
              [
                expand,
                () => rotate(!rot),
                clip,
                () => {
                  power(false);
                  set("Клавиатура");
                },
                () => mute(!muted),
                () => power(!off),
              ][i]()
            }
          >
            <Tool />
          </button>
        ))}
      </div>
      <div className="caption">
        <i /> Демо-режим <span>•</span> Pixel 8 Pro
      </div>
    </section>
  );
}

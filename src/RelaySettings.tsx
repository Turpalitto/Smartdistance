import { useState } from "react";

export function RelaySettings({ expires, enable }: {
  expires: number;
  enable: (code: string) => Promise<void>;
}) {
  const [code, setCode] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState(false);
  return <form onSubmit={async e => {
    e.preventDefault();
    if (busy || !code.trim()) return;
    setBusy(true);
    setError(false);
    setCode("");
    try { await enable(code); } catch { setError(true); }
    finally { setBusy(false); }
  }}>
    <strong>Резервный маршрут TURN</strong>
    <p>{expires ? "Доступен до " + new Date(expires * 1000).toLocaleString("ru") :
      "Если прямое соединение не проходит, введите одноразовый код администратора до начала сеанса."}</p>
    <input type="password" autoComplete="off" maxLength={256} placeholder="Одноразовый код TURN"
      aria-label="Одноразовый код TURN" value={code} onChange={e => setCode(e.target.value)}/>
    <button className="primary" disabled={busy || !code.trim()}>{busy ? "Проверка…" : "Подключить TURN"}</button>
    {error && <p role="alert">Проверьте код и доступность сервера.</p>}
  </form>;
}

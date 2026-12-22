// Run on the target Linux host. Never print credentials or request relay tickets.
import { resolve4 } from "node:dns/promises";
import { networkInterfaces } from "node:os";
import { pathToFileURL } from "node:url";
import { readConfig, validate } from "./config.mjs";

export async function check(domain, ip, dns = resolve4, interfaces = networkInterfaces) {
  validate(domain, ip);
  const local = Object.values(interfaces()).flat().some(item => item && !item.internal && item.address === ip);
  if (!local) throw Error("PUBLIC_IP не назначен интерфейсу сервера");
  const addresses = await dns(domain);
  if (addresses.length !== 1 || addresses[0] !== ip)
    throw Error("Нужна единственная A-запись домена с адресом PUBLIC_IP");
}

export async function health(domain, request = fetch) {
  const response = await request("https://" + domain + "/healthz", {
    signal: AbortSignal.timeout(8000), redirect:"error", cache:"no-store"
  });
  if (!response.ok || (await response.json()).ok !== true) throw Error("Сервис выдачи TURN недоступен");
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  const {DOMAIN, PUBLIC_IP} = process.env;
  try {
    await check(DOMAIN,PUBLIC_IP);
    readConfig(".secrets/turnserver.conf", DOMAIN, PUBLIC_IP);
    console.log("Проверены интерфейс, DNS и конфигурация TURN");
    if (process.argv.includes("--live")) {
      await health(DOMAIN);
      console.log("HTTPS и /healthz отвечают. Передачу через TURN проверяйте отдельным сеансом.");
    }
  } catch (e) { console.error(e.message); process.exitCode = 1; }
}

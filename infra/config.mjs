import { isIPv4 } from "node:net";
import { randomBytes } from "node:crypto";
import { mkdirSync, readFileSync, writeFileSync, statSync } from "node:fs";
import { pathToFileURL } from "node:url";

const blocked = [
  "0.0.0.0-0.255.255.255", "10.0.0.0-10.255.255.255",
  "100.64.0.0-100.127.255.255", "127.0.0.0-127.255.255.255",
  "169.254.0.0-169.254.255.255", "172.16.0.0-172.31.255.255",
  "192.0.0.0-192.0.0.255", "192.0.2.0-192.0.2.255",
  "192.168.0.0-192.168.255.255", "198.18.0.0-198.19.255.255",
  "198.51.100.0-198.51.100.255", "203.0.113.0-203.0.113.255",
  "224.0.0.0-255.255.255.255"
];

function ipv4Number(ip) {
  return ip.split(".").reduce((n, octet) => n * 256 + Number(octet), 0);
}

export function validate(domain, ip) {
  if (typeof domain !== "string" || domain.length > 127 ||
      !/^(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,63}$/.test(domain) ||
      /(?:^|\.)(?:example\.(?:com|org|net)|local|localhost|test|invalid)$/.test(domain)) {
    throw new Error("Set DOMAIN to your lowercase DNS hostname without protocol or port");
  }
  if (!isIPv4(ip) || blocked.some(range => {
    const [low, high] = range.split("-").map(ipv4Number);
    return low <= ipv4Number(ip) && ipv4Number(ip) <= high;
  })) throw new Error("Set PUBLIC_IP to a public IPv4 address assigned to the host");
}

export function render(domain, ip, secret) {
  validate(domain, ip);
  if (!/^[a-f0-9]{64}$/.test(secret)) throw new Error("Invalid TURN secret");
  return [
    "listening-ip=" + ip, "relay-ip=" + ip, "listening-port=3478",
    "min-port=49160", "max-port=49259",
    "realm=" + domain, "fingerprint", "use-auth-secret", "static-auth-secret=" + secret,
    "user-quota=8", "total-quota=80", "max-bps=3000000",
    "no-cli", "no-tcp-relay", "no-multicast-peers", "no-tls", "no-dtls",
    "no-software-attribute", "log-file=stdout", "simple-log", "pidfile=/tmp/coturn.pid",
    ...blocked.map(range => "denied-peer-ip=" + range),
    "denied-peer-ip=::-ffff:ffff:ffff:ffff:ffff:ffff:ffff:ffff", ""
  ].join("\n");
}

export function readConfig(path, domain, ip) {
  const config = readFileSync(path, "utf8");
  const secret = /^static-auth-secret=([a-f0-9]{64})$/m.exec(config)?.[1];
  if (!secret || config !== render(domain, ip, secret)) {
    throw new Error("TURN configuration mismatch. Check DOMAIN, PUBLIC_IP and regenerate config.");
  }
  return secret;
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  const { DOMAIN, PUBLIC_IP } = process.env;
  const path = ".secrets/turnserver.conf";
  validate(DOMAIN, PUBLIC_IP);
  if (process.argv[2] === "init") {
    mkdirSync(".secrets", { recursive: true, mode: 0o700 });
    if ((statSync(".secrets").mode & 0o077) !== 0) throw new Error("Set chmod 700 .secrets");
    // Only the file is mounted into the containers. The host directory is private.
    writeFileSync(path, render(DOMAIN, PUBLIC_IP, randomBytes(32).toString("hex")),
      { flag: "wx", mode: 0o444 });
  }
  readConfig(path, DOMAIN, PUBLIC_IP);
  console.log("Configuration OK for " + DOMAIN);
}

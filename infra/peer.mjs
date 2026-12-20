import { PeerServer } from "peer";

PeerServer({
  host: "0.0.0.0",
  port: 9000,
  path: "/peer",
  proxied: true,
  allow_discovery: false,
  concurrent_limit: 500,
  corsOptions: { origin: "https://" + process.env.DOMAIN }
});

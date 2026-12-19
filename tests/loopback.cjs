// Local signaling and STUN fixtures for tests/browser.py. No external peers.
const { PeerServer } = require("peer");
const Turn = require("node-turn");
PeerServer({ host: "127.0.0.1", port: 9000 });
new Turn({
  authMech: "long-term",
  credentials: {},
  listeningIps: ["127.0.0.1"],
  relayIps: ["127.0.0.1"],
}).start();

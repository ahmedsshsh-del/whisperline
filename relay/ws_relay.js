"use strict";

const http = require("http");
const { WebSocketServer, WebSocket } = require("ws");

const PORT = parseInt(process.env.PORT || "8080", 10);
const HEARTBEAT_INTERVAL_MS = 25_000;
const HEADER_SIZE = 24; // 4B magic + 16B room_token + 4B sender_slot
const MAGIC_REG = Buffer.from("WLRG", "ascii");
const MAGIC_FWD = Buffer.from("WLFW", "ascii");
const REPLY_OK = Buffer.from("WLOK", "ascii");

// roomHex -> Map<slotHex, WebSocket>
const rooms = new Map();

function upsertSlot(roomHex, slotHex, ws) {
  if ((ws._wlRoom && ws._wlRoom !== roomHex) || (ws._wlSlot && ws._wlSlot !== slotHex)) {
    cleanupSocket(ws);
  }
  let room = rooms.get(roomHex);
  if (!room) {
    room = new Map();
    rooms.set(roomHex, room);
  }
  const oldWs = room.get(slotHex);
  if (oldWs && oldWs !== ws) {
    oldWs._wlRoom = null;
    oldWs._wlSlot = null;
    oldWs.terminate();
  }
  if (room.has(slotHex)) {
    room.delete(slotHex);
  } else if (room.size >= 2) {
    const oldestSlot = room.keys().next().value;
    const evictedWs = room.get(oldestSlot);
    if (evictedWs) {
      evictedWs._wlRoom = null;
      evictedWs._wlSlot = null;
    }
    room.delete(oldestSlot);
  }
  room.set(slotHex, ws);
  ws._wlRoom = roomHex;
  ws._wlSlot = slotHex;
}

function cleanupSocket(ws) {
  const roomHex = ws._wlRoom;
  const slotHex = ws._wlSlot;
  if (!roomHex || !slotHex) return;
  const room = rooms.get(roomHex);
  if (room && room.get(slotHex) === ws) {
    room.delete(slotHex);
    if (room.size === 0) {
      rooms.delete(roomHex);
    }
  }
  ws._wlRoom = null;
  ws._wlSlot = null;
}

const server = http.createServer((req, res) => {
  if ((req.method === "GET" || req.method === "HEAD") && req.url === "/") {
    res.writeHead(200, { "Content-Type": "text/plain; charset=utf-8" });
    res.end(req.method === "HEAD" ? undefined : "WhisperLine WS Relay");
    return;
  }
  res.writeHead(404, { "Content-Type": "text/plain; charset=utf-8" });
  res.end("Not Found");
});

server.on("connection", (socket) => {
  socket.setNoDelay(true);
});

const wss = new WebSocketServer({ server, perMessageDeflate: false, maxPayload: 65536 });

wss.on("connection", (ws, req) => {
  req?.socket?.setNoDelay?.(true);
  ws.isAlive = true;
  ws.on("pong", () => {
    ws.isAlive = true;
  });

  ws.on("message", (raw, isBinary) => {
    ws.isAlive = true;
    if (!isBinary) return;
    const data = Buffer.isBuffer(raw) ? raw : Buffer.from(raw);
    if (data.length < HEADER_SIZE) return;

    const magic = data.subarray(0, 4);
    const roomHex = data.subarray(4, 20).toString("hex");
    const slotHex = data.subarray(20, 24).toString("hex");

    if (magic.equals(MAGIC_REG)) {
      upsertSlot(roomHex, slotHex, ws);
      if (ws.readyState === WebSocket.OPEN) {
        ws.send(REPLY_OK, { binary: true });
      }
      return;
    }

    if (magic.equals(MAGIC_FWD)) {
      if (data.length <= HEADER_SIZE) return;
      upsertSlot(roomHex, slotHex, ws);
      const room = rooms.get(roomHex);
      if (!room) return;
      const payload = data.subarray(HEADER_SIZE);
      const isAudioFrame = payload.length >= 3 &&
        payload[0] === 0x57 &&
        payload[1] === 0x4c &&
        payload[2] === 0x10;
      for (const [peerSlot, peerWs] of room.entries()) {
        if (peerSlot !== slotHex && peerWs.readyState === WebSocket.OPEN) {
          if (peerWs.bufferedAmount > 262144) {
            cleanupSocket(peerWs);
            peerWs.terminate();
          } else if (isAudioFrame && peerWs.bufferedAmount > 4096) {
            // Drop audio frame to prevent multi-second lag buildup on slow mobile data.
          } else if (peerWs.bufferedAmount > 65536) {
            // Drop frame under backpressure.
          } else {
            peerWs.send(payload, { binary: true }, (err) => {
              if (err) cleanupSocket(peerWs);
            });
          }
        }
      }
    }
  });

  ws.on("close", () => cleanupSocket(ws));
  ws.on("error", () => cleanupSocket(ws));
});

const heartbeatTimer = setInterval(() => {
  for (const ws of wss.clients) {
    if (ws.isAlive === false) {
      cleanupSocket(ws);
      ws.terminate();
      continue;
    }
    ws.isAlive = false;
    ws.ping();
  }
}, HEARTBEAT_INTERVAL_MS);

heartbeatTimer.unref();

wss.on("close", () => {
  clearInterval(heartbeatTimer);
});

server.listen(PORT, () => {
  console.log(`WhisperLine WS Relay listening on port ${PORT}`);
});

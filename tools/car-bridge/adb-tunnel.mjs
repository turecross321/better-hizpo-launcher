import net from 'node:net';
import { EventEmitter } from 'node:events';

/**
 * Reverse TCP multiplexer over a single WebSocket from the Phone Companion App.
 *
 * Wire format (binary frames for data, JSON text frames for control):
 *   Control (JSON text):
 *     Daemon -> Phone: { type: 'open', id } | { type: 'close', id } | { type: 'ping', ts }
 *     Phone  -> Daemon: { type: 'hello', headUnitIp, phoneName } | { type: 'opened', id }
 *                     | { type: 'close', id, reason? } | { type: 'pong', ts }
 *   Data (Binary):
 *     [4-byte big-endian uint32 connId][payload bytes...]
 */
export class AdbTunnelServer extends EventEmitter {
  constructor({ listenHost = '127.0.0.1', listenPort = 15555 } = {}) {
    super();
    this.listenHost = listenHost;
    this.listenPort = listenPort;
    this.ws = null;
    this.headUnitIp = null;
    this.phoneName = null;
    this.connectedAt = null;
    this.lastPongMs = null;
    this.latencyMs = null;
    this.nextConnId = 1;
    /** @type {Map<number, net.Socket>} */
    this.sockets = new Map();
    this.tcpServer = null;
    this.pingTimer = null;
  }

  start() {
    this.tcpServer = net.createServer((socket) => this.#onLocalTcp(socket));
    this.tcpServer.on('error', (err) => {
      console.error('[adb-tunnel] tcp server error:', err.message);
    });
    this.tcpServer.listen(this.listenPort, this.listenHost, () => {
      console.log(`[adb-tunnel] listening on ${this.listenHost}:${this.listenPort}`);
    });
  }

  stop() {
    if (this.pingTimer) clearInterval(this.pingTimer);
    this.#closeAllSockets();
    if (this.ws) {
      try { this.ws.close(); } catch {}
      this.ws = null;
    }
    if (this.tcpServer) {
      try { this.tcpServer.close(); } catch {}
      this.tcpServer = null;
    }
  }

  isConnected() {
    return this.ws !== null && this.ws.readyState === 1;
  }

  status() {
    return {
      connected: this.isConnected(),
      listenAddr: `${this.listenHost}:${this.listenPort}`,
      headUnitIp: this.headUnitIp,
      phoneName: this.phoneName,
      connectedAt: this.connectedAt,
      latencyMs: this.latencyMs,
      activeStreams: this.sockets.size,
    };
  }

  attachPhoneSocket(ws) {
    if (this.ws && this.ws !== ws) {
      console.log('[adb-tunnel] replacing existing phone tunnel connection');
      this.#closeAllSockets();
      try { this.ws.close(1000, 'replaced'); } catch {}
    }
    this.ws = ws;
    this.connectedAt = new Date().toISOString();
    this.headUnitIp = null;
    this.phoneName = null;
    this.latencyMs = null;

    if (this.pingTimer) clearInterval(this.pingTimer);
    this.pingTimer = setInterval(() => {
      if (this.isConnected()) {
        this.#sendJson({ type: 'ping', ts: Date.now() });
      }
    }, 15000);

    ws.on('message', (data, isBinary) => {
      if (isBinary) {
        const buf = Buffer.isBuffer(data) ? data : Buffer.from(data);
        if (buf.length < 4) return;
        const id = buf.readUInt32BE(0);
        const sock = this.sockets.get(id);
        if (sock && !sock.destroyed) {
          sock.write(buf.subarray(4));
        }
        return;
      }
      let msg;
      try {
        msg = JSON.parse(data.toString('utf8'));
      } catch {
        return;
      }
      if (msg.type === 'hello') {
        this.headUnitIp = msg.headUnitIp || null;
        this.phoneName = msg.phoneName || null;
        console.log(`[adb-tunnel] phone connected (${this.phoneName || 'phone'} -> HU ${this.headUnitIp || '?'})`);
        this.emit('status', this.status());
      } else if (msg.type === 'close') {
        const sock = this.sockets.get(msg.id);
        if (sock) {
          this.sockets.delete(msg.id);
          sock.end();
        }
      } else if (msg.type === 'pong' && typeof msg.ts === 'number') {
        this.lastPongMs = Date.now();
        this.latencyMs = Math.max(0, this.lastPongMs - msg.ts);
      }
    });

    ws.on('close', () => {
      if (this.ws === ws) {
        console.log('[adb-tunnel] phone disconnected');
        this.ws = null;
        this.headUnitIp = null;
        this.connectedAt = null;
        if (this.pingTimer) {
          clearInterval(this.pingTimer);
          this.pingTimer = null;
        }
        this.#closeAllSockets();
        this.emit('status', this.status());
      }
    });

    ws.on('error', (err) => {
      console.error('[adb-tunnel] ws error:', err.message);
    });

    this.emit('status', this.status());
  }

  #onLocalTcp(socket) {
    if (!this.isConnected()) {
      socket.destroy();
      return;
    }
    const id = this.nextConnId++;
    if (this.nextConnId > 0x7fffffff) this.nextConnId = 1;
    this.sockets.set(id, socket);
    socket.setNoDelay(true);

    this.#sendJson({ type: 'open', id });

    socket.on('data', (chunk) => {
      if (!this.isConnected()) {
        socket.destroy();
        return;
      }
      const frame = Buffer.allocUnsafe(4 + chunk.length);
      frame.writeUInt32BE(id, 0);
      chunk.copy(frame, 4);
      try {
        this.ws.send(frame, { binary: true });
      } catch {
        socket.destroy();
      }
    });

    const cleanup = () => {
      if (this.sockets.delete(id) && this.isConnected()) {
        this.#sendJson({ type: 'close', id });
      }
    };
    socket.on('close', cleanup);
    socket.on('error', cleanup);
  }

  #sendJson(obj) {
    if (!this.isConnected()) return;
    try {
      this.ws.send(JSON.stringify(obj));
    } catch {}
  }

  #closeAllSockets() {
    for (const sock of this.sockets.values()) {
      try { sock.destroy(); } catch {}
    }
    this.sockets.clear();
  }
}

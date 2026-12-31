import { randomUUID, timingSafeEqual } from "node:crypto";
import { createServer, type IncomingMessage, type Server } from "node:http";
import type { Duplex } from "node:stream";
import { WebSocket, WebSocketServer } from "ws";

export type DeviceResult =
  | { ok: true; data: unknown }
  | { ok: false; error: string };

type PendingRequest = {
  resolve: (result: DeviceResult) => void;
  timeout: NodeJS.Timeout;
};

export type VoiceCommand = {
  id: string;
  text: string;
  capturedAt: number;
  receivedAt: number;
};

function safeTokenMatch(expected: string, received: string): boolean {
  const left = Buffer.from(expected);
  const right = Buffer.from(received);
  return left.length === right.length && timingSafeEqual(left, right);
}

/** The Android device initiates one authenticated socket to this MCP host. */
export class DeviceBridge {
  private socket: WebSocket | null = null;
  private readonly pending = new Map<string, PendingRequest>();
  private readonly httpServer = createServer((req, res) => {
    if (req.method === "GET" && req.url === "/health") {
      res.writeHead(200, { "content-type": "application/json" });
      res.end(JSON.stringify({
        ok: true,
        deviceConnected: this.isPaired(),
        ...this.getStatus(),
        product: "ZUNO Control AI"
      }));
      return;
    }
    res.writeHead(404);
    res.end("Not found");
  });
  private readonly wsServer = new WebSocketServer({ noServer: true });
  private readonly token: string;
  private readonly voiceCommands: VoiceCommand[] = [];
  private lastHeartbeatAt: number | null = null;
  private attachedServer: Server | null = null;

  private readonly upgradeHandler = (request: IncomingMessage, socket: Duplex, head: Buffer): void => {
    if (!this.authorizeUpgrade(request)) {
      socket.write("HTTP/1.1 401 Unauthorized\r\nConnection: close\r\n\r\n");
      socket.destroy();
      return;
    }
    if (this.isPaired()) {
      socket.write("HTTP/1.1 409 Conflict\r\nConnection: close\r\n\r\n");
      socket.destroy();
      return;
    }
    this.wsServer.handleUpgrade(request, socket, head, (ws) => {
      this.wsServer.emit("connection", ws, request);
    });
  };

  constructor(
    token: string,
    private readonly host = "0.0.0.0",
    private readonly port = 8787
  ) {
    if (token.length < 32) {
      throw new Error("MCP_BRIDGE_TOKEN must contain at least 32 characters.");
    }
    this.token = token;

    this.wsServer.on("connection", (socket) => {
      this.socket = socket;
      this.lastHeartbeatAt = Date.now();
      process.stderr.write("[ZUNO] Android device connected.\n");
      socket.on("message", (raw) => this.handleMessage(raw.toString()));
      socket.on("close", () => {
        if (this.socket === socket) {
          this.socket = null;
          this.lastHeartbeatAt = null;
        }
        this.failPending("DEVICE_DISCONNECTED");
        process.stderr.write("[ZUNO] Android device disconnected.\n");
      });
      socket.on("error", () => {
        if (this.socket === socket) {
          this.socket = null;
          this.lastHeartbeatAt = null;
        }
        this.failPending("DEVICE_SOCKET_ERROR");
      });
    });
  }

  private authorizeUpgrade(request: IncomingMessage): boolean {
    const url = new URL(request.url ?? "/", "http://localhost");
    if (url.pathname !== "/device") return false;
    const authorization = request.headers.authorization ?? "";
    const prefix = "Bearer ";
    if (!authorization.startsWith(prefix)) return false;
    return safeTokenMatch(this.token, authorization.slice(prefix.length));
  }

  /** Attach the authenticated Android WebSocket to an existing HTTP listener. */
  attachTo(server: Server): void {
    if (this.attachedServer === server) return;
    if (this.attachedServer) throw new Error("DEVICE_BRIDGE_ALREADY_ATTACHED");
    this.attachedServer = server;
    server.on("upgrade", this.upgradeHandler);
  }

  async start(): Promise<void> {
    if (!this.attachedServer) this.attachTo(this.httpServer);
    await new Promise<void>((resolve, reject) => {
      this.httpServer.once("error", reject);
      this.httpServer.listen(this.port, this.host, () => {
        this.httpServer.removeListener("error", reject);
        resolve();
      });
    });
    process.stderr.write("[ZUNO] Device bridge listening on " + this.host + ":" + this.port + "\n");
    process.stderr.write("[ZUNO] Android URL: ws://<HOST_LAN_IP>:" + this.port + "/device\n");
  }

  isPaired(): boolean {
    return this.socket?.readyState === WebSocket.OPEN;
  }

  getStatus(): {
    connected: boolean;
    responsive: boolean;
    lastHeartbeatAt: number | null;
    heartbeatAgeMs: number | null;
  } {
    const connected = this.isPaired();
    const heartbeatAgeMs = this.lastHeartbeatAt === null
      ? null
      : Math.max(0, Date.now() - this.lastHeartbeatAt);
    return {
      connected,
      responsive: connected && heartbeatAgeMs !== null && heartbeatAgeMs <= 45_000,
      lastHeartbeatAt: this.lastHeartbeatAt,
      heartbeatAgeMs
    };
  }

  /** Return each fresh, explicitly spoken command at most once. */
  consumeNextVoiceCommand(): Omit<VoiceCommand, "receivedAt"> | null {
    const freshAfter = Date.now() - 60_000;
    while (this.voiceCommands.length > 0) {
      const command = this.voiceCommands.shift()!;
      if (command.receivedAt >= freshAfter) {
        return {
          id: command.id,
          text: command.text,
          capturedAt: command.capturedAt
        };
      }
    }
    return null;
  }

  async request(action: string, args: Record<string, unknown>): Promise<DeviceResult> {
    const socket = this.socket;
    if (!socket || socket.readyState !== WebSocket.OPEN) {
      return { ok: false, error: "DEVICE_NOT_CONNECTED: connect the Android app first." };
    }
    const id = randomUUID();
    return new Promise<DeviceResult>((resolve) => {
      const timeout = setTimeout(() => {
        this.pending.delete(id);
        resolve({ ok: false, error: "DEVICE_REQUEST_TIMEOUT" });
      }, 15_000);
      this.pending.set(id, { resolve, timeout });
      try {
        socket.send(JSON.stringify({ type: "request", id, action, args }));
      } catch {
        clearTimeout(timeout);
        this.pending.delete(id);
        resolve({ ok: false, error: "DEVICE_SEND_FAILED" });
      }
    });
  }

  private handleMessage(raw: string): void {
    let message: { type?: string; id?: string; ok?: boolean; data?: unknown; error?: string };
    try {
      message = JSON.parse(raw);
    } catch {
      return;
    }
    if (message.type === "heartbeat") {
      if (this.socket) this.lastHeartbeatAt = Date.now();
      return;
    }
    if (message.type === "voice_command") {
      const text = typeof (message as { text?: unknown }).text === "string"
        ? (message as { text: string }).text.trim().slice(0, 500)
        : "";
      const capturedAt = Number((message as { captured_at?: unknown }).captured_at);
      if (text) {
        this.voiceCommands.push({
          id: randomUUID(),
          text,
          capturedAt: Number.isFinite(capturedAt) ? capturedAt : Date.now(),
          receivedAt: Date.now()
        });
        // Keep memory bounded even if an MCP client is not polling.
        while (this.voiceCommands.length > 10) this.voiceCommands.shift();
      }
      return;
    }
    if (message.type !== "response" || !message.id) return;
    const pending = this.pending.get(message.id);
    if (!pending) return;
    clearTimeout(pending.timeout);
    this.pending.delete(message.id);
    pending.resolve(message.ok
      ? { ok: true, data: message.data }
      : { ok: false, error: message.error ?? "DEVICE_ACTION_FAILED" });
  }

  private failPending(error: string): void {
    for (const [id, pending] of this.pending) {
      clearTimeout(pending.timeout);
      pending.resolve({ ok: false, error });
      this.pending.delete(id);
    }
  }

  async stop(): Promise<void> {
    this.failPending("BRIDGE_STOPPED");
    this.socket?.close();
    if (this.attachedServer) {
      this.attachedServer.removeListener("upgrade", this.upgradeHandler);
      this.attachedServer = null;
    }
    if (this.httpServer.listening) {
      await new Promise<void>((resolve) => this.httpServer.close(() => resolve()));
    }
  }
}

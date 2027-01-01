import { randomUUID, timingSafeEqual } from "node:crypto";
import { LiveStreamSessions } from "./live-stream-sessions.js";
import { STREAM_VIEWER_HTML } from "./stream-viewer.js";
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

export type ScreenActivity = {
  id: string;
  packageName: string;
  eventType: number;
  contentChangeTypes: number;
  occurredAt: number;
  receivedAt: number;
};

type ScreenActivityWaiter = {
  sinceMs: number;
  resolve: (activity: ScreenActivity | null) => void;
  timeout: NodeJS.Timeout;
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
    if (req.method === "GET" && new URL(req.url ?? "/", "http://localhost").pathname === "/stream-viewer") {
      res.writeHead(200, {
        "content-type": "text/html; charset=utf-8",
        "cache-control": "no-store, max-age=0",
        "referrer-policy": "no-referrer",
        "x-content-type-options": "nosniff",
        "content-security-policy": "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; connect-src 'self' wss: ws:; media-src 'self' blob:; base-uri 'none'; frame-ancestors 'none'"
      });
      res.end(STREAM_VIEWER_HTML);
      return;
    }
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
  private readonly viewerServer = new WebSocketServer({ noServer: true });
  private readonly liveStreams = new LiveStreamSessions(60_000, 1);
  private readonly liveStreamExpiryTimers = new Map<string, NodeJS.Timeout>();
  private readonly token: string;
  private readonly voiceCommands: VoiceCommand[] = [];
  private readonly screenActivities: ScreenActivity[] = [];
  private readonly screenActivityWaiters = new Set<ScreenActivityWaiter>();
  private lastHeartbeatAt: number | null = null;
  private attachedServer: Server | null = null;

  private readonly upgradeHandler = (request: IncomingMessage, socket: Duplex, head: Buffer): void => {
    const url = new URL(request.url ?? "/", "http://localhost");
    if (url.pathname === "/stream") {
      const sessionId = url.searchParams.get("session_id") ?? "";
      const token = url.searchParams.get("token") ?? "";
      if (!sessionId || !token || !this.liveStreams.hasSession(sessionId)) {
        socket.write("HTTP/1.1 401 Unauthorized\\r\\nConnection: close\\r\\n\\r\\n");
        socket.destroy();
        return;
      }
      this.viewerServer.handleUpgrade(request, socket, head, (viewer) => {
        if (!this.liveStreams.attachViewer(sessionId, token, viewer)) {
          viewer.close(1008, "Invalid or already-used stream token");
          return;
        }
        this.scheduleLiveStreamExpiry(sessionId, 30 * 60_000);
        this.viewerServer.emit("connection", viewer, request, sessionId);
      });
      return;
    }
    if (!this.authorizeUpgrade(request)) {
      socket.write("HTTP/1.1 401 Unauthorized\\r\\nConnection: close\\r\\n\\r\\n");
      socket.destroy();
      return;
    }
    if (this.isPaired()) {
      socket.write("HTTP/1.1 409 Conflict\\r\\nConnection: close\\r\\n\\r\\n");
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

    this.viewerServer.on("connection", (viewer, request) => {
      const sessionId = new URL(request.url ?? "/", "http://localhost").searchParams.get("session_id") ?? "";
      viewer.on("message", (raw) => {
        if (viewer.readyState !== WebSocket.OPEN || !this.isPaired()) return;
        if (Buffer.byteLength(raw.toString(), "utf8") > 64 * 1024) {
          viewer.close(1009, "Signal message too large");
          return;
        }
        let message: { type?: unknown; payload?: unknown };
        try { message = JSON.parse(raw.toString()); } catch { return; }
        if (message.type !== "signal" || !message.payload || typeof message.payload !== "object") return;
        const encoded = JSON.stringify(message.payload);
        if (Buffer.byteLength(encoded, "utf8") > 48 * 1024) return;
        try {
          this.socket?.send(JSON.stringify({
            type: "stream_signal",
            session_id: sessionId,
            payload: message.payload
          }));
        } catch {
          viewer.close(1011, "Device signaling connection lost");
        }
      });
      const stopViewerSession = () => {
        this.liveStreams.detachViewer(sessionId, viewer);
        this.closeLiveStreamSession(sessionId);
      };
      viewer.on("close", stopViewerSession);
      viewer.on("error", stopViewerSession);
    });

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
        this.closeAllLiveStreamSessions();
        process.stderr.write("[ZUNO] Android device disconnected.\n");
      });
      socket.on("error", () => {
        if (this.socket === socket) {
          this.socket = null;
          this.lastHeartbeatAt = null;
        }
        this.failPending("DEVICE_SOCKET_ERROR");
        this.liveStreams.closeAll();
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

  /** Create a one-viewer, short-lived signaling slot and request an Android consented WebRTC publisher. */
  createLiveStreamSession(): { sessionId: string; viewerPath: string; expiresAt: number } {
    if (!this.isPaired()) throw new Error("DEVICE_NOT_CONNECTED");
    const session = this.liveStreams.create();
    const viewerPath = "/stream-viewer?session_id=" + encodeURIComponent(session.sessionId) +
      "&token=" + encodeURIComponent(session.viewerToken);
    const socket = this.socket;
    if (!socket || socket.readyState !== WebSocket.OPEN) {
      this.liveStreams.close(session.sessionId);
      throw new Error("DEVICE_NOT_CONNECTED");
    }
    try {
      socket.send(JSON.stringify({
        type: "stream_start",
        session_id: session.sessionId
      }));
    } catch {
      this.liveStreams.close(session.sessionId);
      throw new Error("DEVICE_SEND_FAILED");
    }
    this.scheduleLiveStreamExpiry(session.sessionId, 60_000);
    return { sessionId: session.sessionId, viewerPath, expiresAt: session.expiresAt };
  }

  closeLiveStreamSession(sessionId: string): void {
    const timer = this.liveStreamExpiryTimers.get(sessionId);
    if (timer) clearTimeout(timer);
    this.liveStreamExpiryTimers.delete(sessionId);
    const socket = this.socket;
    if (socket?.readyState === WebSocket.OPEN) {
      try { socket.send(JSON.stringify({ type: "stream_stop", session_id: sessionId })); } catch { /* socket is closing */ }
    }
    this.liveStreams.close(sessionId);
  }

  private scheduleLiveStreamExpiry(sessionId: string, delayMs: number): void {
    const existing = this.liveStreamExpiryTimers.get(sessionId);
    if (existing) clearTimeout(existing);
    const timer = setTimeout(() => this.closeLiveStreamSession(sessionId), delayMs);
    timer.unref();
    this.liveStreamExpiryTimers.set(sessionId, timer);
  }

  private closeAllLiveStreamSessions(): void {
    for (const timer of this.liveStreamExpiryTimers.values()) clearTimeout(timer);
    this.liveStreamExpiryTimers.clear();
    this.liveStreams.closeAll();
  }

  getLiveStreamSessionCount(): number {
    return this.liveStreams.size;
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

  /** Return recent screen-change metadata without exposing visible text or screenshots. */
  getRecentScreenActivity(sinceMs = 0, limit = 10): ScreenActivity[] {
    return this.screenActivities
      .filter((activity) => activity.occurredAt > sinceMs)
      .slice(-Math.min(20, Math.max(1, limit)));
  }

  /** Wait for the next accessibility screen-change event after the supplied timestamp. */
  waitForScreenChange(sinceMs: number, timeoutMs: number): Promise<ScreenActivity | null> {
    const latest = [...this.screenActivities].reverse().find((activity) => activity.occurredAt > sinceMs);
    if (latest) return Promise.resolve(latest);

    return new Promise((resolve) => {
      let waiter: ScreenActivityWaiter;
      const timeout = setTimeout(() => {
        this.screenActivityWaiters.delete(waiter);
        resolve(null);
      }, Math.min(10_000, Math.max(250, timeoutMs)));
      waiter = { sinceMs, resolve, timeout };
      this.screenActivityWaiters.add(waiter);
    });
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
    if (message.type === "stream_signal") {
      const signal = message as { session_id?: unknown; payload?: unknown };
      const sessionId = typeof signal.session_id === "string" ? signal.session_id : "";
      if (!sessionId || !signal.payload || typeof signal.payload !== "object") return;
      this.liveStreams.relayToViewer(sessionId, { type: "signal", payload: signal.payload });
      return;
    }
    if (message.type === "stream_status") {
      const statusMessage = message as { session_id?: unknown; status?: unknown };
      const sessionId = typeof statusMessage.session_id === "string" ? statusMessage.session_id : "";
      const status = typeof statusMessage.status === "string" ? statusMessage.status : "";
      if (sessionId && status) {
        this.liveStreams.relayToViewer(sessionId, { type: "signal", payload: { type: "status", status } });
        if ([
          "closed",
          "permission_denied",
          "permission_missing",
          "permission_prompt_unavailable",
          "cancelled",
          "session_not_active"
        ].includes(status)) {
          this.closeLiveStreamSession(sessionId);
        }
      }
      return;
    }
    if (message.type === "stream_closed") {
      const sessionId = typeof (message as { session_id?: unknown }).session_id === "string"
        ? (message as { session_id: string }).session_id : "";
      if (sessionId) this.closeLiveStreamSession(sessionId);
      return;
    }
    if (message.type === "heartbeat") {
      if (this.socket) this.lastHeartbeatAt = Date.now();
      return;
    }
    if (message.type === "screen_activity") {
      const activityMessage = message as {
        package_name?: unknown;
        event_type?: unknown;
        content_change_types?: unknown;
        occurred_at?: unknown;
      };
      const packageName = typeof activityMessage.package_name === "string"
        ? activityMessage.package_name.trim().slice(0, 160)
        : "";
      const eventType = Number(activityMessage.event_type);
      const occurredAt = Number(activityMessage.occurred_at);
      const contentChangeTypes = Number(activityMessage.content_change_types ?? 0);
      if (
        packageName &&
        Number.isInteger(eventType) &&
        Number.isFinite(occurredAt) &&
        Math.abs(Date.now() - occurredAt) <= 60_000
      ) {
        const activity: ScreenActivity = {
          id: randomUUID(),
          packageName,
          eventType,
          contentChangeTypes: Number.isInteger(contentChangeTypes) ? contentChangeTypes : 0,
          occurredAt,
          receivedAt: Date.now()
        };
        this.screenActivities.push(activity);
        while (this.screenActivities.length > 50) this.screenActivities.shift();

        for (const waiter of this.screenActivityWaiters) {
          if (activity.occurredAt > waiter.sinceMs) {
            clearTimeout(waiter.timeout);
            this.screenActivityWaiters.delete(waiter);
            waiter.resolve(activity);
          }
        }
      }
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
    this.liveStreams.closeAll();
    for (const waiter of this.screenActivityWaiters) {
      clearTimeout(waiter.timeout);
      waiter.resolve(null);
      this.screenActivityWaiters.delete(waiter);
    }
    this.socket?.close();
    if (this.attachedServer) {
      this.attachedServer.removeListener("upgrade", this.upgradeHandler);
      this.attachedServer = null;
    }
    this.viewerServer.close();
    this.wsServer.close();
    if (this.httpServer.listening) {
      await new Promise<void>((resolve) => this.httpServer.close(() => resolve()));
    }
  }
}

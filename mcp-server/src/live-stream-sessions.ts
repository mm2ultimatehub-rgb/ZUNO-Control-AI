import { createHash, randomBytes, randomUUID, timingSafeEqual } from "node:crypto";
import type { WebSocket } from "ws";

export type LiveStreamSession = {
  id: string;
  tokenHash: Buffer;
  createdAt: number;
  expiresAt: number;
  viewer: WebSocket | null;
  viewerClaimed: boolean;
  pendingSignals: string[];
};

export type NewLiveStreamSession = {
  sessionId: string;
  viewerToken: string;
  expiresAt: number;
};

/**
 * Short-lived, single-viewer signaling sessions. The viewer token is returned
 * once and only its SHA-256 digest is retained. This registry never stores SDP
 * or ICE candidates; those are relayed directly and bounded by the bridge.
 */
export class LiveStreamSessions {
  private readonly sessions = new Map<string, LiveStreamSession>();

  constructor(
    private readonly ttlMs = 60_000,
    private readonly maxSessions = 4,
    private readonly now: () => number = Date.now,
    private readonly activeTtlMs = 30 * 60_000
  ) {}

  create(): NewLiveStreamSession {
    this.prune();
    if (this.sessions.size >= this.maxSessions) {
      throw new Error("LIVE_STREAM_CAPACITY_REACHED");
    }
    const sessionId = randomUUID();
    const viewerToken = randomBytes(32).toString("base64url");
    const createdAt = this.now();
    const expiresAt = createdAt + this.ttlMs;
    this.sessions.set(sessionId, {
      id: sessionId,
      tokenHash: createHash("sha256").update(viewerToken).digest(),
      createdAt,
      expiresAt,
      viewer: null,
      viewerClaimed: false,
      pendingSignals: []
    });
    return { sessionId, viewerToken, expiresAt };
  }

  attachViewer(sessionId: string, token: string, viewer: WebSocket): boolean {
    this.prune();
    const session = this.sessions.get(sessionId);
    if (!session || session.viewerClaimed || token.length < 32) return false;
    const received = createHash("sha256").update(token).digest();
    if (received.length !== session.tokenHash.length || !timingSafeEqual(received, session.tokenHash)) {
      return false;
    }
    session.viewer = viewer;
    session.viewerClaimed = true;
    session.expiresAt = this.now() + this.activeTtlMs;
    for (const pending of session.pendingSignals.splice(0)) viewer.send(pending);
    return true;
  }

  detachViewer(sessionId: string, viewer: WebSocket): void {
    const session = this.sessions.get(sessionId);
    if (session?.viewer === viewer) session.viewer = null;
  }

  relayToViewer(sessionId: string, payload: unknown): boolean {
    this.prune();
    const session = this.sessions.get(sessionId);
    if (!session) return false;
    const message = JSON.stringify(payload);
    if (typeof message !== "string" || Buffer.byteLength(message, "utf8") > 64 * 1024) return false;
    const viewer = session.viewer;
    if (!viewer || viewer.readyState !== 1) {
      if (session.pendingSignals.length >= 64) session.pendingSignals.shift();
      session.pendingSignals.push(message);
      return true;
    }
    viewer.send(message);
    return true;
  }

  hasSession(sessionId: string): boolean {
    this.prune();
    return this.sessions.has(sessionId);
  }

  isViewerAttached(sessionId: string): boolean {
    this.prune();
    return this.sessions.get(sessionId)?.viewerClaimed === true;
  }

  close(sessionId: string): void {
    const session = this.sessions.get(sessionId);
    if (!session) return;
    if (session.viewer?.readyState === 1) {
      session.viewer.close(1000, "Live stream session ended");
    }
    this.sessions.delete(sessionId);
  }

  closeAll(): void {
    for (const id of this.sessions.keys()) this.close(id);
  }

  get size(): number {
    this.prune();
    return this.sessions.size;
  }

  private prune(): void {
    const now = this.now();
    for (const [id, session] of this.sessions) {
      if (session.expiresAt <= now || (session.viewer && session.viewer.readyState > 1)) {
        this.sessions.delete(id);
      }
    }
  }
}

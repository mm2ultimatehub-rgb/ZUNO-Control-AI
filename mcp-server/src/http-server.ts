import { randomUUID, timingSafeEqual } from "node:crypto";
import { createServer, type IncomingMessage, type ServerResponse } from "node:http";
import { handleOAuthRequest, isOAuthAccessToken } from "./oauth.js";
import { StreamableHTTPServerTransport } from "@modelcontextprotocol/sdk/server/streamableHttp.js";
import { isInitializeRequest } from "@modelcontextprotocol/sdk/types.js";
import { DeviceBridge } from "./device-bridge.js";
import { createZunoMcpServer } from "./server-factory.js";
import { STREAM_VIEWER_HTML } from "./stream-viewer.js";

type Session = {
  server: ReturnType<typeof createZunoMcpServer>;
  transport: StreamableHTTPServerTransport;
};

const deviceToken = process.env.MCP_BRIDGE_TOKEN ?? "";
const remoteTokens = [
  process.env.MCP_CLAUDE_TOKEN ?? "",
  process.env.MCP_HTTP_TOKEN ?? ""
].filter((value, index, values) => value.length >= 32 && values.indexOf(value) === index);

const publicHost = process.env.MCP_HTTP_HOST ?? "0.0.0.0";
const publicPort = Number(process.env.PORT ?? process.env.MCP_HTTP_PORT ?? "8788");
const allowedOrigins = new Set(
  (process.env.MCP_ALLOWED_ORIGINS ?? "https://claude.ai,https://chatgpt.com")
    .split(",")
    .map((value) => value.trim())
    .filter(Boolean)
);

if (deviceToken.length < 32) {
  throw new Error("MCP_BRIDGE_TOKEN must contain at least 32 characters.");
}
if (remoteTokens.length === 0) {
  throw new Error("Set MCP_CLAUDE_TOKEN or MCP_HTTP_TOKEN to a random value of at least 32 characters.");
}
if (remoteTokens.some((token) => token === deviceToken)) {
  throw new Error("The Android bridge token and remote MCP token must be different.");
}
if (!Number.isInteger(publicPort) || publicPort < 1024 || publicPort > 65535) {
  throw new Error("PORT / MCP_HTTP_PORT must be an integer from 1024 to 65535.");
}

const sessions = new Map<string, Session>();

async function authorized(req: IncomingMessage): Promise<boolean> {
  const value = req.headers.authorization ?? "";
  if (!value.startsWith("Bearer ")) return false;
  const bearer = value.slice(7);
  const actual = Buffer.from(bearer);
  const publicBase = (process.env.MCP_PUBLIC_BASE_URL ?? process.env.RENDER_EXTERNAL_URL ?? (process.env.RENDER_EXTERNAL_HOSTNAME ? "https://" + process.env.RENDER_EXTERNAL_HOSTNAME : "")).replace(/\/$/, "");
  if (publicBase && await isOAuthAccessToken(bearer, publicBase + "/mcp")) return true;
  // Compare every configured key with constant-time equality; do not reveal
  // which provider key was accepted.
  let matched = false;
  for (const token of remoteTokens) {
    const expected = Buffer.from(token);
    const sameLength = actual.length === expected.length;
    const candidate = sameLength && timingSafeEqual(actual, expected);
    matched = matched || candidate;
  }
  return matched;
}

function applyCors(req: IncomingMessage, res: ServerResponse): boolean {
  const origin = req.headers.origin;
  if (!origin) return true;
  if (!allowedOrigins.has(origin)) return false;

  res.setHeader("Access-Control-Allow-Origin", origin);
  res.setHeader("Vary", "Origin");
  res.setHeader("Access-Control-Allow-Methods", "GET, POST, DELETE, OPTIONS");
  res.setHeader(
    "Access-Control-Allow-Headers",
    "Authorization, Content-Type, MCP-Protocol-Version, MCP-Session-Id, Last-Event-ID"
  );
  res.setHeader("Access-Control-Expose-Headers", "MCP-Session-Id, MCP-Protocol-Version");
  return true;
}

function respond(res: ServerResponse, status: number, message: string): void {
  res.writeHead(status, { "content-type": "application/json" });
  res.end(JSON.stringify({ error: message }));
}

async function readJsonBody(req: IncomingMessage): Promise<unknown> {
  const chunks: Buffer[] = [];
  let size = 0;
  for await (const chunk of req) {
    const buffer = Buffer.isBuffer(chunk) ? chunk : Buffer.from(chunk);
    size += buffer.length;
    if (size > 1024 * 1024) throw new Error("REQUEST_BODY_TOO_LARGE");
    chunks.push(buffer);
  }
  if (size === 0) return undefined;
  return JSON.parse(Buffer.concat(chunks).toString("utf8")) as unknown;
}

function sessionIdFrom(req: IncomingMessage): string | undefined {
  const value = req.headers["mcp-session-id"];
  return Array.isArray(value) ? value[0] : value;
}

async function handleMcpRequest(req: IncomingMessage, res: ServerResponse, bridge: DeviceBridge): Promise<void> {
  if (!applyCors(req, res)) {
    respond(res, 403, "ORIGIN_NOT_ALLOWED: add this exact Origin to MCP_ALLOWED_ORIGINS.");
    return;
  }
  if (!await authorized(req)) {
    const publicBase = (process.env.MCP_PUBLIC_BASE_URL ?? process.env.RENDER_EXTERNAL_URL ?? (process.env.RENDER_EXTERNAL_HOSTNAME ? "https://" + process.env.RENDER_EXTERNAL_HOSTNAME : "")).replace(/\/$/, "");
    const metadataUrl = publicBase + "/.well-known/oauth-protected-resource/mcp";
    res.writeHead(401, { "www-authenticate": 'Bearer realm="ZUNO Control AI", resource_metadata="' + metadataUrl + '", scope="zuno:control"', "content-type": "application/json", "cache-control": "no-store" });
    res.end(JSON.stringify({ error: "UNAUTHORIZED" }));
    return;
  }

  const sessionId = sessionIdFrom(req);
  const session = sessionId ? sessions.get(sessionId) : undefined;

  if (req.method === "POST") {
    let body: unknown;
    try {
      body = await readJsonBody(req);
    } catch (error) {
      respond(res, 400, error instanceof Error ? error.message : "INVALID_JSON");
      return;
    }

    if (!session && !sessionId && body && isInitializeRequest(body)) {
      const server = createZunoMcpServer(bridge);
      let transport!: StreamableHTTPServerTransport;
      transport = new StreamableHTTPServerTransport({
        sessionIdGenerator: () => randomUUID(),
        onsessioninitialized: (newSessionId) => {
          sessions.set(newSessionId, { server, transport });
        }
      });
      transport.onclose = () => {
        const currentId = transport.sessionId;
        if (currentId) sessions.delete(currentId);
      };
      await server.connect(transport);
      await transport.handleRequest(req, res, body);
      return;
    }

    if (!session) {
      respond(res, 400, "MISSING_OR_UNKNOWN_SESSION");
      return;
    }
    await session.transport.handleRequest(req, res, body);
    return;
  }

  if (req.method === "GET" || req.method === "DELETE") {
    if (!session) {
      respond(res, 400, "MISSING_OR_UNKNOWN_SESSION");
      return;
    }
    await session.transport.handleRequest(req, res);
    return;
  }

  res.writeHead(405, { allow: "GET, POST, DELETE" });
  res.end();
}

const bridge = new DeviceBridge(deviceToken);
const httpServer = createServer(async (req, res) => {
  const path = new URL(req.url ?? "/", "http://localhost").pathname;

  try {
    if (await handleOAuthRequest(req, res, path)) return;
  } catch (error) {
    respond(res, 500, error instanceof Error ? error.message : "OAUTH_INTERNAL_ERROR");
    return;
  }

  if (req.method === "GET" && path === "/stream-viewer") {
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

  if (req.method === "GET" && path === "/health") {
    res.writeHead(200, { "content-type": "application/json", "cache-control": "no-store" });
    res.end(JSON.stringify({
      ok: true,
      product: "ZUNO Control AI",
      deviceConnected: bridge.isPaired(),
      mcpSessions: sessions.size,
      endpoint: "/mcp",
      deviceEndpoint: "/device"
    }));
    return;
  }

  if (path !== "/mcp") {
    respond(res, 404, "NOT_FOUND");
    return;
  }

  if (req.method === "OPTIONS") {
    if (!applyCors(req, res)) {
      respond(res, 403, "ORIGIN_NOT_ALLOWED: add this exact Origin to MCP_ALLOWED_ORIGINS.");
      return;
    }
    res.writeHead(204);
    res.end();
    return;
  }

  try {
    await handleMcpRequest(req, res, bridge);
  } catch (error) {
    if (!res.headersSent) {
      respond(res, 500, error instanceof Error ? error.message : "INTERNAL_ERROR");
    } else {
      res.destroy();
    }
  }
});

// Both transports share one public listener: WSS /device for Android and
// HTTPS Streamable HTTP /mcp for remote AI clients. Render supplies PORT.
bridge.attachTo(httpServer);

await new Promise<void>((resolve, reject) => {
  httpServer.once("error", reject);
  httpServer.listen(publicPort, publicHost, () => {
    httpServer.removeListener("error", reject);
    resolve();
  });
});

const renderHostname = process.env.RENDER_EXTERNAL_HOSTNAME ?? "";
const externalUrl = process.env.RENDER_EXTERNAL_URL ?? process.env.PUBLIC_BASE_URL ?? (renderHostname ? "https://" + renderHostname : "");
if (externalUrl) {
  process.stderr.write("[ZUNO] Android device URL: " + externalUrl.replace(/^https:/, "wss:") + "/device\n");
  process.stderr.write("[ZUNO] Remote MCP URL: " + externalUrl + "/mcp\n");
} else {
  process.stderr.write("[ZUNO] Combined listener: " + publicHost + ":" + publicPort + "\n");
  process.stderr.write("[ZUNO] Local Android URL: ws://<HOST_LAN_IP>:" + publicPort + "/device\n");
  process.stderr.write("[ZUNO] Local MCP URL: http://<HOST_LAN_IP>:" + publicPort + "/mcp\n");
}

async function shutdown() {
  for (const session of sessions.values()) {
    await session.server.close();
  }
  sessions.clear();
  await bridge.stop();
  await new Promise<void>((resolve) => httpServer.close(() => resolve()));
  process.exit(0);
}

process.on("SIGINT", shutdown);
process.on("SIGTERM", shutdown);

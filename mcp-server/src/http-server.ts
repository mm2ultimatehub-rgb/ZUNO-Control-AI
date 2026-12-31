import { randomUUID, timingSafeEqual } from "node:crypto";
import { createServer, type IncomingMessage, type ServerResponse } from "node:http";
import { StreamableHTTPServerTransport } from "@modelcontextprotocol/sdk/server/streamableHttp.js";
import { isInitializeRequest } from "@modelcontextprotocol/sdk/types.js";
import { DeviceBridge } from "./device-bridge.js";
import { createZunoMcpServer } from "./server-factory.js";

type Session = {
  server: ReturnType<typeof createZunoMcpServer>;
  transport: StreamableHTTPServerTransport;
};

const deviceToken = process.env.MCP_BRIDGE_TOKEN ?? "";
const httpToken = process.env.MCP_HTTP_TOKEN ?? "";
const bridgePort = Number(process.env.MCP_BRIDGE_PORT ?? "8787");
const bridgeHost = process.env.MCP_BRIDGE_HOST ?? "0.0.0.0";
const httpPort = Number(process.env.MCP_HTTP_PORT ?? "8788");
const httpHost = process.env.MCP_HTTP_HOST ?? "127.0.0.1";
const allowedPackages = new Set(
  (process.env.ZUNO_ALLOWED_PACKAGES ?? "")
    .split(",")
    .map((value) => value.trim())
    .filter(Boolean)
);
const allowedOrigins = new Set(
  (process.env.MCP_ALLOWED_ORIGINS ?? "")
    .split(",")
    .map((value) => value.trim())
    .filter(Boolean)
);

if (httpToken.length < 32) {
  throw new Error("MCP_HTTP_TOKEN must contain at least 32 characters.");
}
if (httpToken === deviceToken) {
  throw new Error("MCP_HTTP_TOKEN must be different from MCP_BRIDGE_TOKEN.");
}
if (!Number.isInteger(httpPort) || httpPort < 1024 || httpPort > 65535) {
  throw new Error("MCP_HTTP_PORT must be an integer from 1024 to 65535.");
}
if (httpPort === bridgePort) {
  throw new Error("MCP_HTTP_PORT and MCP_BRIDGE_PORT must be different.");
}

const bridge = new DeviceBridge(deviceToken, bridgeHost, bridgePort);
await bridge.start();

const sessions = new Map<string, Session>();

function authorized(req: IncomingMessage): boolean {
  const value = req.headers.authorization ?? "";
  if (!value.startsWith("Bearer ")) return false;
  const actual = Buffer.from(value.slice(7));
  const expected = Buffer.from(httpToken);
  return actual.length === expected.length && timingSafeEqual(actual, expected);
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

async function handleMcpRequest(req: IncomingMessage, res: ServerResponse): Promise<void> {
  if (!applyCors(req, res)) {
    respond(res, 403, "ORIGIN_NOT_ALLOWED: add this exact Origin to MCP_ALLOWED_ORIGINS.");
    return;
  }
  if (!authorized(req)) {
    res.writeHead(401, { "www-authenticate": "Bearer", "content-type": "application/json" });
    res.end(JSON.stringify({ error: "UNAUTHORIZED" }));
    return;
  }

  const sessionId = sessionIdFrom(req);
  let session = sessionId ? sessions.get(sessionId) : undefined;

  if (req.method === "POST") {
    let body: unknown;
    try {
      body = await readJsonBody(req);
    } catch (error) {
      respond(res, 400, error instanceof Error ? error.message : "INVALID_JSON");
      return;
    }

    if (!session && !sessionId && body && isInitializeRequest(body)) {
      const server = createZunoMcpServer(bridge, allowedPackages);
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

const httpServer = createServer(async (req, res) => {
  const path = new URL(req.url ?? "/", "http://localhost").pathname;
  if (req.method === "GET" && path === "/health") {
    res.writeHead(200, { "content-type": "application/json" });
    res.end(JSON.stringify({
      ok: true,
      deviceConnected: bridge.isPaired(),
      mcpSessions: sessions.size,
      endpoint: "/mcp"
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
    await handleMcpRequest(req, res);
  } catch (error) {
    if (!res.headersSent) {
      respond(res, 500, error instanceof Error ? error.message : "INTERNAL_ERROR");
    } else {
      res.destroy();
    }
  }
});

await new Promise<void>((resolve, reject) => {
  httpServer.once("error", reject);
  httpServer.listen(httpPort, httpHost, () => {
    httpServer.removeListener("error", reject);
    resolve();
  });
});
process.stderr.write("[ZUNO] Remote MCP endpoint: http://" + httpHost + ":" + httpPort + "/mcp\n");
process.stderr.write("[ZUNO] Put this endpoint behind HTTPS before connecting remote clients.\n");

async function shutdown() {
  for (const session of sessions.values()) {
    await session.server.close();
  }
  sessions.clear();
  await new Promise<void>((resolve) => httpServer.close(() => resolve()));
  await bridge.stop();
  process.exit(0);
}
process.on("SIGINT", shutdown);
process.on("SIGTERM", shutdown);

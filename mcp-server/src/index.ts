import { StdioServerTransport } from "@modelcontextprotocol/sdk/server/stdio.js";
import { DeviceBridge } from "./device-bridge.js";
import { createZunoMcpServer } from "./server-factory.js";

const token = process.env.MCP_BRIDGE_TOKEN ?? "";
const port = Number(process.env.MCP_BRIDGE_PORT ?? "8787");
const host = process.env.MCP_BRIDGE_HOST ?? "0.0.0.0";
const allowedPackages = new Set(
  (process.env.ZUNO_ALLOWED_PACKAGES ?? "")
    .split(",")
    .map((value) => value.trim())
    .filter(Boolean)
);

if (!Number.isInteger(port) || port < 1024 || port > 65535) {
  throw new Error("MCP_BRIDGE_PORT must be an integer from 1024 to 65535.");
}
if (allowedPackages.size === 0) {
  process.stderr.write("[ZUNO] Warning: ZUNO_ALLOWED_PACKAGES is empty; open_app is disabled.\n");
}

const bridge = new DeviceBridge(token, host, port);
await bridge.start();

const server = createZunoMcpServer(bridge, allowedPackages);
await server.connect(new StdioServerTransport());

async function shutdown() {
  await server.close();
  await bridge.stop();
  process.exit(0);
}

process.on("SIGINT", shutdown);
process.on("SIGTERM", shutdown);

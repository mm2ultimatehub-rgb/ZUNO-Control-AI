import { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import { StdioServerTransport } from "@modelcontextprotocol/sdk/server/stdio.js";
import { z } from "zod";
import { DeviceBridge } from "./device-bridge.js";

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

const server = new McpServer({ name: "zuno-control-ai", version: "0.2.0" });

function registerTool(
  name: string,
  description: string,
  schema: Record<string, z.ZodTypeAny>,
  validate?: (args: Record<string, unknown>) => string | null
) {
  server.tool(name, description, schema, async (rawArgs) => {
    const args = rawArgs as Record<string, unknown>;
    const validationError = validate?.(args);
    if (validationError) {
      return { isError: true, content: [{ type: "text", text: validationError }] };
    }
    const result = await bridge.request(name, args);
    return result.ok
      ? { content: [{ type: "text", text: JSON.stringify(result.data) }] }
      : { isError: true, content: [{ type: "text", text: result.error }] };
  });
}

registerTool(
  "screen_read",
  "Request a screenshot only after an Android MediaProjection session is implemented and explicitly approved. Current builds do not provide screenshot frames.",
  {}
);
registerTool(
  "get_ui_tree",
  "Read a fresh accessibility tree from the active Android window. Password values and editable field contents are omitted.",
  {}
);
registerTool(
  "tap",
  "Activate a clickable visible UI element using a node ID from the latest get_ui_tree result.",
  { node_id: z.string().min(1).max(200) }
);
registerTool(
  "swipe",
  "Swipe using normalized screen coordinates between 0 and 1.",
  {
    start_x: z.number().min(0).max(1),
    start_y: z.number().min(0).max(1),
    end_x: z.number().min(0).max(1),
    end_y: z.number().min(0).max(1),
    duration_ms: z.number().int().min(100).max(2000).default(350)
  }
);
registerTool(
  "type_text",
  "Type ordinary, non-sensitive text into the focused non-password field. Never send passwords, one-time codes, or credentials.",
  { text: z.string().min(1).max(2000) }
);
registerTool("press_back", "Invoke Android Back in the active app.", {});
registerTool(
  "open_app",
  "Launch an installed Android app only when its package name appears in the host-side ZUNO_ALLOWED_PACKAGES allowlist.",
  { package_name: z.string().regex(/^[a-zA-Z0-9_]+(\.[a-zA-Z0-9_]+)+$/) },
  (args) => allowedPackages.has(String(args.package_name))
    ? null
    : "APP_NOT_ALLOWLISTED: add this exact package to ZUNO_ALLOWED_PACKAGES and restart the MCP host."
);
registerTool(
  "wait_for_screen",
  "Wait briefly for the current Android UI to settle, then return an updated accessibility tree.",
  { timeout_ms: z.number().int().min(500).max(5000).default(1000) }
);

const transport = new StdioServerTransport();
await server.connect(transport);

process.on("SIGINT", async () => {
  await bridge.stop();
  process.exit(0);
});
process.on("SIGTERM", async () => {
  await bridge.stop();
  process.exit(0);
});

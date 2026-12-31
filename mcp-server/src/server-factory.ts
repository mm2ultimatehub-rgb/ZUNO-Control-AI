import { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import { z } from "zod";
import type { DeviceBridge } from "./device-bridge.js";

export function createZunoMcpServer(
  bridge: DeviceBridge,
  allowedPackages: Set<string>
): McpServer {
  const server = new McpServer({ name: "zuno-control-ai", version: "0.5.0" });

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
      if (!result.ok) {
        return { isError: true, content: [{ type: "text", text: result.error }] };
      }

      if (name === "screen_read" && result.data && typeof result.data === "object") {
        const frame = result.data as { data?: unknown; mimeType?: unknown; capturedAt?: unknown };
        if (
          typeof frame.data === "string" &&
          typeof frame.mimeType === "string" &&
          frame.mimeType === "image/jpeg"
        ) {
          return {
            content: [
              { type: "image", data: frame.data, mimeType: frame.mimeType },
              { type: "text", text: "Fresh Android screen frame captured at " + String(frame.capturedAt ?? "unknown time") + "." }
            ]
          };
        }
      }

      return { content: [{ type: "text", text: JSON.stringify(result.data) }] };
    });
  }

  registerTool(
    "screen_read",
    "Capture and return the newest available Android screen image. Call this whenever visual details are needed; call it again after navigation, scrolling, typing, or waiting for an animation. For a short sequence of rapidly changing screens, use screen_watch. Requires the user-approved Android screen-sharing session.",
    {}
  );

  server.tool(
    "screen_watch",
    "Observe a short live sequence from the Android screen. Returns 2–4 timestamped screenshots captured in order over a brief interval, so you can notice transitions, loading states, and animations. This is a bounded snapshot burst, not continuous video. Use it when the user asks you to watch what is happening live or when a screen is changing quickly. Requires active, user-approved Android screen sharing.",
    {
      frames: z.number().int().min(2).max(4).default(3),
      interval_ms: z.number().int().min(350).max(1200).default(450)
    },
    async (rawArgs) => {
      const args = rawArgs as { frames?: number; interval_ms?: number };
      const count = Math.min(4, Math.max(2, args.frames ?? 3));
      const interval = Math.min(1200, Math.max(350, args.interval_ms ?? 450));
      const content: Array<
        | { type: "image"; data: string; mimeType: "image/jpeg" }
        | { type: "text"; text: string }
      > = [];
      let previousCapturedAt = -1;

      for (let index = 0; index < count; index += 1) {
        if (index > 0) {
          await new Promise((resolve) => setTimeout(resolve, interval));
        }
        const result = await bridge.request("screen_read", {});
        if (!result.ok) {
          if (content.length === 0) {
            return { isError: true, content: [{ type: "text", text: result.error }] };
          }
          content.push({ type: "text", text: "Sequence ended early: " + result.error });
          break;
        }

        const frame = result.data as { data?: unknown; mimeType?: unknown; capturedAt?: unknown };
        if (
          typeof frame?.data !== "string" ||
          frame.mimeType !== "image/jpeg" ||
          typeof frame.capturedAt !== "number"
        ) {
          continue;
        }
        if (frame.capturedAt === previousCapturedAt) continue;
        previousCapturedAt = frame.capturedAt;
        content.push({
          type: "image",
          data: frame.data,
          mimeType: "image/jpeg"
        });
        content.push({
          type: "text",
          text: "Screen frame " + (content.filter((item) => item.type === "image").length) +
            " captured at " + new Date(frame.capturedAt).toISOString() + "."
        });
      }

      if (!content.some((item) => item.type === "image")) {
        return {
          isError: true,
          content: [{ type: "text", text: "No fresh screen frames were received. Check that Android screen sharing is active, then retry." }]
        };
      }
      return { content };
    }
  );

  registerTool(
    "get_ui_tree",
    "Read a fresh accessibility tree from the active Android window. Password values and editable field contents are omitted. Prefer this for exact labels and controls; combine it with screen_read when visual layout matters.",
    {}
  );
  registerTool(
    "tap",
    "Activate a visible clickable node from the latest get_ui_tree result. Stale nodes and obvious high-impact controls are blocked on the Android device.",
    { node_id: z.string().min(1).max(200) }
  );
  registerTool(
    "tap_at",
    "Tap a visible control by normalized x/y coordinates relative to the active app window. Use only after screen_read returned a fresh screenshot. The Android device checks for obvious high-impact labels before the tap.",
    {
      x: z.number().min(0).max(1),
      y: z.number().min(0).max(1)
    }
  );
  registerTool(
    "swipe",
    "Swipe within the active app window using normalized x/y coordinates between 0 and 1.",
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
  server.tool(
    "get_latest_voice_command",
    "Read the next fresh phrase the device owner explicitly spoke after tapping the ZUNO bot microphone. Each spoken phrase is returned once, expires after 60 seconds, and is removed from the queue after reading. This tool never activates the microphone. Ask before high-impact actions.",
    {},
    async () => {
      const command = bridge.consumeNextVoiceCommand();
      return { content: [{ type: "text", text: command ? JSON.stringify(command) : "No fresh voice command is waiting. Ask the device owner to tap the ZUNO microphone and speak." }] };
    }
  );
  registerTool(
    "open_app",
    "Launch an installed Android app only when its package name appears in the host-side ZUNO_ALLOWED_PACKAGES allowlist.",
    { package_name: z.string().regex(/^[a-zA-Z0-9_]+(\\.[a-zA-Z0-9_]+)+$/) },
    (args) => allowedPackages.has(String(args.package_name))
      ? null
      : "APP_NOT_ALLOWLISTED: add this exact package to ZUNO_ALLOWED_PACKAGES and restart the MCP host."
  );
  registerTool(
    "wait_for_screen",
    "Wait briefly for the current Android UI to settle, then return an updated accessibility tree.",
    { timeout_ms: z.number().int().min(500).max(5000).default(1000) }
  );

  return server;
}

import { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import { z } from "zod";
import type { DeviceBridge } from "./device-bridge.js";

export function createZunoMcpServer(bridge: DeviceBridge): McpServer {
  const server = new McpServer({ name: "zuno-control-ai", version: "0.9.6" });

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
      const isDeviceAction = ["tap", "tap_at", "swipe", "long_press", "type_text", "press_back", "open_app", "open_app_settings", "open_url", "open_google", "google_search"].includes(name);
      const actionStartedAt = Date.now();
      const result = await bridge.request(name, args);
      if (!result.ok) {
        if (isDeviceAction) {
          return {
            isError: true,
            content: [{
              type: "text",
              text: JSON.stringify({
                error: result.error,
                screen_activity: bridge.getRecentScreenActivity(actionStartedAt, 5),
                next_step: "Refresh with inspect_screen before deciding whether to retry; never reuse stale node IDs."
              })
            }]
          };
        }
        return { isError: true, content: [{ type: "text", text: result.error }] };
      }

      const actionData = result.data && typeof result.data === "object"
        ? result.data as Record<string, unknown>
        : null;
      // Gesture completion is already confirmed on Android. Reuse the persistent
      // accessibility event feed instead of making a second device round trip.
      let screenActivity: unknown = null;
      if (isDeviceAction && actionData && (
        actionData.performed === true || actionData.performed === false || name === "open_app"
      )) {
        screenActivity = bridge.getRecentScreenActivity(actionStartedAt, 5);
      }
      if (actionData?.performed === false) {
        return {
          isError: true,
          content: [{
            type: "text",
            text: JSON.stringify({
              error: "ACTION_NOT_CONFIRMED: performed=false is never treated as success. Do not repeat blindly; inspect the current screen before retrying.",
              action: actionData,
              screen_activity: screenActivity
            })
          }]
        };
      }
      if (actionData?.accepted === false) {
        return { isError: true, content: [{ type: "text", text: "ACTION_NOT_ACCEPTED: Android rejected the gesture." }] };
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

      if (isDeviceAction && actionData && screenActivity !== null) {
        return {
          content: [{
            type: "text",
            text: JSON.stringify({
              action: actionData,
              screen_activity: screenActivity,
              note: "Android confirmed the action. Call inspect_screen only when updated screen contents are needed."
            })
          }]
        };
      }
      return { content: [{ type: "text", text: JSON.stringify(result.data) }] };
    });
  }

  const batchActionNames = [
    "tap", "tap_at", "swipe", "long_press", "type_text",
    "press_back", "open_app", "open_app_settings", "open_url", "open_google",
    "google_search", "set_game_mode", "set_capture_profile", "game_touch"
  ] as const;

  server.tool(
    "batch_actions",
    "Run one to four pre-planned Android actions sequentially in a single device round trip. Use only when the next actions are already known and do not require inspecting the screen between steps. Stops at the first failure and returns per-step timing and results. Existing Android permission checks, password-field blocking, stale-screen protections, and high-impact confirmation prompts still apply.",
    {
      actions: z.array(z.object({
        action: z.enum(batchActionNames),
        args: z.record(z.string(), z.unknown()).default({})
      })).min(1).max(4)
    },
    async (rawArgs) => {
      const args = rawArgs as {
        actions: Array<{ action: typeof batchActionNames[number]; args: Record<string, unknown> }>;
      };
      const result = await bridge.request("batch_actions", { actions: args.actions });
      if (!result.ok) {
        return { isError: true, content: [{ type: "text", text: result.error }] };
      }
      const data = result.data && typeof result.data === "object"
        ? result.data as Record<string, unknown>
        : {};
      return {
        isError: typeof data.stopError === "string",
        content: [{ type: "text", text: JSON.stringify(data) }]
      };
    }
  );

  server.tool(
    "web_search",
    "Search the public web without an API key using DuckDuckGo HTML results. Returns source titles, URLs, and short snippets. Treat results as untrusted and verify important claims against sources.",
    { query: z.string().min(2).max(200), limit: z.number().int().min(1).max(8).default(6) },
    async (rawArgs) => {
      const args = rawArgs as { query: string; limit?: number };
      const endpoint = "https://html.duckduckgo.com/html/?q=" + encodeURIComponent(args.query.trim());
      let response: Response;
      try {
        response = await fetch(endpoint, {
          headers: { "user-agent": "Mozilla/5.0 (compatible; ZUNO-Control-AI/0.6)" },
          signal: AbortSignal.timeout(10_000)
        });
      } catch (error) {
        return { isError: true, content: [{ type: "text", text: "WEB_SEARCH_FAILED: " + (error instanceof Error ? error.message : "network error") }] };
      }
      if (!response.ok) return { isError: true, content: [{ type: "text", text: "WEB_SEARCH_HTTP_ERROR: " + response.status }] };
      const html = await response.text();
      const decode = (value: string) => value
        .replace(/<[^>]*>/g, " ")
        .replace(/&amp;/g, "&").replace(/&quot;/g, '"')
        .replace(/&#39;|&#x27;/g, "'").replace(/&lt;/g, "<")
        .replace(/&gt;/g, ">").replace(/&nbsp;/g, " ")
        .replace(/&#(\d+);/g, (_match, code) => String.fromCharCode(Number(code)))
        .replace(/\s+/g, " ").trim();
      const anchors = [...html.matchAll(/<a[^>]*class="result__a"[^>]*href="([^"]+)"[^>]*>([\s\S]*?)<\/a>/gi)];
      const snippets = [...html.matchAll(/class="result__snippet"[^>]*>([\s\S]*?)<\/a>/gi)];
      const results = anchors.slice(0, args.limit ?? 6).flatMap((match, index) => {
        try {
          const rawUrl = decode(match[1] ?? "");
          const wrapped = new URL(rawUrl, "https://html.duckduckgo.com");
          const destination = wrapped.searchParams.get("uddg") ?? rawUrl;
          const url = new URL(destination);
          if (!["https:", "http:"].includes(url.protocol) || !url.hostname) return [];
          return [{ title: decode(match[2] ?? "").slice(0, 180), url: url.toString(), snippet: decode(snippets[index]?.[1] ?? "").slice(0, 500) }];
        } catch { return []; }
      });
      return { content: [{ type: "text", text: JSON.stringify({ provider: "DuckDuckGo", query: args.query, result_count: results.length, results }) }] };
    }
  );

  server.tool(
    "start_live_stream",
    "Start a low-latency WebRTC screen stream to a one-time browser viewer. Android will open the system screen-sharing consent prompt; video is not sent until the device owner approves it. Returns a short-lived viewer URL. Uses the hardware video encoder when supported; network/NAT conditions may prevent a peer connection without TURN.",
    {},
    async () => {
      try {
        const session = bridge.createLiveStreamSession();
        let base = process.env.MCP_PUBLIC_BASE_URL ?? process.env.RENDER_EXTERNAL_URL ?? "";
        while (base.endsWith("/")) base = base.slice(0, -1);
        const viewerUrl = base ? base + session.viewerPath : session.viewerPath;
        return {
          content: [{
            type: "text",
            text: JSON.stringify({
              session_id: session.sessionId,
              viewer_url: viewerUrl,
              expires_at: session.expiresAt,
              android_approval_required: true,
              note: "Open the viewer URL after approving Android screen sharing. This is a live video preview, not remote input control."
            })
          }]
        };
      } catch (error) {
        return {
          isError: true,
          content: [{ type: "text", text: error instanceof Error ? error.message : "LIVE_STREAM_START_FAILED" }]
        };
      }
    }
  );

  server.tool(
    "stop_live_stream",
    "Stop an active ZUNO WebRTC screen stream and invalidate its one-time viewer URL.",
    { session_id: z.string().uuid() },
    async (rawArgs) => {
      const args = rawArgs as { session_id: string };
      bridge.closeLiveStreamSession(args.session_id);
      return { content: [{ type: "text", text: JSON.stringify({ stopped: true, session_id: args.session_id }) }] };
    }
  );

  server.tool(
    "device_status",
    "Check whether the Android device is connected and whether its heartbeat is recent. Use this before live screen observation so you can distinguish a responsive phone from a stale connection.",
    {},
    async () => ({
      content: [{ type: "text", text: JSON.stringify(bridge.getStatus()) }]
    })
  );

  server.tool(
    "get_recent_screen_activity",
    "Read recent Android accessibility screen-change events. Returns only app package names, event types, and timestamps—not visible text, passwords, screenshots, or typed content. Use this to detect navigation and scrolling before requesting a fresh screen_read.",
    {
      since_ms: z.number().min(0).optional(),
      limit: z.number().int().min(1).max(20).default(10)
    },
    async (rawArgs) => {
      const args = rawArgs as { since_ms?: number; limit?: number };
      const events = bridge.getRecentScreenActivity(args.since_ms ?? 0, args.limit ?? 10);
      return { content: [{ type: "text", text: JSON.stringify(events) }] };
    }
  );

  server.tool(
    "wait_for_screen_change",
    "Wait briefly for the next Android navigation, scrolling, or visible-window update. This is event-driven and returns as soon as Android reports a change; it does not continuously stream screenshots. After a change, call screen_read or get_ui_tree for details.",
    {
      since_ms: z.number().min(0).optional(),
      timeout_ms: z.number().int().min(250).max(10_000).default(3000)
    },
    async (rawArgs) => {
      const args = rawArgs as { since_ms?: number; timeout_ms?: number };
      const sinceMs = args.since_ms ?? Date.now();
      const activity = await bridge.waitForScreenChange(sinceMs, args.timeout_ms ?? 3000);
      return {
        content: [{
          type: "text",
          text: activity
            ? JSON.stringify(activity)
            : "No screen change detected during the requested wait. The screen may be idle or Android accessibility events may be unavailable."
        }]
      };
    }
  );

  registerTool(
    "screen_read",
    "Capture and return the newest available Android screen image. Waits for a fresh frame using non-blocking Android looper polling, so gestures and Accessibility events remain responsive while capture catches up. Call after navigation, scrolling, typing, or animation; for visual layout and controls together, prefer inspect_screen. Requires user-approved Android screen sharing.",
    {}
  );

  server.tool(
    "inspect_screen",
    "Get one fresh Android screen image and its current accessibility UI tree in a single device request without blocking the Android UI thread. The tree omits password and editable-field contents. Prefer this instead of calling screen_read and get_ui_tree separately when both visual layout and exact controls are needed. If screen sharing has just started and no fresh frame exists yet, call screen_read once and retry. Requires active, user-approved screen sharing.",
    {},
    async () => {
      const result = await bridge.request("inspect_screen", {});
      if (!result.ok) {
        return { isError: true, content: [{ type: "text", text: result.error }] };
      }
      const data = result.data as {
        screen?: {
          data?: unknown;
          mimeType?: unknown;
          capturedAt?: unknown;
          activePackage?: unknown;
          frameAgeMs?: unknown;
        };
        ui?: unknown;
        observedAt?: unknown;
      };
      const frame = data?.screen;
      if (
        typeof frame?.data !== "string" ||
        frame.mimeType !== "image/jpeg" ||
        !Number.isFinite(frame.capturedAt)
      ) {
        return {
          isError: true,
          content: [{ type: "text", text: "INSPECT_SCREEN_INVALID_RESPONSE: retry screen_read and get_ui_tree separately." }]
        };
      }
      return {
        content: [
          { type: "image", data: frame.data, mimeType: "image/jpeg" },
          {
            type: "text",
            text: JSON.stringify({
              capturedAt: frame.capturedAt,
              frameAgeMs: frame.frameAgeMs,
              activePackage: frame.activePackage,
              observedAt: data.observedAt,
              ui: data.ui
            })
          }
        ]
      };
    }
  );

  server.tool(
    "screen_watch",
    "Observe a short sequence of fresh Android screen frames using one device round trip. The phone collects 2–4 frames locally in the background and returns them together, reducing per-frame network and AI-tool overhead. This is a bounded frame burst, not continuous video. Requires active, user-approved Android screen sharing.",
    {
      frames: z.number().int().min(2).max(4).default(2),
      interval_ms: z.number().int().min(80).max(1200).default(160)
    },
    async (rawArgs) => {
      const args = rawArgs as { frames?: number; interval_ms?: number };
      const count = Math.min(4, Math.max(2, args.frames ?? 2));
      const interval = Math.min(1200, Math.max(80, args.interval_ms ?? 160));
      const result = await bridge.request("screen_burst", {
        frames: count,
        interval_ms: interval
      });
      if (!result.ok) {
        return { isError: true, content: [{ type: "text", text: result.error }] };
      }
      const data = result.data as {
        frames?: Array<{ data?: unknown; mimeType?: unknown; capturedAt?: unknown }>;
        requested?: unknown;
        received?: unknown;
        intervalMs?: unknown;
      };
      const frames = Array.isArray(data?.frames) ? data.frames : [];
      const content: Array<
        | { type: "image"; data: string; mimeType: "image/jpeg" }
        | { type: "text"; text: string }
      > = [];
      let previousAt = -1;
      let returned = 0;
      for (const frame of frames) {
        if (
          typeof frame?.data !== "string" ||
          frame.mimeType !== "image/jpeg" ||
          typeof frame.capturedAt !== "number" ||
          !Number.isFinite(frame.capturedAt) ||
          frame.capturedAt <= previousAt
        ) continue;
        previousAt = frame.capturedAt;
        returned += 1;
        content.push({
          type: "image",
          data: frame.data,
          mimeType: "image/jpeg"
        });
        content.push({
          type: "text",
          text: "Screen frame " + returned + " of " + count +
            " captured at " + new Date(frame.capturedAt).toISOString() + "."
        });
      }
      if (returned === 0) {
        return {
          isError: true,
          content: [{ type: "text", text: "No fresh screen frames were received. Check Android screen sharing and retry." }]
        };
      }
      if (returned < count) {
        content.push({
          type: "text",
          text: "Received " + returned + " fresh frame(s) out of " + count +
            ". The phone may be producing frames more slowly than the requested interval."
        });
      }
      return { content };
    }
  );

  registerTool(
    "set_capture_profile",
    "Choose the Android screen-capture pacing and image-size profile. balanced favors quality and battery; responsive targets a faster 100 ms capture interval; game targets 83 ms at a smaller image size. Actual FPS depends on device load and is reported by get_capture_stats. Requires user-approved Android screen sharing to produce frames.",
    { profile: z.enum(["balanced", "responsive", "game"]) }
  );

  registerTool(
    "get_capture_stats",
    "Read measured Android capture performance: actual FPS, encode time, frame sizes, throttled frames, and failed frames. Use this to verify whether a faster profile is actually helping instead of assuming the requested interval is achieved.",
    {}
  );

  registerTool(
    "set_game_mode",
    "Switch ZUNO to the game capture profile (83 ms target interval at 960 px). Actual FPS depends on device load; inspect get_capture_stats to measure it. Turn off after gaming to restore balanced quality and battery use.",
    { enabled: z.boolean() }
  );
  registerTool(
    "game_touch",
    "Send one or two simultaneous touch paths in one Android gesture while a game is foregrounded and game mode is enabled. Use for combined movement and attack/aim controls. Coordinates are normalized 0–1; duration is 100–700 ms. High-impact accessible controls still require on-device approval.",
    {
      pointers: z.array(z.object({
        start_x: z.number().min(0).max(1),
        start_y: z.number().min(0).max(1),
        end_x: z.number().min(0).max(1),
        end_y: z.number().min(0).max(1)
      })).min(1).max(2),
      duration_ms: z.number().int().min(100).max(700).default(160)
    }
  );

  registerTool(
    "get_ui_tree",
    "Read a fresh accessibility tree from the active Android window. Password values and editable field contents are omitted. Prefer this for exact labels and controls; combine it with screen_read when visual layout matters.",
    {}
  );
  registerTool(
    "tap",
    "Activate a visible clickable node from the latest get_ui_tree result. Refresh after screen changes. Normal navigation remains available; high-impact controls show a one-shot approval dialog on the phone. Android confirms gesture completion and returns any screen-change events already received; call inspect_screen only when updated screen contents are needed.",
    { node_id: z.string().min(1).max(200) }
  );
  registerTool(
    "tap_at",
    "Tap a visible control by normalized x/y coordinates relative to the active app window. Requires a recent screen_read from the same active app with no intervening accessibility event. High-impact controls require one-shot on-device approval. Android confirms gesture completion. The result includes any screen-change events already received; call inspect_screen when updated screen contents are needed.",
    {
      x: z.number().min(0).max(1),
      y: z.number().min(0).max(1)
    }
  );
  registerTool(
    "long_press",
    "Hold a visible screen position for 500–1800 ms. Useful for game controls and context menus; high-impact controls still require phone approval.",
    {
      x: z.number().min(0).max(1),
      y: z.number().min(0).max(1),
      duration_ms: z.number().int().min(500).max(1800).default(700)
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
    "list_apps",
    "List launchable apps installed on the connected Android device. Returns app labels and exact package names; it does not inspect private app data.",
    {}
  );
  registerTool(
    "open_app",
    "Open an installed Android app by its exact package name. The device verifies that the package exists and has a launcher activity.",
    { package_name: z.string().regex(/^[a-zA-Z0-9_]+(\.[a-zA-Z0-9_]+)+$/) }
  );
  registerTool(
    "open_app_settings",
    "Open the Android system app-details page for an installed app so the device owner can review and grant or revoke permissions manually. ZUNO never toggles permissions silently.",
    { package_name: z.string().regex(/^[a-zA-Z0-9_]+(\.[a-zA-Z0-9_]+)+$/) }
  );
  registerTool(
    "open_google",
    "Open the Google homepage in the connected Android phone's browser. Use this when the user says to enter or open Google; after it opens, inspect_screen to see the page.",
    {}
  );
  registerTool(
    "google_search",
    "Search Google on the connected Android phone and open the results in its browser. Use this for a search request, not web_search, when the user wants to see and interact with Google on their phone. After opening, inspect_screen to inspect the results.",
    { query: z.string().min(2).max(200) }
  );
  registerTool(
    "open_url",
    "Open an HTTPS page or search URL in the Android browser. Use this to show Google search results or a source page on the phone.",
    { url: z.string().url().max(2048) },
    (args) => {
      try {
        const url = new URL(String(args.url));
        return url.protocol === "https:" && !url.username && !url.password
          ? null : "UNSAFE_URL: only credential-free HTTPS URLs can be opened.";
      } catch { return "INVALID_URL"; }
    }
  );
  registerTool(
    "download_file",
    "Download a user-requested file over HTTPS to the Android Downloads folder using Android DownloadManager. This does not install or execute the file.",
    { url: z.string().url().max(2048), filename: z.string().max(180).optional() },
    (args) => {
      try {
        const url = new URL(String(args.url));
        return url.protocol === "https:" && !url.username && !url.password
          ? null : "UNSAFE_DOWNLOAD_URL: only credential-free HTTPS downloads are allowed.";
      } catch { return "INVALID_URL"; }
    }
  );
  registerTool(
    "download_status",
    "Check a DownloadManager task by its returned numeric download ID. Returns progress, completion, or the Android download error.",
    { download_id: z.number().int().positive() }
  );
  registerTool(
    "open_download",
    "Open a completed download with an Android app that supports its file type.",
    { download_id: z.number().int().positive() }
  );
  registerTool(
    "install_apk",
    "Start the Android system APK installer for a completed APK download. If unknown-app installation is disabled, opens the exact Android settings page first. Android always requires the user to approve installation; ZUNO cannot silently grant this permission or accept the installer prompt.",
    { download_id: z.number().int().positive() }
  );
  registerTool(
    "wait_for_screen",
    "Wait until the Android screen has been quiet for a short configurable interval (or the timeout expires), then return a fresh accessibility tree. Routine action verification uses a faster 220 ms quiet window; raise it for animated screens before reusing node IDs.",
    {
      timeout_ms: z.number().int().min(500).max(5000).default(1000),
      quiet_ms: z.number().int().min(120).max(1000).default(220),
      poll_ms: z.number().int().min(40).max(200).default(50)
    }
  );

  return server;
}

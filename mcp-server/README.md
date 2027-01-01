# ZUNO Control AI — MCP host

Node.js 20 or newer is required.

## What connects to what

The host exposes both transports through **one listener**:

- Android app → WebSocket `/device`, authenticated with `MCP_BRIDGE_TOKEN`.
- Claude or another compatible remote MCP client → Streamable HTTP `/mcp`, authenticated with `MCP_CLAUDE_TOKEN` (or the legacy `MCP_HTTP_TOKEN`).
- Health check → `/health`.
- The Android client sends a small `heartbeat` JSON message every 15 seconds while paired so hosted free services receive inbound WebSocket activity.

The Android pairing secret and the AI-client secret must be different. Never paste the device token into Claude or ChatGPT.

## Device status and screen observation

- `device_status` reports whether the Android WebSocket is connected and whether its 15-second heartbeat is recent.
- `screen_read` returns the newest available screenshot from an Android screen-sharing session approved by the device owner. When the next frame is not ready, Android polls asynchronously for up to 400 ms (250 ms in game mode), keeping the main UI thread free.
- `inspect_screen` returns a fresh screenshot and the redacted accessibility tree in one device request, avoiding a separate round trip for each.
- `screen_watch` asks the phone to collect 2–4 unique, timestamped frames locally in the background (2 by default to minimize response size) and returns them in one device round trip. This removes repeated request/response overhead between individual frames. It remains a bounded frame burst, not a continuous video stream.
- `start_live_stream` creates a one-viewer, short-lived WebRTC session and asks Android to show the system screen-sharing consent prompt. After approval, the app publishes a hardware-encoded H.264 screen track to the returned browser viewer URL.
- `stop_live_stream` closes the peer session and invalidates the one-time viewer URL. The browser viewer is video-only; it does not bypass the existing Android Accessibility approval checks or provide remote input by itself.
- WebRTC currently uses STUN for initial connectivity. Some mobile networks and restrictive NATs require TURN; those networks may fail to connect until a TURN service is configured.

Start screen sharing on the Android device before calling any screen tool. Stop sharing when visual inspection is no longer needed.

## Research, apps, downloads, and gestures

- `web_search`: free public-web search (DuckDuckGo HTML; no paid API key required). Returns titles, URLs, and short snippets. Search results are untrusted input; verify important details against their source pages.
- `google_search`: opens Google results directly on the Android phone; use fresh screen capture and the UI tree to inspect results and open sources.
- `open_url`: open a credential-free HTTPS URL in the phone's browser. For Google, open `https://www.google.com/search?q=...`, then use `inspect_screen` to inspect the page.
- `list_apps` and `open_app`: enumerate launchable apps and open one by exact package name. The Android device verifies the installed package and launcher activity.
- `open_app_settings`: open an app's Android settings page so the owner can grant or revoke permissions manually.
- `download_file`: download an HTTPS file into Android's public Downloads folder through the system DownloadManager.
- `download_status`: inspect progress and completion using the returned download ID.
- `open_download`: open a completed file with an installed compatible app.
- `install_apk`: start the system installer for a completed APK. If Android's "Allow from this source" setting is off, ZUNO opens that settings page. The owner must enable it and later confirm installation in Android's installer. No silent install or permission bypass is possible.
- `tap`, `tap_at`, `swipe`, and `long_press`: perform screen gestures; Android completion is checked before a gesture is reported as performed.
- `batch_actions`: execute up to four pre-planned taps, swipes, text entries, Back actions, app launches, or searches using one phone round trip. It stops at the first error and preserves the individual actions’ validation and approval checks. Use it only when no screen inspection is needed between steps.

For a typical APK task: search for the official publisher page, inspect the source and version, download its direct HTTPS APK link, poll `download_status`, then call `install_apk` and let the owner review the Android installer. Avoid third-party mirrors when an official source exists.

Routine gesture calls return as soon as Android confirms completion and include any screen-change events already received, instead of waiting for a second device round trip. Call `inspect_screen` when you need the updated pixels and controls. Explicit `wait_for_screen` uses a configurable 220 ms quiet window and 50 ms polling. JPEG inspection profiles target 166 ms (balanced), 100 ms (responsive), or 83 ms (game); actual FPS is measured and device-dependent. The separate WebRTC path uses a 540p/15 fps starting profile and hardware H.264 when available.

Game mode: call `set_game_mode(enabled=true)` before play. It switches JPEG inspection to an 83 ms target interval, 960 px, and lower-quality frames to reduce transfer cost; `screen_watch` now batches multiple frames into one request so the AI does not pay a full network round trip for each frame; call `set_game_mode(enabled=false)` afterward to restore normal quality and battery use. `game_touch` sends one or two simultaneous touch paths in one Android gesture, useful for joystick movement plus aim/attack. It is still not 60 FPS remote play: AI reasoning and network round trips dominate reaction time, and anti-cheat or custom controls may limit reliability.

## Local development

PowerShell:

```powershell
cd mcp-server
npm install

$env:MCP_BRIDGE_TOKEN = "a-different-random-device-secret-at-least-32-chars"
$env:MCP_CLAUDE_TOKEN = "a-different-random-claude-secret-at-least-32-chars"
$env:MCP_HTTP_HOST = "0.0.0.0"
$env:MCP_HTTP_PORT = "8788"
$env:MCP_ALLOWED_ORIGINS = "https://claude.ai,https://chatgpt.com"
$env:ZUNO_ALLOWED_PACKAGES = "com.android.settings,com.frontrow.vlog,com.pinterest,com.zhiliaoapp.musically,com.ss.android.ugc.trill"

npm run dev:http
```

The Android app connects to:

```text
ws://<COMPUTER_LAN_IP>:8788/device
```

The local MCP endpoint is:

```text
http://127.0.0.1:8788/mcp
```

Use local HTTP only for trusted local development. A cloud AI service cannot reach a private LAN address. Claude Desktop can alternatively use the local stdio server via `npm run build` and `dist/index.js`.

## Public HTTPS deployment (Render)

The repository root contains `render.yaml`. Create a Render Blueprint from this repository and deploy the `zuno-control-ai-mcp` web service. The Blueprint generates separate random values for `MCP_BRIDGE_TOKEN` and `MCP_CLAUDE_TOKEN`; copy each from the service's Environment page into the matching place in ZUNO/Claude. Do not reuse either key.

After deployment, Render assigns a public URL such as `https://<service>.onrender.com`. Use:

| Destination | URL | Secret |
|---|---|---|
| ZUNO Android app | `wss://<service>.onrender.com/device` | `MCP_BRIDGE_TOKEN` |
| Claude custom connector | `https://<service>.onrender.com/mcp` | `MCP_CLAUDE_TOKEN` as API key / Bearer |

The service listens on Render's `PORT` and attaches the authenticated WebSocket upgrade to the same HTTP server. Do not expose a second bridge port.

The Android app sends a small WebSocket heartbeat every 15 seconds while paired. Render counts incoming WebSocket messages as activity, so this keeps a Free service awake while the phone remains connected. If the phone disconnects or Android stops the app, a Free service can spin down after 15 minutes and take about a minute to wake. Free services can also restart, and the workspace's 750 free instance-hours are shared. For always-on use, select an always-on plan only after reviewing its price in Render.

## Claude

For Claude Web, Desktop, Cowork, or mobile, use a remote custom connector:

1. Open Claude Settings → Connectors → Add custom connector.
2. Paste the public HTTPS `/mcp` URL.
3. Choose API key authentication.
4. Send the key as `Authorization: Bearer`.
5. Paste `MCP_CLAUDE_TOKEN` and add the connector.

Claude's remote connector connects from Anthropic's cloud, so the endpoint must be reachable on HTTPS port 443. A private IP or localhost URL will not work. Local stdio in Claude Desktop is a separate, optional developer setup.

## ChatGPT OAuth

The HTTP MCP host now exposes an OAuth authorization-code flow with PKCE S256, protected-resource metadata, authorization-server metadata, dynamic client registration, short-lived bearer access tokens, and rotating refresh tokens. ChatGPT should be configured to use **OAuth**, not "No authentication".

Before the first authorization, configure these Render environment variables:

- `MCP_OAUTH_USERNAME`: defaults to `zuno`.
- `MCP_OAUTH_PASSWORD`: required; set a unique password of at least 16 characters. Do not reuse either Android or Claude token.
- `MCP_PUBLIC_BASE_URL`: optional; normally inferred from Render's external URL. If set, use the exact public origin, for example `https://your-service.onrender.com`.

The browser authorization page asks for this username/password and explicit permission to control the paired Android device. The OAuth password is separate from `MCP_BRIDGE_TOKEN` and `MCP_CLAUDE_TOKEN`.

OAuth clients, authorization codes, access tokens, refresh tokens, and login-attempt counters are stored in a dedicated private PostgreSQL schema through a restricted RPC. The server requires these Render environment variables (already configured for the connected deployment): `SUPABASE_URL`, `SUPABASE_ANON_KEY`, and `MCP_OAUTH_STORE_SECRET`. The store secret is never committed to this repository. The private tables have RLS enabled and no direct client policies; the RPC validates the separate server-only secret before accessing state. Keep that secret private and rotate it if it is exposed.

ChatGPT custom MCP connections are web-only and depend on eligible Business or Enterprise/Edu workspace permissions. Personal-account visibility and plan access can vary; verify your account's access before expecting the connector to work. See OpenAI's current [connection guide](https://help.openai.com/en/articles/12584461-connecting-custom-mcp-servers-in-chatgpt).

Never select "No authentication" to bypass authorization for a device-control server.

## Configuration

- `MCP_BRIDGE_TOKEN`: required; at least 32 characters.
- `MCP_CLAUDE_TOKEN`: required for remote authenticated MCP; at least 32 characters.
- `MCP_HTTP_TOKEN`: optional legacy remote-token alias.
- `PORT`: public listener port supplied by Render; overrides `MCP_HTTP_PORT`.
- `MCP_HTTP_HOST`: defaults to `0.0.0.0`.
- `MCP_HTTP_PORT`: local fallback port; defaults to `8788`.
- `MCP_ALLOWED_ORIGINS`: exact comma-separated Origin allowlist for browser clients.

Never commit tokens. Rotate a key immediately if it is exposed. Screen capture requires the device owner to start Android MediaProjection and approve the system prompt; microphone use is tap-to-talk only.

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
- `screen_read` returns the newest available screenshot from an Android screen-sharing session approved by the device owner.
- `screen_watch` returns a bounded burst of 2–4 unique, timestamped screenshots. It retries briefly for a new frame and reports partial results when capture pauses. It is not a continuous video stream.

Start screen sharing on the Android device before calling either screenshot tool. Stop sharing when visual inspection is no longer needed.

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
- `ZUNO_ALLOWED_PACKAGES`: comma-separated allowlist for `open_app`. The default deployment allowlist includes VN (`com.frontrow.vlog`), Pinterest (`com.pinterest`), and TikTok package variants (`com.zhiliaoapp.musically`, `com.ss.android.ugc.trill`). The Android app also checks that the exact package is installed and has a launcher activity before opening it.

Never commit tokens. Rotate a key immediately if it is exposed. Screen capture requires the device owner to start Android MediaProjection and approve the system prompt; microphone use is tap-to-talk only.

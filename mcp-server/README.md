# ZUNO Control AI — MCP host

Node.js 20 or newer is required.

## What connects to what

The host exposes both transports through **one listener**:

- Android app → WebSocket `/device`, authenticated with `MCP_BRIDGE_TOKEN`.
- Claude or another compatible remote MCP client → Streamable HTTP `/mcp`, authenticated with `MCP_CLAUDE_TOKEN` (or the legacy `MCP_HTTP_TOKEN`).
- Health check → `/health`.
- The Android client sends a small `heartbeat` JSON message every five minutes while paired so hosted free services receive inbound WebSocket activity.

The Android pairing secret and the AI-client secret must be different. Never paste the device token into Claude or ChatGPT.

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
$env:ZUNO_ALLOWED_PACKAGES = "com.android.settings,com.google.android.apps.maps"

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

The Android app sends a small WebSocket heartbeat every five minutes while paired. Render counts incoming WebSocket messages as activity, so this keeps a Free service awake while the phone remains connected. If the phone disconnects or Android stops the app, a Free service can spin down after 15 minutes and take about a minute to wake. Free services can also restart, and the workspace's 750 free instance-hours are shared. For always-on use, select an always-on plan only after reviewing its price in Render.

## Claude

For Claude Web, Desktop, Cowork, or mobile, use a remote custom connector:

1. Open Claude Settings → Connectors → Add custom connector.
2. Paste the public HTTPS `/mcp` URL.
3. Choose API key authentication.
4. Send the key as `Authorization: Bearer`.
5. Paste `MCP_CLAUDE_TOKEN` and add the connector.

Claude's remote connector connects from Anthropic's cloud, so the endpoint must be reachable on HTTPS port 443. A private IP or localhost URL will not work. Local stdio in Claude Desktop is a separate, optional developer setup.

## ChatGPT

ChatGPT's current custom MCP connection flow is available on eligible Business and Enterprise/Edu web workspaces; account and workspace permissions apply. It is not a general-purpose connection option in every personal ChatGPT account.

The current ZUNO remote endpoint uses a static Bearer/API key for Claude. ChatGPT's protected MCP integration uses OAuth authorization flows; this repository does not yet implement that OAuth authorization server. Do not select "no authentication" to bypass this limitation for a device-control server. ChatGPT support remains intentionally marked as unavailable until OAuth and account-level testing are complete.

## Configuration

- `MCP_BRIDGE_TOKEN`: required; at least 32 characters.
- `MCP_CLAUDE_TOKEN`: required for remote authenticated MCP; at least 32 characters.
- `MCP_HTTP_TOKEN`: optional legacy remote-token alias.
- `PORT`: public listener port supplied by Render; overrides `MCP_HTTP_PORT`.
- `MCP_HTTP_HOST`: defaults to `0.0.0.0`.
- `MCP_HTTP_PORT`: local fallback port; defaults to `8788`.
- `MCP_ALLOWED_ORIGINS`: exact comma-separated Origin allowlist for browser clients.
- `ZUNO_ALLOWED_PACKAGES`: comma-separated allowlist for `open_app`.

Never commit tokens. Rotate a key immediately if it is exposed. Screen capture requires the device owner to start Android MediaProjection and approve the system prompt; microphone use is tap-to-talk only.

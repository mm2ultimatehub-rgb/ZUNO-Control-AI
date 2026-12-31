# MCP host

## Start locally

Use Node.js 20 or newer.

Linux/macOS:
```bash
cd mcp-server
npm install
export MCP_BRIDGE_TOKEN="$(openssl rand -hex 32)"
export MCP_BRIDGE_HOST="0.0.0.0"
export MCP_BRIDGE_PORT="8787"
export ZUNO_ALLOWED_PACKAGES="com.android.settings,com.google.android.apps.maps"
npm run dev
```

PowerShell:
```powershell
cd mcp-server
npm install
$env:MCP_BRIDGE_TOKEN = "replace-with-a-long-random-secret-of-at-least-32-characters"
$env:MCP_BRIDGE_HOST = "0.0.0.0"
$env:MCP_BRIDGE_PORT = "8787"
$env:ZUNO_ALLOWED_PACKAGES = "com.android.settings,com.google.android.apps.maps"
npm run dev
```

The MCP host speaks stdio to the AI client. It also listens on the bridge port for the authenticated Android WebSocket connection. Configure the Android app with the computer's private LAN IP, for example ws://192.168.1.12:8787/device, and the same token.

The process prints operational status to stderr so the MCP stdio channel remains clean.

## Available configuration

- MCP_BRIDGE_TOKEN: required, at least 32 characters.
- MCP_BRIDGE_HOST: bind address; defaults to 0.0.0.0.
- MCP_BRIDGE_PORT: Android bridge port; defaults to 8787.
- ZUNO_ALLOWED_PACKAGES: comma-separated list of package names allowed by open_app.

Do not commit the token. Plain ws:// is not encrypted; use only on a trusted LAN or through a VPN/TLS proxy. Screenshot requests require the user to start Android screen sharing and approve the system consent prompt first.

## Remote MCP endpoint

For clients that support a static API key or Bearer token, run the Streamable HTTP mode:

```bash
cd mcp-server
npm install
export MCP_BRIDGE_TOKEN="$(openssl rand -hex 32)"
export MCP_HTTP_TOKEN="$(openssl rand -hex 32)"
export MCP_BRIDGE_PORT="8787"
export MCP_HTTP_PORT="8788"
export MCP_HTTP_HOST="127.0.0.1"
export MCP_ALLOWED_ORIGINS="https://claude.ai,https://chatgpt.com"
export ZUNO_ALLOWED_PACKAGES="com.android.settings"
npm run dev:http
```

The HTTP MCP server binds to 127.0.0.1 by default. Put an authenticated HTTPS reverse proxy on the same host to expose only /mcp, for example https://your-domain.example/mcp. Keep both the loopback MCP process and Android bridge port private; do not publish port 8787. Configure MCP_ALLOWED_ORIGINS as a comma-separated list of exact Origin values when the client sends that header. Configure the client to send MCP_HTTP_TOKEN as an Authorization: Bearer token. Claude custom connectors document API-key authentication with the Authorization: Bearer scheme.

**ChatGPT compatibility is not yet verified end-to-end.** ChatGPT custom MCP connections are configured from the web experience and availability depends on the user's plan and workspace settings; the ChatGPT mobile app does not currently offer custom MCP server setup. When the connection UI offers Bearer/API-key authentication, use MCP_HTTP_TOKEN. If it requires OAuth, this project does not yet provide the full OAuth authorization server. Do not disable authentication just to make a connector appear to work.

Claude's remote MCP connector support also varies by surface. The Anthropic API MCP connector accepts HTTPS remote MCP servers using Streamable HTTP or SSE and an OAuth bearer token; this project's static bearer token is not an OAuth-issued user token, so verify the target Claude surface's supported authentication mode before relying on it.

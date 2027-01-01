# AI client connections

ZUNO has two independent connections that use the same public host:

- Android device: authenticated WebSocket at `/device`.
- AI client: authenticated MCP Streamable HTTP at `/mcp`.

The URL paths are not interchangeable, and the two secrets must never be reused.

## Claude remote connector (recommended)

Claude custom remote MCP connectors are available on Claude Free, Pro, Max, Ultra, Team, and Enterprise, subject to workspace permissions. The server must be reachable from Anthropic's cloud through HTTPS port 443.

1. Deploy the MCP host and copy its public URL, for example `https://<service>.onrender.com/mcp`.
2. In Claude, open Settings → Connectors → Add custom connector.
3. Enter the MCP URL.
4. Choose API key authentication and send it as `Authorization: Bearer`.
5. Paste the server's `MCP_CLAUDE_TOKEN`.
6. Open a chat and enable the ZUNO connector.

The Claude remote connector uses an internet-reachable server, including when configured in Claude Desktop. This is different from Claude Desktop's local stdio configuration. The local stdio transport remains available for developers who want the MCP process to run on the same computer.

## ChatGPT custom MCP connection

ChatGPT custom MCP app connections are currently available on eligible Business and Enterprise/Edu web workspaces. Account policies, workspace permissions, and administrator controls apply.

The ZUNO HTTP host provides OAuth authorization-code flow with PKCE S256, protected-resource and authorization-server metadata, dynamic client registration, short-lived access tokens, and rotating refresh tokens. Configure `MCP_OAUTH_USERNAME`, a unique `MCP_OAUTH_PASSWORD` (at least 16 characters), and the OAuth storage environment variables in Render before connecting. Select OAuth authentication; never disable authentication for a device-control server.

A personal ChatGPT account that does not expose the custom MCP app/Plugins workflow cannot add this server from the ChatGPT mobile app.

## Local Claude Desktop stdio (advanced)

For a local developer setup, build the MCP server:

```bash
cd mcp-server
npm install
npm run build
```

Add a server entry to Claude Desktop's MCP configuration, replacing the absolute path and token:

```json
{
  "mcpServers": {
    "zuno-control-ai": {
      "command": "node",
      "args": ["/absolute/path/to/ZUNO-Control-AI/mcp-server/dist/index.js"],
      "env": {
        "MCP_BRIDGE_TOKEN": "YOUR_DEVICE_TOKEN",
        "MCP_BRIDGE_HOST": "0.0.0.0",
        "MCP_BRIDGE_PORT": "8787",
        "ZUNO_ALLOWED_PACKAGES": "com.android.settings"
      }
    }
  }
}
```

Then connect the Android app to `ws://HOST_LAN_IP:8787/device` with the same `MCP_BRIDGE_TOKEN`. This local option does not need a public HTTPS endpoint.

## Tool behavior and owner control

- `screen_read` requires the owner to start Android screen sharing and approve the Android system prompt.
- `get_ui_tree` omits password and editable-field contents.
- `tap` rejects stale node IDs and obvious high-impact controls.
- `tap_at` requires a fresh screenshot and checks obvious high-impact labels.
- `open_app` accepts an exact package name only after Android confirms the app is installed and has a launcher activity. `list_apps` returns launchable app labels and package names.
- `get_latest_voice_command` returns only a fresh phrase explicitly spoken after the owner taps the ZUNO bot microphone. Each phrase is returned once and expires after 60 seconds.
- `open_app_settings` opens Android app settings so the owner can grant or revoke permissions manually.\n- `web_search` provides free public-web results; `open_url` opens HTTPS pages in the Android browser.\n- `swipe` and `long_press` wait for Android gesture completion before returning success.
- `download_file` writes to Android Downloads; `install_apk` only opens Android settings or the system installer. The owner must grant unknown-source permission and confirm the final installation.

# Connecting AI clients

ZUNO exposes the same Android device bridge through two MCP transports:

- **Local stdio** — best for desktop MCP clients running on the same computer as the MCP host.
- **Remote Streamable HTTP** — for clients that can reach a public HTTPS endpoint and support the configured authentication method.

The Android phone/tablet always connects outbound to the host computer on the private network.

## Claude Desktop with local stdio

1. Install Node.js 20 or newer on the computer.
2. Build the MCP host:

   ```bash
   cd mcp-server
   npm install
   npm run build
   ```

3. Generate a long random token (at least 32 characters). Keep it private.
4. Add an MCP server entry to Claude Desktop's MCP configuration. Replace the absolute path and token.

   ```json
   {
     "mcpServers": {
       "zuno-control-ai": {
         "command": "node",
         "args": ["/absolute/path/to/ZUNO-Control-AI/mcp-server/dist/index.js"],
         "env": {
           "MCP_BRIDGE_TOKEN": "REPLACE_WITH_PRIVATE_RANDOM_TOKEN",
           "MCP_BRIDGE_HOST": "0.0.0.0",
           "MCP_BRIDGE_PORT": "8787",
           "ZUNO_ALLOWED_PACKAGES": "com.android.settings,com.google.android.apps.maps"
         }
       }
     }
   }
   ```

5. Restart Claude Desktop and confirm the ZUNO tools appear.
6. Start ZUNO on Android, enable Accessibility, and connect to the host computer's private LAN address:

   `ws://HOST_LAN_IP:8787/device`

   Enter the same token configured in Claude Desktop.

7. Approve Android's system screen-sharing prompt before asking Claude to inspect screenshots. The get_ui_tree tool works without screenshot consent.

## Remote Streamable HTTP

1. Run `npm run dev:http` with separate values for MCP_BRIDGE_TOKEN and MCP_HTTP_TOKEN.
2. Keep the HTTP process bound to 127.0.0.1 and place an HTTPS reverse proxy in front of it.
3. Keep port 8787 private. Only the HTTPS /mcp endpoint should be reachable by the remote client.
4. Configure MCP_ALLOWED_ORIGINS for the exact Origin values sent by your client.
5. Enter the public HTTPS MCP endpoint and configure Bearer/API-key authentication only when the client explicitly supports this mode.

The current HTTP endpoint uses a static bearer token. It does not implement OAuth authorization-code flow, refresh tokens, or per-user accounts. It is not suitable for clients that require OAuth-issued access tokens only.

## ChatGPT

Custom MCP server connections are configured through ChatGPT on the web, not from the ChatGPT mobile app. Availability and the ability to create a custom connection depend on the current ChatGPT plan and workspace permissions. Use the public HTTPS endpoint; a private LAN address is not reachable by ChatGPT. If the connection setup offers API-key/Bearer authentication, the MCP_HTTP_TOKEN can be used. If it requires OAuth, the current ZUNO host does not yet provide the required OAuth authorization server.

For a privately hosted MCP server, ChatGPT documents a Secure MCP Tunnel option. This repository does not yet automate that tunnel setup.

## Claude API

Anthropic's remote MCP connector accepts HTTPS MCP servers using Streamable HTTP or SSE and documents OAuth bearer-token authentication. The API caller must handle the OAuth flow and supply an access token. ZUNO's current static MCP_HTTP_TOKEN is not an OAuth-issued user access token; use it only where the selected Claude client surface explicitly supports static Bearer/API-key credentials.

## Tool behavior

- `screen_read` returns an image only while Android screen sharing is active and approved.
- `get_ui_tree` returns accessible controls and text; password and editable-node values are omitted.
- `tap` uses a recent accessibility node ID. Stale IDs are rejected.
- Obvious high-impact button labels are blocked from remote taps. The filter is incomplete; the device owner must perform high-impact actions directly.
- `open_app` is restricted by ZUNO_ALLOWED_PACKAGES.\n- `get_latest_voice_command` returns the next fresh user-initiated tap-to-talk transcript once, then removes it from the queue. Unread phrases expire after 60 seconds and the queue is bounded. It never activates the microphone.

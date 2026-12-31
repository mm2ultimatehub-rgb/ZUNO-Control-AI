# ZUNO Control AI

Native Android control for phones and tablets, with an MCP bridge for AI clients. Current app version: **0.4.0** (development).

## What is built

- Android Kotlin + Jetpack Compose app with a responsive phone/tablet setup screen.\n- Compact draggable turquoise bot overlay, hosted by the enabled Accessibility service, expanding into a control panel on tap.\n- Tap-to-talk Turkish speech recognition; transcripts are queued on the paired MCP host and exposed once through `get_latest_voice_command` (fresh commands expire after 60 seconds).
- User-controlled Accessibility permission flow.
- Android-initiated, authenticated WebSocket connection to the host computer.
- Node.js/TypeScript MCP server over stdio and authenticated Streamable HTTP.
- MCP tools for screenshot reading (with Android consent), accessibility tree reading, visible-node taps, screenshot-guided coordinate taps, normalized swipes, ordinary text entry, Back navigation, short waits, and allowlisted app launching.
- Skill files for safe inspection, task planning, touch control, tablet layouts, and recovery.
- GitHub Actions checks for the Android debug build and MCP TypeScript compile.

## Current development status

Implemented: consent-based Android MediaProjection capture and MCP image results; Accessibility tree inspection; taps, swipe, ordinary text entry, Back, and allowlisted app launch; authenticated device WebSocket; stdio and bearer-authenticated Streamable HTTP MCP transports; permission onboarding and security skills.

Still in progress: device-level approval UI, more complete semantic privacy filtering, encrypted token storage, multi-device pairing, ChatGPT/Claude account-specific connection verification, Android device testing, and signed release APK delivery. The floating bot and voice flow are early implementation and still require physical-device validation across Android versions and OEMs. A label-based guard blocks obvious high-impact buttons from node and coordinate taps, including labels beneath the chosen point. It is not a complete confirmation system; screen-rendered labels that are not exposed to Accessibility still require the AI to stop and ask the device owner.

This is an early development build, not a finished unattended-control product.

The accessibility tree is not a screenshot. It cannot reliably read canvas/video content or custom views that do not expose accessibility nodes. Visual capture requires the user to start screen sharing and approve Android's system prompt. The Accessibility tree alone is not a screenshot.

## Repository layout

- android/ — native Android app.
- mcp-server/ — Node.js MCP host and authenticated device WebSocket bridge.
- skills/ — AI client operating instructions.
- docs/ — architecture, security, and roadmap.

## Build

Open the android/ directory in Android Studio with JDK 17 and Android SDK 35. The Android workflow also assembles the debug APK on GitHub Actions.

For Android permissions, read docs/ANDROID-PERMISSIONS.md. For Claude Desktop, ChatGPT, and remote MCP setup, read docs/CLIENT-CONNECTIONS.md.

## Safety

Enable Accessibility only on a device you own or administer. Use a long random token and a trusted private network. Plain ws:// does not encrypt traffic; for remote access use VPN or wss:// behind a TLS proxy. Restrict ZUNO_ALLOWED_PACKAGES. Never send passwords or one-time codes. Require direct owner confirmation before purchases, transfers, deletion, messages, publishing, or account-security changes.

See docs/SECURITY.md and docs/ARCHITECTURE.md.

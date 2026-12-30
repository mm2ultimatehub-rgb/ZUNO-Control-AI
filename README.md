# ZUNO Control AI

Native Android phone/tablet control app with a paired MCP bridge.

## Current status

This is an early development build. The Android app connects outbound to a Node.js MCP host over an authenticated WebSocket. The host exposes validated tools for reading a privacy-filtered accessibility tree and performing limited UI actions.

Implemented in this repository: Android Compose shell, Accessibility permission setup, authenticated device socket, MCP stdio tools, UI-tree reading, clickable-node tap, swipe, ordinary text entry, Back, and allowlisted app launch.

Not implemented yet: screenshot streaming via MediaProjection, encrypted token storage, multi-device pairing, and release signing. Do not treat the project as a finished unattended-control product.

See docs/SECURITY.md and docs/ARCHITECTURE.md before connecting a device.
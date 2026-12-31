# Roadmap

## 0.2 — Device bridge foundation
- [x] Native Android Compose shell for phone and tablet layouts
- [x] Manual Accessibility permission flow
- [x] Authenticated outbound device WebSocket
- [x] MCP stdio host
- [x] Accessibility tree, click, swipe, text, Back, and allowlisted app launch
- [x] Password and editable-node value omission
- [ ] Local build and device smoke test
- [ ] Verify screenshot capture on Android 14+ and Android 15+ devices

## 0.3 — Consent and privacy
- [x] MediaProjection foreground service with Android's explicit capture consent
- [x] Screenshot frame transport with size limits and frame lifecycle cleanup
- [ ] Stronger redaction for sensitive screens and protected windows
- [ ] Per-action confirmation for destructive and high-impact interactions
- [ ] Token rotation, pairing screen, and encrypted local storage
- [ ] Reconnect and connection health UI

## 0.4 — MCP client compatibility
- [x] Streamable HTTP transport with bearer authentication for compatible hosted MCP clients
- [ ] OAuth 2.1 authorization server flow for ChatGPT custom MCP connections
- [ ] Deployment example behind HTTPS
- [ ] Separate setup guides for ChatGPT and Claude
- [ ] Device selection and multi-device pairing
- [ ] Skill bundles with platform-specific instructions

## 0.5 — Quality
- [ ] Android unit and instrumentation tests
- [ ] MCP schema and bridge integration tests
- [ ] Accessibility tree fixtures for phone and tablet
- [ ] Build workflow, signed release setup, and versioned APK artifacts
- [ ] Tablet split-pane and landscape refinement

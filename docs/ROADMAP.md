# Roadmap

## 0.2 — Device bridge foundation
- [x] Native Android Compose shell for phone and tablet layouts
- [x] Manual Accessibility permission flow
- [x] Authenticated outbound device WebSocket
- [x] MCP stdio host
- [x] Accessibility tree, click, swipe, text, Back, and allowlisted app launch
- [x] Password and editable-node value omission
- [x] CI Android debug assembly and APK artifact upload
- [ ] Device smoke test on a physical phone and tablet
- [ ] Verify screenshot capture on Android 14+ and Android 15+ physical devices
- [x] Adapt capture surface to Android captured-content size changes and clear stale frames

## 0.3 — Consent and privacy
- [x] MediaProjection foreground service with Android's explicit capture consent
- [x] Screenshot frame transport with size limits and frame lifecycle cleanup
- [x] Screenshot-guided coordinate tap for controls not exposed in Accessibility
- [ ] Stronger redaction for sensitive screens and protected windows
- [ ] Local one-time confirmation UI for high-impact interactions
- [x] Basic device-side block for obvious high-impact button labels
- [ ] Token rotation, pairing screen, and encrypted local storage
- [ ] Reconnect and connection health UI

## 0.4 — MCP client compatibility
- [x] Streamable HTTP transport with bearer authentication for compatible hosted MCP clients
- [ ] Verify ChatGPT custom-connector authentication on an eligible account; implement OAuth only if the selected connection mode requires it
- [ ] Deployment example behind HTTPS
- [x] Initial setup guide for ChatGPT and Claude surfaces
- [ ] Device selection and multi-device pairing
- [ ] Skill bundles with platform-specific instructions

## 0.5 — Quality
- [ ] Android unit and instrumentation tests
- [ ] MCP schema and bridge integration tests
- [ ] Accessibility tree fixtures for phone and tablet
- [x] GitHub Actions build workflow for Android debug APK and MCP TypeScript
- [ ] Signed release setup and versioned release APK artifacts
- [ ] Tablet split-pane and landscape refinement

## 0.6 — Advanced interaction
- [x] Unique accessible-label control matching with ambiguity rejection
- [x] Event-friendly wait-for-text polling for loading and navigation states
- [x] Eight-step bounded action sequences that stop on the first failure
- [x] Opt-in ad assistance for explicit Skip ad / Close ad controls, without sponsor clicks or view-condition bypasses
- [ ] Visual-only ad recognition for canvas/video surfaces
- [ ] Physical-device validation across YouTube, browser and reward-ad SDK examples

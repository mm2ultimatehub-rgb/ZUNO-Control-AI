# ZUNO Control AI test plan

This checklist is for development verification. A CI build does not replace testing on real devices.

## Automated checks

- [ ] MCP server TypeScript compile
- [ ] Android debug APK assembly with JDK 17 and Android SDK 35
- [ ] Keep the uploaded APK associated with the exact source commit

## Android phone

- [ ] Install the debug APK on Android 8.0+.
- [ ] Open Accessibility settings and enable ZUNO manually.
- [ ] Return to the app and confirm the status updates.
- [ ] Connect to the MCP host over a trusted private LAN using a random token of at least 32 characters.
- [ ] Verify incorrect tokens are rejected and a second device cannot take over an active bridge.
- [ ] Request device_status and verify connected/responsive state follows the Android heartbeat.
- [ ] Request get_ui_tree and verify editable/password values are omitted.
- [ ] Verify stale node IDs are rejected.
- [ ] Verify ordinary node tap, screenshot-guided tap_at on a non-accessible control, swipe, Back, and non-password text entry.
- [ ] Verify tap_at fails when screen capture is not active or the last frame is stale.
- [ ] Verify tap_at blocks a coordinate that falls on an obvious high-impact labelled button.
- [ ] Verify a password field cannot be used by type_text.
- [ ] Verify obvious high-impact action labels are blocked from remote tap.
- [ ] Verify tap_by_label taps one unique visible enabled control and rejects ambiguous matches.
- [ ] Verify wait_for_text returns as soon as the requested accessible phrase appears and reports found=false on timeout.
- [ ] Verify assist_ad detects an explicit ad label and reports skip availability without tapping when auto_skip=false.
- [ ] Verify assist_ad waits for an enabled explicit Skip ad control and only taps that control when auto_skip=true.
- [ ] Verify assist_ad never taps a sponsor CTA, generic close icon, or a button without an ad context label.
- [ ] Verify assist_ad times out cleanly when no skip/close control appears and never claims the ad-view requirement was bypassed.
- [ ] Verify image-only ad screens are reported as an accessibility limitation and require fresh, owner-approved visual inspection.
- [ ] Verify wait_for_text and assist_ad still require per-app session approval before reading another app.
- [ ] Start MediaProjection, approve Android's prompt, call screen_read, and check that an image is returned.
- [ ] Call screen_watch with 3 frames and verify timestamps are unique and increase in capture order.
- [ ] Verify duplicate or delayed frames are skipped and partial observations include an explanation.
- [ ] Deny MediaProjection and verify screen_read returns SCREEN_CAPTURE_NOT_ACTIVE.
- [ ] Stop sharing from the ZUNO screen and from the persistent notification.
- [ ] Disconnect MCP and verify screen sharing also stops.
- [ ] Verify screen capture continues only with a fresh frame; old frames must expire.

## Tablet and foldable

- [ ] Repeat the phone checks in portrait and landscape.
- [ ] Rotate while screen sharing and verify capture surface resize.
- [ ] Resize / fold / unfold while screen sharing when supported.
- [ ] Verify UI content remains within system safe areas.
- [ ] Verify large-screen content stays centered and readable.

## Network and privacy

- [ ] Confirm ws:// is accepted only for localhost/private LAN/.local hosts.
- [ ] Confirm wss:// is accepted for remote device bridges.
- [ ] Confirm MCP HTTP is loopback-only by default and should be exposed through HTTPS.
- [ ] Confirm a missing/incorrect MCP HTTP token is rejected.
- [ ] Confirm non-allowlisted browser Origin headers are rejected.
- [ ] Confirm the device bridge is not exposed publicly.
- [ ] Keep passwords, OTPs, private messages, financial data, and account recovery screens out of capture sessions.

## Release readiness

- [ ] Test a physical Android phone and a physical tablet.
- [ ] Verify Android 13+ restricted-settings behavior for APK sideloads.
- [ ] Verify Android 14+ MediaProjection and foreground-service behavior.
- [ ] Add local confirmation UI for sensitive actions.
- [ ] Add encrypted token storage and key rotation.
- [ ] Create and test a signed release build before publishing an APK.

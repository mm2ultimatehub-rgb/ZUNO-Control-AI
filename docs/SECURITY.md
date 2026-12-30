# Security model

ZUNO Control AI can read visible UI text and interact with the active Android app. Treat a connected AI client as a powerful operator, not as a harmless chat integration.

## Required safeguards

- Enable Android Accessibility only on devices you own or administer.
- Keep the shared token private. Use at least 32 random characters.
- Keep the host and device on a trusted private network. Plain ws:// does not encrypt traffic. For remote access, use a VPN or TLS reverse proxy and wss://.
- Never expose the device bridge directly to the public internet.
- Keep ZUNO_ALLOWED_PACKAGES as narrow as possible.
- Disconnect from the Android app when not actively using the bridge.
- Disable the Accessibility service in Android Settings to revoke device-side control.
- Do not allow an AI client to submit passwords, one-time codes, recovery codes, or other authentication secrets.
- Review the active screen before allowing a tap. Destructive, financial, purchase, messaging, publishing, and account-security actions must require direct confirmation from the device owner.
- Avoid connecting while private messages, health records, payment screens, or other sensitive data are visible.

## Data handling

The current accessibility snapshot omits the text of editable and password nodes. This is not a complete privacy filter: ordinary visible labels and text may still contain personal information, balances, messages, or account details. The current version does not persist UI snapshots to disk.

The app does not yet store the shared token. The MCP host holds the token in its process environment. Do not commit .env files, keys, certificates, or signing material.

## Known security gaps

- No per-action confirmation dialog for high-impact actions yet.
- No robust semantic redaction of sensitive non-editable UI content.
- No pairing QR code, token rotation UI, or multi-device trust list.
- Local ws:// traffic is not encrypted.
- No screenshot capture is implemented.
- Host allowlisting protects app launch only; it does not restrict which screens can be opened inside an allowed app.

This project must not be used to bypass Android protections, silently monitor another person, or operate a device without the owner's informed permission.

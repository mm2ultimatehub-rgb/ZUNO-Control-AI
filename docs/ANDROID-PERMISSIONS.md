# Android permissions and first-run setup

ZUNO uses the smallest practical permission set. It does not need access to contacts, SMS, location, phone calls, all files, or the "display over other apps" permission.

## Permission summary

| Permission / consent | Why it exists | How it is granted |
|---|---|---|
| INTERNET | Connect to the paired MCP host | Normal install-time permission; no runtime dialog |
| Accessibility service | Read the accessible UI tree and perform user-authorized taps, swipes, Back, and text entry | The device owner manually enables ZUNO in Android Accessibility settings |
| MediaProjection consent | Capture a screenshot for visual understanding | Android's own system screen-sharing prompt, each new session |
| FOREGROUND_SERVICE | Keep the approved screen-capture session alive while the user shares the screen | Declared in the app manifest |
| FOREGROUND_SERVICE_MEDIA_PROJECTION | Run the capture service under the required Android foreground-service type | Declared in the app manifest; Android validates the MediaProjection consent flow |
| RECORD_AUDIO | Capture a short spoken command after the user taps the floating bot microphone | Runtime permission requested by the user from the app; microphone is not continuously active |\n| POST_NOTIFICATIONS | Show the capture-session notification in the notification drawer on Android 13+ | Optional runtime permission; capture can still be started when denied, but notification visibility is reduced |

## First run

1. Install and open ZUNO Control AI.
2. In **1 · Cihaz erişimi**, tap **Android ayarları**.
3. Find ZUNO Control AI in the Accessibility list and enable it. Read the system warning, then confirm only if you trust the app and the paired host.
4. **Only if Android blocks the switch with “Restricted setting”:** open ZUNO's App info, open the three-dot menu, and choose **Allow restricted settings**. Then return to Accessibility and enable ZUNO. Android 13+ may apply this protection to apps installed from an APK outside a trusted app store. Do not enable restricted settings for an app whose source you do not trust.
5. Return to ZUNO. The app refreshes the accessibility status when it resumes. Notification permission is optional and does not block screen sharing.
6. Grant microphone permission from ZUNO if you want tap-to-talk voice commands. The small floating bot appears while ZUNO Accessibility is enabled; tap it to open the panel, then tap the microphone to listen.\n7. When you need visual screenshot understanding, tap **Ekran paylaşımını başlat**.
8. Android opens its system screen-sharing consent UI. Review the selected screen/window and approve it.
9. Keep the visible ZUNO screen-sharing notification active. Use its **Paylaşımı durdur** action or return to ZUNO and tap **Ekran paylaşımını durdur** to end capture.
10. Configure the host URL and matching long random token, then connect to the MCP host.

## Important details

- Accessibility is a powerful special capability. The service can inspect visible accessibility content and interact with controls in other apps. Only enable it on a device you own or administer.
- The Android screen-sharing system prompt is separate from Accessibility. Enabling Accessibility does not silently grant screenshot capture.
- Android can stop a MediaProjection session. The user must approve a new session when restarting it.
- Screen capture may show sensitive information. Stop sharing before opening passwords, payment apps, private messages, health information, or account recovery screens.
- If notification permission is denied on Android 13+, a foreground-service notice may still be visible through Android's active-app/Task Manager surfaces, but not as a regular notification in the drawer.
- The app does not request battery-optimization exemptions. If a device manufacturer aggressively restricts background activity, keep ZUNO foregrounded during the session and use the system app battery settings only when necessary.
- The bot uses TYPE_ACCESSIBILITY_OVERLAY only while the user has enabled ZUNO Accessibility. It does not request SYSTEM_ALERT_WINDOW / “display over other apps”.\n- The microphone is not always listening. The user must tap the bot microphone; Android microphone permission is required. Voice transcripts are sent to the paired MCP host as explicit voice-command events.
- The current local connection supports ws:// for a trusted private LAN only. Plain WebSocket traffic is not encrypted. Use wss:// for remote or untrusted networks.

## Revoking access

- Disconnect the MCP session inside ZUNO.
- Stop screen sharing using the notification action or ZUNO's stop button.
- To revoke screen-reading and touch access, disable ZUNO Control AI in Android Accessibility settings.
- To revoke screenshot access immediately, stop the screen-sharing session in Android's system UI or stop the foreground service from the ZUNO screen.

## Known implementation boundary

The screen sharing service captures frames for MCP's screen_read tool. The Accessibility service supplies the structured UI tree and touch actions. Some apps deliberately hide content from screen capture or do not expose useful accessibility nodes; ZUNO cannot bypass those Android or app-level protections.

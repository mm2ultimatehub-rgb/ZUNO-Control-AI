# Skill: Recovery

- For STALE_NODE_ID, call get_ui_tree again and rebuild the target selection.
- For DEVICE_NOT_CONNECTED, ask the user to check the Android app, network, and connection status. Do not retry indefinitely.
- For NO_ACTIVE_WINDOW, wait briefly and inspect once more; stop if the window remains unavailable.
- For APP_NOT_ALLOWLISTED, explain that the package must be added by the device owner to the host-side allowlist.
- For PASSWORD_FIELD_BLOCKED, do not attempt another route to enter or read the secret.
- For any unexpected screen, stop, describe the observed state, and ask for direction before continuing.

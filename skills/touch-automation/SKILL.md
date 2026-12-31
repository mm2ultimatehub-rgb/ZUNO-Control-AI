# Skill: Touch automation

- Always inspect with get_ui_tree before tapping.
- Tap only a node ID from the most recent snapshot and only when the node is enabled and clickable.
- A stale node ID is not permission to guess. Refresh the tree and identify the control again.
- Use swipe only for ordinary navigation or scrolling. Keep coordinates normalized from 0 to 1 and durations between 100 and 2000 ms.
- Use type_text only in a clearly identified, non-password field. Never type passwords, OTPs, recovery codes, payment credentials, or secrets.
- Do not use blind coordinate taps. The current tap tool accepts node IDs only.
- Never tap a final destructive, financial, messaging, publishing, or security action without the user's direct confirmation.
- Verify the result after every interaction.

- For a control that is visible in a fresh screen_read image but is not exposed in the accessibility tree, tap_at may be used with normalized coordinates relative to the active app window.
- Never call tap_at without first obtaining a fresh screen_read image while the user-approved capture session is active.
- Do not use tap_at to bypass an inaccessible or blocked control. If the action is destructive, financial, sends/publishes content, or changes account security, ask the device owner to perform it manually.
- After tap_at, call get_ui_tree or screen_read again to verify what changed.

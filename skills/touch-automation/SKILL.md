# Skill: Touch automation

- Always inspect with get_ui_tree before tapping.
- Tap only a node ID from the most recent snapshot and only when the node is enabled and clickable.
- A stale node ID is not permission to guess. Refresh the tree and identify the control again.
- Use swipe only for ordinary navigation or scrolling. Keep coordinates normalized from 0 to 1 and durations between 100 and 2000 ms.
- Use type_text only in a clearly identified, non-password field. Never type passwords, OTPs, recovery codes, payment credentials, or secrets.
- Do not use blind coordinate taps. The current tap tool accepts node IDs only.
- Never tap a final destructive, financial, messaging, publishing, or security action without the user's direct confirmation.
- Verify the result after every interaction.

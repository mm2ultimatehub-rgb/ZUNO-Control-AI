# Skill: Smart navigation and task execution

## Inspect and target

- Use `inspect_screen` when both visual context and accessible controls are needed; use `get_ui_tree` for exact labels and states.
- Prefer `tap_by_label` for one clear, unique, visible and enabled control. Use exact matching by default.
- If matching by substring returns ambiguity, stop and inspect the UI tree. Never guess between repeated labels.
- Use `wait_for_text` for loading completion, confirmation banners, and screen transitions. Keep waits bounded and use the returned fresh tree.
- Use `batch_actions` only for up to eight steps that are already known and do not require an intermediate observation. It stops at the first error.

## Verify and recover

- After an important action, inspect the UI again and compare the actual state with the expected result.
- If a control is missing, refresh the tree; never reuse stale node IDs.
- If an action fails, read the error and current screen before retrying.
- For ordinary navigation failures, use Back only when the current screen context makes that safe; do not repeatedly tap.
- Do not type into password or credential fields. Do not handle OTPs, recovery codes, payment credentials, or other secrets.
- Ask the device owner before purchasing, sending, publishing, deleting, changing security settings, or submitting consequential forms.

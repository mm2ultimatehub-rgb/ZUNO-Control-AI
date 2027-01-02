# Skill: Advertisement assistance

Use `assist_ad` only when the device owner asks ZUNO to help with an advertisement or has explicitly enabled this behavior for the current task.

## Flow

1. Confirm the active app session is approved on the Android device.
2. Call `assist_ad(auto_skip=false)` to inspect whether an advertisement is currently exposed in the accessibility tree.
3. If the owner asked for automatic handling, call `assist_ad(auto_skip=true, wait_timeout_ms=30000)`.
4. The Android side waits without blocking the main UI thread. It may tap only a visible, enabled, clickable control whose own accessible label explicitly means Skip ad / Reklamı atla or Close ad / Dismiss ad, and only while an ad-context label is also present.
5. Inspect the screen after the click and confirm what happened. Never claim an ad was skipped unless Android confirmed the click and the follow-up screen supports that conclusion.

## Hard boundaries

- Never tap a sponsor link, ad creative, install CTA, landing page, or generic unlabeled X / Close button.
- Never fake impressions, manipulate ad SDK state, suppress timers, or bypass a required view / reward condition.
- Do not tap a skip control until Android exposes it as enabled and clickable.
- If the ad is image-only or the app exposes no ad labels, use an owner-approved `inspect_screen` observation for visual interpretation. Do not guess a coordinate tap.
- If a skip / close control does not appear before timeout, report that accurately and stop.
- Android's per-app session approval and high-impact action checks remain in force.

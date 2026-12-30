# Skill: Tablet and large-screen layout

- Inspect the active window and node bounds before deciding where a control sits.
- Expect navigation rails, side panels, multi-column layouts, floating toolbars, and split panes.
- Do not assume phone portrait ordering on a tablet or foldable.
- Re-read the UI tree after rotation, resize, fold/unfold, or opening a side panel.
- Avoid swipes that cross unrelated panes. Use visible control labels and bounds to understand the intended region.
- When orientation or window size makes a target ambiguous, ask the user rather than guessing.

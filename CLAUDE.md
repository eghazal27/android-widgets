# android-widgets

Monorepo of small, independent Android projects for Elias's Pixel 10 (stock Android 17, not rooted).

- Each top-level folder is its own Android Studio project with its own Gradle build. Open the folder, not the repo root.
- Keep projects dependency-light; no root, no Shizuku unless explicitly decided.
- Project-specific context lives in each folder's own `CLAUDE.md` (start with `slimmediaplayer/CLAUDE.md`).

## Working agreement (owner's rule, updated Dec 2026)
- Skip Fable: no Fable specs or reviews.
- **Opus** (main session and Opus subagents) designs, implements, builds in CI, runs the emulator smoke test, fixes and publishes. The smoke test gating releases stays mandatory.

## House design (owner's rule): use for every app in this repo and any similar Android app later
Reference implementation: `slimmediaplayer/app/src/main/java/com/elias/lockbar/Ui.java` + `MainActivity.java` (build 143). Copy `Ui` into the new app's package (no shared module).
- Single Activity, **bottom navigation bar**: 4–5 tabs, 24 dp vector icon + always-visible label, selected tab = accent-tinted pill behind the icon. Remember the tab; Back returns to the first tab.
- Each page: large title top-left, optional small action icon top-right, rounded cards with a title + one-line description, custom switches aligned right.
- First tab starts with a **status hero card** ("<App> is active ✓", or only the one missing setup step with one big button).
- Follows system light/dark with the dynamic (wallpaper) accent; edge-to-edge with insets; TalkBack semantics (tabs selectable, switch rows as switches).
- Developer things (how to test, event log, internals) live on a separate **Diagnostics** screen reached from Settings, with Copy / Share / Clear. Event logs never contain notification or screen text.
- Settings tab: updates (one row, in-app Updater), about, permissions, diagnostics.
- Smoke test screenshots every tab in light and dark.

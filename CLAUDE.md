# android-widgets

Monorepo of small, independent Android projects for Elias's Pixel 10 (stock Android 17, not rooted).

- Each top-level folder is its own Android Studio project with its own Gradle build. Open the folder, not the repo root.
- Keep projects dependency-light; no root, no Shizuku unless explicitly decided.
- Project-specific context lives in each folder's own `CLAUDE.md` (start with `slimmediaplayer/CLAUDE.md`).

## Working agreement (owner's rule, updated Dec 2026)
- Skip Fable: no Fable specs or reviews.
- **Opus** (main session and Opus subagents) designs, implements, builds in CI, runs the emulator smoke test, fixes and publishes. The smoke test gating releases stays mandatory.

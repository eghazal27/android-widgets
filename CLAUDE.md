# android-widgets

Monorepo of small, independent Android projects for Elias's Pixel 10 (stock Android 17, not rooted).

- Each top-level folder is its own Android Studio project with its own Gradle build. Open the folder, not the repo root.
- Keep projects dependency-light; no root, no Shizuku unless explicitly decided.
- Project-specific context lives in each folder's own `CLAUDE.md` (start with `slimmediaplayer/CLAUDE.md`).

## Working agreement (owner's rule)
- **Fable** (Mythos-tier model): brainstorm, diagnose from recordings/logs, write the spec / instructions, and review the finished change before release.
- **Opus** (main session): implement, build in CI, run the emulator smoke test, fix compile errors, publish.
- Don't hand implementation to Fable.

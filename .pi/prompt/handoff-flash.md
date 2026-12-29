---
description: Delegate one scoped implementation to DeepSeek Flash
argument-hint: "[task]"
---
Delegate $@ (or the current task) to `builder` with `model: "deepseek-flash"`, `thinking: "high"`, and `inherit_context: false`. If no task is clear, ask. Split broad work into bounded slices and define shared contracts first.

Give the builder a self-contained brief:
- **Outcome:** One observable change and its pass/fail cases. Include known findings so it needn't rediscover them.
- **Scope:** Name files to edit, exact symbols or line ranges to inspect, guarantees to preserve, and non-goals. Read required repo guidance; use targeted search and bounded reads. Expand only to resolve a specific blocker. Avoid whole-file reads of large neighbors, repo-wide dumps, and unrelated refactors.
- **Decisions:** Choose the smallest working approach and safe, reversible defaults. Escalate consequential product, security, privacy, data-lifecycle, or compatibility decisions instead of guessing.
- **Verify:** Supply one focused command, prerequisites, and sandbox workarounds. Batch relevant checks in one run; rerun only for a clear reason. For Android Gradle, use `tmp=$(mktemp -d)` and `ANDROID_USER_HOME="$tmp/android"`; no emulator. Report changed paths, results, and gaps, then stop.

Review the diff and report the outcome. Don't repeat successful checks without a reason.

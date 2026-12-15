# Android instructions

Apply these defaults to changed code only. Don’t refactor unrelated code.

- Keep business and sync policy Android-independent.
- Start with JVM behavioral tests using fake ports and controlled time, not sleeps. Reproduce logic bugs in JVM regression tests.
- Test real transport adapters separately, on the host when possible.
- Default to JVM and host tests. Don’t start an emulator or run emulator tests without explicit approval. When approved, run only focused instrumentation for platform UI, editor, or lifecycle wiring. Use a physical phone for real keyboard, dictation, and usability checks.
- Before adding or changing UI code, read the [Android UI architecture guidelines](ui-architecture.md).

# Android instructions

Apply these defaults to changed code only. Don’t refactor unrelated code.

- Keep business and sync policy Android-independent.
- Start with JVM behavioral tests using fake ports and controlled time, not sleeps. Reproduce logic bugs in JVM regression tests.
- Test real transport adapters separately, on the host when possible.
- Use focused emulator or device instrumentation only for platform UI, editor, and lifecycle wiring. Use a physical phone for real keyboard, dictation, and usability checks.

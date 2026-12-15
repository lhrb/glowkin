# Android UI architecture

Use Jetpack Compose.

- **ViewModel:** One per screen. Expose immutable `UiState` through
   read-only `StateFlow`. Accept actions through methods, call use cases,
   and map results to UI state.
- **Compose:** Collect state at the screen boundary with
   `collectAsStateWithLifecycle()`. Pass values and callbacks to rendering
   composables. Keep navigation in the UI.
- **State:** Keep transient presentation state local to Compose.
   Represent outcomes the UI must not miss as state, not one-off events.
   Persist durable data outside the UI.
- **Tests:** Verify ViewModel state transitions, including failure and retry.

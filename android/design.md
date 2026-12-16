# Glowkin Android design guide

Design for the task, not the component catalog. Make the PC agent list easy to scan, keep routine status quiet, and make blockers and recovery easy to find.

## Design and handoff

Before picking components, write the screen’s job in one sentence and sketch its reading order in a few lines. Name the focal point: what should people notice first, what gets the most space, and what should they do next? Give each state one dominant interaction; it can be a tappable list rather than a button. Group occasional controls behind one predictable entry point.

For a new or substantially changed screen, hand off **goal → sketch/reading order and focal point → primary interaction → secondary actions → state overrides → component picks**. Include only states that change what people see or do. Skip alternate layouts and research notes.

Start with stock Compose Material 3 and `GlowkinTheme`; neither decides the layout. Glowkin Light uses warm paper, dark ink, and forest green, with phosphor green reserved for small accents. The dark companion keeps the ink background and green accent. Use IBM Plex Sans for headings, navigation, agent names, and chat prose. Use IBM Plex Mono for project paths, status indicators, timestamps, code, and terminal output.

## Worked example: Agent entry

**Goal:** Find a candidate pane and open its Pi conversation. The inventory does not confirm Pi is running.

**Reading order:** `List title and secondary actions → inline notice when needed → pane list`. The list is the focal point. In chat, the conversation and shared draft take priority.

**Interactions:** Tap an eligible agent row to check for Pi chat, or a Terminal row to view its pane output. Give an ineligible row a short reason without a tap action. Keep Connection available without competing with the list. Surface recovery next to the blocker.

**State overrides:**

- Keep stale rows visible but inactive. Distinguish missing inventory, no sessions, multiple sessions, unreadable tmux, and an empty session. Give each an actionable next step.
- Show chat setup or bridge update guidance when structured chat is missing. Distinguish temporary unavailability from confirmed exit. An opened chat stays bound to the original pane and Pi instance. Never fall back to terminal output or raw input. An opened Terminal stays bound to its pane. Verified Pi registration replaces it with structured chat without carrying over the terminal draft.

**Component picks:** Use a title bar, inline notice text, and a scrolling list with one row per pane. Use herd names for agent rows and chat titles. Use the full working directory for terminal rows and titles, or “Terminal” when the path is unavailable. Never show tmux IDs.

## Implementation defaults

- **Spacing, not component dimensions:** Start with 4 dp for tight pairs, 8 dp between related controls, 16 dp for compact gutters and within-section gaps, and 24 dp between sections. Align visible text and controls on common edges. Count built-in padding once. Prefer whitespace to dividers or cards.
- **Type and color:** Use `headlineSmall` for standalone titles, `titleMedium` for section headings, `bodyMedium` for supporting text, and `bodySmall` for nonessential metadata. Keep `TopAppBar` title and button label defaults. Use semantic color roles, not screen-specific hex values.
- **Adaptation and access:** Wrap or stack controls at narrow widths or large text sizes. Don’t fix text-region heights. Scroll long content and account for system and keyboard insets. Use nonoverlapping touch targets of at least 48 × 48 dp. Label icon-only actions. Don’t rely on color alone for status, selection, or errors.

Use this table as a fallback **after** sketching, not as a screen recipe. Compose stock components if one doesn’t fit. Keep new patterns local until another screen needs them. Don’t add a library to restyle controls.

| Intent | Default |
| --- | --- |
| Structure and navigation | `Scaffold` and `TopAppBar` for title, back, or contextual actions. Reserve `NavigationBar` for peer destinations, not commands. |
| Scan and open items | `LazyColumn` and tappable `ListItem`s. Use supporting text for useful context or ineligibility, not a separate Open button per row. |
| Action emphasis | A filled `Button` for an explicit primary action. Use `OutlinedButton` for visible alternatives, `TextButton` for quiet actions, and a labeled `IconButton` for familiar toolbar actions. Use text for unfamiliar or consequential actions. |
| Form input | `OutlinedTextField` with persistent labels and inline validation via `isError` and `supportingText`. |
| Feedback and recovery | `Snackbar` for brief nonblocking feedback, inline text for persistent warnings and recovery, and a progress indicator while pending. Use `AlertDialog` when proceeding requires a decision; don’t add confirmations in layout-only changes. |
| Content grouping | Start with whitespace on the normal surface. Use `Card` or `Surface` only if a boundary matters. |

## Behavior references

Open only the matching reference. Preserve the behavior, not the layout.

- [Connection state][state]: snapshot states, recovery, and row eligibility.
- [Pi chat][chat]: conversation, shared draft, and deliberate Send recovery without automatic replay.
- [Connection screen][settings]: label host and port and distinguish saving or replacing an endpoint from retrying the saved one.

## Rendered acceptance and handoff

Inspect the rendered screen with synthetic data. Check that:

- The intended focal point reads first and gets the most space in the normal state. In a blocked state, the reason and recovery are easy to find.
- Visible edges line up and related items sit closer together than separate groups. Built-in padding doesn’t create doubled gutters.
- Routine status and secondary actions don’t compete with the task. Remove repeated labels or containers that don’t clarify grouping.
- A compact phone, large text, and light and dark modes preserve reading order, legibility, and access to controls. Check affected states for correct notices, recovery, and eligibility. On input screens, open the keyboard and verify the focused field and required actions stay reachable.

Report what was checked and name any unrun checks. Screenshots are optional handoff outputs once a rendered design is worth reusing, not prerequisites. Use synthetic data in screenshots too.

[Material 3 components](https://developer.android.com/develop/ui/compose/components) · [Android content structure](https://developer.android.com/design/ui/mobile/guides/layout-and-content/content-structure) · [Compose accessibility defaults](https://developer.android.com/develop/ui/compose/accessibility/api-defaults)

[state]: app/src/main/java/dev/lhrb/app/glowkin/features/connection/domain/ConnectionUseCase.kt
[settings]: app/src/main/java/dev/lhrb/app/glowkin/features/connection/adapters/inbound/android/settings/ConnectionScreen.kt
[chat]: app/src/main/java/dev/lhrb/app/glowkin/features/connection/adapters/inbound/android/chat/PiChatDetail.kt

# Workspace pane mode

`GET /v1/connection/snapshot` (protocol v1) can include an optional `mode` on a window with an eligible live single-pane target:

| Value | Meaning |
| --- | --- |
| `terminal` | The bridge observed a foreground shell and no active Pi registration. |
| `pi` | The registered Pi instance answered a chat read for that pane. The check does not acknowledge unread activity. |
| Omitted | The bridge could not classify the pane. Android also treats unrecognized values as unknown. |

Mode is advisory, not authorization or a guarantee about what is running now. Opening chat still verifies the exact pane and Pi instance. A failed Pi check does not imply terminal mode. Shells the bridge does not recognize, foreground commands other than a supported Pi session, and ineligible panes can be unknown. Older bridges omit `mode`; older clients can ignore it.

Android lists known terminals separately from the project groups. The folder remains available for display and agent launch, but changing directory does not move a terminal row between project groups. Pi and unknown windows retain the existing folder grouping and chat-entry flow. Terminal rendering, terminal input, and switching an open detail between terminal and chat are out of scope.

# Pi chat activity

Android requests `X-Glowkin-Chat-Activity: 1` on `read-pi-chat`. The bridge opts into `includeActivity: true` on the Pi socket read. Older bridges and extensions omit the new data. Clients that do not opt in receive the original shape. Activity uses the existing chat poll and does not change send, draft, or stop behavior.

The snapshot may include `work`:

| Field | Meaning |
| --- | --- |
| `tool` | Current main-agent tool, with `name` and an optional file basename `target`. |
| `promptTitle` | Title of a blocking extension prompt. The prompt still needs an answer on the PC. |
| `subagents` | Up to 12 rows, active first, then recent terminal rows. Omitted when the provider is unavailable; an empty list means no visible agents. |

A subagent row has `id`, `type`, `state` (`queued`, `running`, `completed`, `stopped`, or `failed`), optional task label `task`, and optional tool-use count `toolUses`. The count does not identify a live child tool. Terminal rows come from the provider's retained records. Glowkin stores no additional subagent history.

Newer bridges also send `includeSubagentSignals: true` on activity socket reads. Extensions emit these optional row fields only with both flags, so older bridges still receive the original shape:

| Field | Meaning |
| --- | --- |
| `stopReason` | `turnLimit` or `cancelled` on a `stopped` row, or `failed` on a `failed` row. Omitted if the cause is unknown. |
| `turnsUsed`, `turnLimit` | Current run's turn count (0–1,000,000) and, when available, its ceiling (1–1,000,000 and at least `turnsUsed`). Omitted on queued rows. |
| `waitingForAnswer` | `true` when a completed child has an answerable question for its parent. The question text is not sent. |

An assistant row may include `outcome` (`limit`, `error`, `aborted`, or `truncated`), even if its `text` is empty. Android renders a short notice. Up to six textless outcomes can accompany the normal history without displacing rows used to confirm sends. All new fields fit within the existing snapshot byte budget. The new fields do not carry raw provider errors, full tool arguments, or child transcripts.

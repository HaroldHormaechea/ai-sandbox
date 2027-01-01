# Pane-signal drift fixtures (UC-97 C1)

Real `tmux capture-pane -p` output captured from a **live Claude Code 2.1.337**
session (the pinned version — `InputInjectionService.PINNED_CLAUDE_VERSION` /
`SandboxDockerfile` `ARG CLAUDE_CODE_VERSION`), blocked on a live, awaiting-answer
prompt. These are the higher-fidelity counterpart to the hand-authored pane
constants in `container-bin/aisandbox-conversation-tail.test.js`: because they are
**verbatim bytes from the real pinned TUI**, the assertions that read them
(`aisandbox-conversation-tail.test.js`) turn **red** if a future Claude Code
version restyles the pending-question / plan-approval chrome out from under
`PENDING_QUESTION_CHROME` / `PLAN_APPROVAL_CHROME` — i.e. they would have caught
the UC-50/UC-97 drift (AC10). LLM-free and CI-runnable.

These were recaptured at the 2.1.169 → 2.1.337 pin bump (UC-97 Phase B). They were
**originally** captured on 2.1.169; the current bytes are a fresh live 2.1.337 capture.

| File | Prompt shape | Expected detection |
|------|--------------|--------------------|
| `single-question.2.1.337.pane.txt` | single-select `AskUserQuestion` (Red/Blue) | `looksLikePendingAskUserQuestion` = **true** (affordance `Type something`/`Chat about this` + `❯`) |
| `multi-question.2.1.337.pane.txt` | multi-question `AskUserQuestion` wizard (Favorite color / Favorite size) | `looksLikePendingAskUserQuestion` = **true** (affordance + wizard tab strip `☐ … ✔ Submit`) |
| `exitplanmode.2.1.337.pane.txt` | `ExitPlanMode` plan-approval prompt | `looksLikePendingPlanApproval` = **true**; `looksLikePendingAskUserQuestion` = **false** (plan approval is explicitly excluded) |
| `exitplanmode-wrapped-80col.2.1.337.pane.txt` | `ExitPlanMode` plan-approval at a genuine **width-80** pane | `looksLikePendingPlanApproval` = **true**; `looksLikePendingAskUserQuestion` = **false** |

## Capture method

Captured live from a real Claude Code **2.1.337** session (host `claude` binary,
authenticated with the operator OAuth token) driven in a `tmux` session, blocked on
each prompt, then `tmux capture-pane -p` at the wedge — the single/multi/exitplanmode
panes at a wide pane, the `*-wrapped-80col` pane at a forced width-80 window
(`window-size manual` + `resize-window -x 80`). The prompts match the wording
`android/gate-live-claude.sh` uses to reliably make Claude call
`AskUserQuestion` / `ExitPlanMode` and block.

## Observed chrome change at 2.1.337 (drift the fixtures made loud)

The `AskUserQuestion` single/multi chrome is UNCHANGED (affordance rows + `❯` +
wizard `Submit`/checkbox strip), so `PENDING_QUESTION_CHROME` needed no retune. The
`ExitPlanMode` **plan-approval** chrome changed cosmetically: the reject option is now
`Tell Claude what to change` (was `No, keep planning`), and the marker
`Would you like to proceed?` now renders on its own short line (on 2.1.169 it was part
of a longer sentence that wrapped at width 80). The detection markers
(`Ready to code?` / `Would you like to proceed?`) are unchanged, so
`PLAN_APPROVAL_CHROME` needed no retune. Because the 2.1.337 marker no longer wraps at
80 cols, the width-robustness (whitespace-flatten) regression is now locked by a
SYNTHETIC wrapped-marker pane in the test rather than by this real fixture.

## Refresh (on a deliberate pin bump — AC9)

When `ARG CLAUDE_CODE_VERSION` is bumped, re-capture these panes from the new
version and re-run `aisandbox-conversation-tail.test.js`. If the chrome moved, the
predicates (and possibly `PENDING_QUESTION_CHROME` / `PLAN_APPROVAL_CHROME`) must be
retuned for the new build before the bump ships — the fixtures make that drift loud.

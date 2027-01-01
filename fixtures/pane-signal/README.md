# Pane-signal drift fixtures (UC-97 C1 + UC-102)

> **UC-102 addendum (readiness-gate predicate fixtures).** The `*.2.1.169.pane.txt`
> files and the UC-102 table below are the real captures that back
> `InputInjectionServiceTest`'s `promptReady` predicate (the spawn-inject readiness
> gate). The original UC-97 `*.2.1.337.pane.txt` files (pending-question /
> plan-approval chrome) still back `aisandbox-conversation-tail.test.js` AND double
> as real AC3 overlay NEGATIVES for the UC-102 predicate. See
> "UC-102 readiness-gate fixtures" at the end of this file.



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

---

## UC-102 readiness-gate fixtures

`InputInjectionService.promptReady(pane)` gates the post-spawn workspace-project
injection. The predicate is **`(a composer footer is present) AND NOT (a blocking
overlay is present)`**, matched case-insensitively on a whitespace-flattened
capture (so an 80-col wrap cannot hide a marker). These fixtures pin that predicate
against **real** captured panes (AC6 — no fabrication), for the two Claude Code
versions in play: the pinned `2.1.337` AND `2.1.169` (still running on live
containers). Both version sets cover the same screens; every footer positive and
every boot/overlay negative is a real capture.

### `*.2.1.337.pane.txt` — real PINNED-version captures

| File | Screen | `promptReady` | Why |
|------|--------|---------------|-----|
| `footer-bypass.2.1.337.pane.txt` | composer ready under `--dangerously-skip-permissions` (`⏵⏵ bypass permissions on (shift+tab to cycle) · ← for agents`) | **true** | bypass footer present, no overlay (AC2) |
| `footer-default.2.1.337.pane.txt` | composer ready without bypass (`⏸ manual mode on · ? for shortcuts`) | **true** | default footer present, no overlay (AC2) |
| `footer-wrapped-80col.2.1.337.pane.txt` | bypass composer at a forced width-80 pane | **true** | footer survives width-80 (AC2) |
| `boot.2.1.337.pane.txt` | splash ("Welcome to Claude Code v2.1.337") | **false** | no composer footer yet (AC3 boot) |
| `onboarding.2.1.337.pane.txt` | first-run theme picker ("Let's get started / Choose the text style") | **false** | no footer; overlay markers present (AC3) |
| `login.2.1.337.pane.txt` | auth-method picker ("Select login method / Claude account with subscription") | **false** | no footer; overlay markers present (AC3) |
| `trust.2.1.337.pane.txt` | trust-folder prompt ("Quick safety check: Is this a project you created or one you trust?") | **false** | no footer (AC3) |
| `single-question.2.1.337.pane.txt` / `multi-question…` / `exitplanmode…` | AskUserQuestion / ExitPlanMode overlays (UC-97 fixtures) | **false** | no footer; overlay affordances present (AC3) |

### `*.2.1.169.pane.txt` — real host-binary captures

| File | Screen | `promptReady` | Why |
|------|--------|---------------|-----|
| `footer-bypass.2.1.169.pane.txt` | composer ready under `--dangerously-skip-permissions` (`⏵⏵ bypass permissions on (shift+tab to cycle) · ← for agents`) | **true** | bypass footer present, no overlay (AC2) |
| `footer-default.2.1.169.pane.txt` | composer ready WITHOUT bypass (`? for shortcuts · ← for agents`) | **true** | default footer present, no overlay (AC2) |
| `footer-wrapped-80col.2.1.169.pane.txt` | bypass composer at a forced width-80 pane | **true** | footer survives width-80 (AC2) |
| `boot.2.1.169.pane.txt` | splash ("Welcome to Claude Code v2.1.169") | **false** | no composer footer yet (AC3 boot) |
| `onboarding.2.1.169.pane.txt` | first-run theme picker ("Let's get started / Choose the text style") | **false** | no footer; overlay markers also present (AC3) |
| `login.2.1.169.pane.txt` | auth-method picker ("Select login method / Claude account with subscription") | **false** | no footer; overlay markers also present (AC3) |
| `trust.2.1.169.pane.txt` | trust-folder prompt ("Quick safety check: Is this a project you created or one you trust?") | **false** | no footer (AC3) |
| `question-bypass.2.1.169.pane.txt` | `AskUserQuestion` sheet under `--dangerously-skip-permissions` | **false** | no footer; overlay affordances ("Type something"/"Chat about this") present (AC3) |

### Capture method (2.1.337)

Captured from a **temporary** `2.1.337` install (`npm install -g --prefix
/tmp/claude-337 @anthropic-ai/claude-code@2.1.337`, deleted afterward — nothing
left on disk), driven in a **separate** `tmux` socket (never the `main` session):

- **Unauthenticated screens** (`boot`, `onboarding`, `login`) — a FRESH empty
  `CLAUDE_CONFIG_DIR` under `--dangerously-skip-permissions`; captured at the boot
  frame, the theme picker, then (after Enter) the login picker. No login performed.
- **`trust`** + **composer footers** — an ISOLATED COPY of the operator config via
  `CLAUDE_CONFIG_DIR` (so the newer binary can NOT migrate the shared `~/.claude`),
  in an untrusted throwaway folder. On 2.1.337 the trust default is "No, exit", so
  the capture arrows Down then Enter to trust → composer. `footer-default` is the
  `⏸ manual mode on · ? for shortcuts` footer (one shift+tab from the launch mode);
  `footer-wrapped-80col` forced width-80. These panes show the COMPACT header (no
  welcome-back banner), so they carry no operator PII.

### Capture method (2.1.169)

Captured from the **host** `claude` binary (`2.1.169` — the version still on the
running containers), driven in an **isolated** `tmux` socket, **nothing installed**:

- **Unauthenticated screens** (`boot`, `onboarding`, `login`) — launched with a
  FRESH empty `$HOME` under `--dangerously-skip-permissions`; captured at the boot
  frame, the first-run theme picker, and (after accepting the theme) the login
  picker. No network / auth needed.
- **`trust`** and the **composer footers** (`footer-bypass`, `footer-default`,
  `footer-wrapped-80col`) and **`question-bypass`** — launched with an ISOLATED
  COPY of the operator `~/.claude` (credentials + onboarding inherited, writes
  isolated to a throwaway dir), in an untrusted throwaway project folder. `trust`
  is the first screen; pressing Enter trusts the folder and lands on the composer
  (footer). `footer-wrapped-80col` forced width-80 via `resize-window -x 80`.
  `question-bypass` was produced by submitting a prompt that makes Claude call
  `AskUserQuestion` and capturing while it blocks on the sheet.

  **PII note:** a 2.1.169 authed composer always renders a "Welcome back <name>"
  banner tied to the account, so the `footer-bypass`/`footer-default`/
  `footer-wrapped-80col`/`question-bypass` `2.1.169` panes had exactly two banner
  identity lines REDACTED to neutral placeholders (`Operator` /
  `operator@example.com`). This is the ONLY edit to these captures — the tested
  signal (footer markers, overlay affordance rows, composer chrome) is byte-verbatim.
  The `2.1.337` panes needed no redaction (compact header).

### Finding — the NOT-overlay guard is defensive, not load-bearing (on real captures)

On EVERY real overlay capture available (the `2.1.169` trust/login/onboarding/
question panes AND the repo's `2.1.337` question/exitplanmode panes), the composer
footer (`for shortcuts` / `bypass permissions on`) is **ABSENT** — the overlay
replaces the footer rather than rendering over/under it. So `promptReady` already
returns **false** on those screens by FOOTER-ABSENCE; the `BLOCKING_OVERLAY_MARKERS`
guard is a belt-and-suspenders defense that never actually fires on these captures.
The guard is harmless and correct (verified: none of its fragments appear on the
genuine composer-ready screens), but the premise that "the bypass footer persists
underneath the overlays" is **not** borne out by any real capture obtained. If a
future pinned build DOES render the footer under an overlay, the guard becomes
load-bearing — and its per-version marker wording must then be re-verified (note:
the `2.1.169` trust screen reads "Quick safety check…", not the guard's
`"do you trust the files"` fragment).

Also note: the `"do you trust the files"` fragment in `BLOCKING_OVERLAY_MARKERS`
matches NEITHER real trust screen (2.1.337 nor 2.1.169) — both read "Quick safety
check: Is this a project you created or one you trust?". It is a **dead marker**
today (harmless, because the trust screen carries no footer and is already rejected
by footer-absence). `InputInjectionServiceTest` pins this reality so it fails loudly
if a future build makes the footer persist under the trust overlay.

### AC9 finding — does Claude set `CLAUDE_PID` natively?

Measured directly via `/proc/<pid>/{environ,cmdline}`:

- **2.1.169 — NO.** A 2.1.169 `claude` launched with `CLAUDE_PID` unset exposes no
  `CLAUDE_PID` to the commands it runs. The entrypoint export is **load-bearing** here.
- **2.1.337 — YES.** A command run by 2.1.337 (`printf '%s' "$CLAUDE_PID"`) prints the
  session's own `claude` PID — 2.1.337 injects `CLAUDE_PID` into the environment of the
  shell commands it spawns (it is NOT in claude's own process environ; it is added
  per-command), and the value is the real `claude` PID. So `check-bypass-permissions.sh`
  works natively on 2.1.337. The entrypoint export is harmless/redundant there (both
  resolve to the same `claude` PID) and remains required for 2.1.169.

The entrypoint's `sh -c 'exec env CLAUDE_PID=$$ claude --session-id "$1"
--dangerously-skip-permissions' _ "$cid"` line was validated live against the real
2.1.337 binary (no container): `CLAUDE_PID` == the real `claude` PID, and
`/proc/<pid>/cmdline` stays byte-identical (`claude --session-id <cid>
--dangerously-skip-permissions`, no `env`/`CLAUDE_PID` argv token).

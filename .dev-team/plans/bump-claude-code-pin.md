---
plan_for: (free-form task)
work_branch: feat/bump-claude-code-pin
team: ai-sandbox
approved: 2026-12-08
---

# Approved implementation plan — UC-97 Claude Code pin bump 2.1.169 → X

> Analyst↔Challenger approved (round 2 of 6). Transcribed verbatim by the orchestrator.

## Target version & fallback
- **X = 2.1.337** (first attempt; verified live on npm as both installable and the `latest` dist-tag; 2.1.169 still exists).
- **Fallback (UC-97 policy step 3):** if the pane chrome / keystroke walk drifted under 2.1.337 such that the UC-85 gate can't be re-greened even after a reasonable retune, fall back to the **next-newest gate-passing version descending** (2.1.336, 2.1.335, …) and reconcile ALL pins to that version. Never "just bump the constant".

## Pin locations that MUST move in lock-step — SIX, not five (the task's named 5 omit the Android pin)
(a) `SandboxDockerfile:39` → `ARG CLAUDE_CODE_VERSION=2.1.169` (install line :97 uses `@${CLAUDE_CODE_VERSION}`, interpolated — stays).
(b) `server/src/main/java/com/aisandbox/server/stream/service/InputInjectionService.java:60` → `PINNED_CLAUDE_VERSION = "2.1.169"`.
(c) `container-bin/aisandbox-conversation-tail:1461` (`PENDING_QUESTION_CHROME.pinnedClaudeVersion`) **and** `:1531` (`PLAN_APPROVAL_CHROME.pinnedClaudeVersion` — note actual name, not `PENDING_PLAN_APPROVAL_CHROME`).
(d) `server/CONVERSATION_PROTOCOL.md` prose — pin refs :349, :474, plus pinned-build behavioural prose :83, :105, :151.
(e) `PROJECT_BRIEF.md:13` frontmatter `stack.versions.claude_code` + pin prose :167, :214 (that field + those two refs only — no other frontmatter churn).
(f) **[6th pin, policy-omitted]** `android/src/main/kotlin/com/aisandbox/android/terminal/ClaudeTuiPin.kt:21` → `PINNED_CLAUDE_VERSION = "2.1.169"` (UC-99; javadoc demands server-pin lock-step). Also mandatory: `android/src/main/kotlin/com/aisandbox/android/terminal/PendingInputReader.kt:27` (MAIN source; javadoc self-claims lock-step).

## Lock-step tests
- `SandboxDockerfileContractTest` — pure drift anchor, NO literal; reads `InputInjectionService.PINNED_CLAUDE_VERSION` and asserts ARG==constant, install `@${CLAUDE_CODE_VERSION}`, never `@latest`. Auto-green iff (a)+(b) move together. No edit.
- `container-bin/aisandbox-conversation-tail.test.js` — DOES need edits: :1568 hard-asserts `pinnedClaudeVersion==='2.1.169'`→X; the four `readPaneFixture` reads (:1586-1588, :1627) point at version-named fixtures and re-point ONLY as part of a genuine recapture (see gate). ⚠ This .test.js is under `container-bin/` → NOT in the brief's `paths.test` globs → it's PRODUCTION / developer-owned.
- `{@value …PINNED_CLAUDE_VERSION}` javadoc tags (InputInjectionService + its test :47/:289) auto-render to X — zero edits.

## Fixtures (production-side) — recapture + rename, FOUR not three
`fixtures/pane-signal/{single-question,multi-question,exitplanmode,exitplanmode-wrapped-80col}.2.1.169.pane.txt` + `README.md` (:3,16,17,18,23). Recapture verbatim from a live Claude-X tmux session; rename `*.<X>.pane.txt`.

## Every other 2.1.169 ref, classified
- MUST NOT change (historical/provenance): all `2.1.159` refs (incl. `ConversationEventMapper.java:21` "originally captured on 2.1.159", `ConversationEventMapperTest.java:16`); use-case/plan records `use-cases/50,55,97`, `use-cases/plans/97,98`, `.dev-team/plans/fix-project-select-tmux-input.md`.
- SHOULD move to X (consistency): `README.md:248`; production-code pinned-build comments `ConversationEventMapper.java:19`, `SessionConversationHandler.java:328`, `ConversationServerMessage.java:226`, `TranscriptTailService.java:119`, `InputInjectionService.java:313,375`, `aisandbox-conversation-tail:1452,2105`; live-leg comments `gate-live-claude.sh:59,333,376` (gate.sh has no literal — `GATE_CLAUDE_VERSION` auto-parses the ARG).
- Test comments (historical "verified live on 2.1.169"): `InputInjectionServiceTest.java:179,222,382,439`, `ConversationControllerTest.kt:499`, `LivePendingQuestionRenderTest.kt:32,145` — update to X once QA re-verifies the walk on X. `PendingInputReaderTest.kt` has NO version literal → nothing to change there.

## Plan — TWO PHASES WITH A BINDING HARD GATE
**Phase A (certifiable in this worktree, static/deterministic):** move the six pins + the JS lock-step assertion + brief/CONVERSATION_PROTOCOL/README/production-comments to X; run `./gradlew :server:test` (SandboxDockerfileContractTest + InputInjectionServiceTest + ConversationEventMapperTest green — proves ARG==constant lock-step).

**HARD GATE — the bump is NOT done until Phase B passes. Binding rules for developer/QA:**
1. The pin edits MUST NOT be marked done / committed-as-complete / task flipped to done without a re-greened UC-85 gate against a **live Claude-X**. Constant-only + "done" violates UC-97 policy step 3 and ships an un-gated pin.
2. Fixtures MUST be recaptured VERBATIM from a live Claude-X session. **Renaming the existing 2.1.169 bytes to `*.<X>.pane.txt` to force the node C1 suite green is FORBIDDEN (Critical anti-pattern)** — it falsifies the drift guard. The `readPaneFixture` re-point happens only inside a genuine recapture.
3. **STOP rule:** if no live Claude-X + KVM emulator + mTLS server is available this run, STOP after Phase A, do NOT recapture-by-rename, do NOT mark task #1/#2/#3 or the bump done, and **escalate to the user** that the bump is **un-gated pending live recapture + UC-85 re-green on Claude-X**, listing the remaining work. Partial static edits may be committed on the work branch ONLY with an explicit "un-gated, do-not-release" caveat in the PR/plan.

**Phase B (needs live Claude-X + emulator):** recapture 4 fixtures; re-point 4 test reads; `node --test container-bin/aisandbox-conversation-tail.test.js` green (incl. 80-col wrap + `pinnedClaudeVersion===X`); `android/gate.sh` deterministic (replay) leg green (replay fixtures are version-agnostic — no recapture); `gate-live-claude.sh` C2 leg green with `GATE_LIVE_REQUIRED=1` (hard-fail on unavailability). Then `docker compose build` so the pin reaches deployments. Fall back to next-newest gate-passing version if 2.1.337 can't be re-greened.

## Files Affected
**Production (developer):** `SandboxDockerfile`; `InputInjectionService.java`; `ClaudeTuiPin.kt`; `PendingInputReader.kt`; `container-bin/aisandbox-conversation-tail`; `container-bin/aisandbox-conversation-tail.test.js` (prod-path per brief); `fixtures/pane-signal/*` (4 fixtures + README); `server/CONVERSATION_PROTOCOL.md`; `PROJECT_BRIEF.md`; `README.md`; comment-only: `ConversationEventMapper.java`, `SessionConversationHandler.java`, `ConversationServerMessage.java`, `TranscriptTailService.java`, `gate-live-claude.sh`, `gate.sh`.
**Test (qa):** `SandboxDockerfileContractTest.java` (run, no edit — anchor); `InputInjectionServiceTest.java` (run; `{@value}` auto; optional comment refresh); `ConversationEventMapperTest.java` (run); `ConversationControllerTest.kt` (run; optional comment refresh); `LivePendingQuestionRenderTest.kt` (live C2 on-device suite).

## Risks
- R1 (Critical): truthful recapture + live drift-guard require live Claude-X + emulator + mTLS server not present here → the HARD GATE/STOP rule above governs. Static+gradle passing is necessary but NOT sufficient to certify the bump.
- R2 (Major): 2.1.337 is 168 patches ahead of 2.1.169 — real TUI drift plausible; budget for chrome-regex + keystroke-walk retuning or descending fallback.
- R3 (Major): no test couples `ClaudeTuiPin.kt` to the server pin — missing the 6th pin desyncs Android silently (optional future hardening: a cross-pin lock-step test).
- R4/R5 (Minor): `PLAN_APPROVAL_CHROME.pinnedClaudeVersion` (:1531) is untested → developer must verify that edit explicitly; replay fixtures are version-agnostic so no recapture, but QA should sanity-check mapper tests stay green.
- Profiles: java-server-architecture not engaged (no layering/DTO/boundary touched); call-graph tool unavailable this session → ripgrep used for blast radius (acceptable per orchestration note). No profile conflict.

## Challenger final verdict
APPROVE (round 2 of 6). All six lock-step pins verified against the worktree; both forced Major issues (binding hard gate replacing a linear do-list; reclassification of the `PendingInputReader.kt:27` production comment into developer scope) resolved. Top execution risk: Phase B (fixture recapture + live UC-85 C2 gate) is not runnable without a live Claude-X session + KVM emulator + mTLS server — expect a STOP-and-escalate after Phase A if that infrastructure is absent this run.

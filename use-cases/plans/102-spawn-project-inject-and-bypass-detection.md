---
plan_for: use-cases/102-spawn-project-inject-and-bypass-detection.md
work_branch: feat/uc-102-spawn-project-inject-and-bypass-detection
team: ai-sandbox-uc-102
approved: 2027-01-01
---

# UC-102 Implementation Plan — approved by challenger after 1 revision (2 Major + 2 Minor resolved)

Active profile: `profile-java-server-architecture` (respected throughout). All paths absolute
inside TARGET_DIR = `/workspace/ai-sandbox-uc-102-spawn-project-inject-and-bypass-detection`.
Run limits: local commits on the work branch only — no push, no PR, no tag/release.

## Analysis

Two defects, both from Claude Code TUI/runtime drift, fixed together.

**Problem 1 — workspace-project message never delivered + false-positive audit.**
- `server/src/main/java/com/aisandbox/server/stream/service/InputInjectionService.java`: `PROMPT_READY_MARKER = "for shortcuts"` (line 79), checked by `promptReady()`/`paneContains()` (lines 572-586). `injectSpawnPrompt` (199-219) does gate→type→confirm→exactly-one-Enter and returns `SpawnInjectOutcome` — the choreography is correct; only the marker is wrong. `--dangerously-skip-permissions` renders footer `⏵⏵ bypass permissions on (shift+tab to cycle) · ← for agents`, never "for shortcuts" → gate always times out → nothing injected.
- The false "ok" is in the **sessions** domain, NOT ConversationFacade: `SpawnPromptInjector.inject` returns **void**, so `SessionFacade.runWorkspaceProjectInjection` (sessions/facade/SessionFacade.java, lines 368-408) logs `SESSION_WORKSPACE_INJECT="ok"` unconditionally after the void call (line 399-400). `ConversationFacade.inject` (stream/facade/ConversationFacade.java 363-373) already audits `CONVERSATION_INPUT` truthfully. The message uses the bare folder `name()`, not an absolute path.

**Problem 2 — bypass-permissions undetectable.**
- `SandboxDockerfile` apt install (lines 61-64) has no `procps` → `ps`/`pgrep` absent → legacy `ps aux | grep -q "[c]laude.*dangerously-skip-permissions"` always OFF.
- `entrypoint.sh` launch loop (lines 294-295) runs `claude --session-id "$cid" --dangerously-skip-permissions` with no `CLAUDE_PID` export; 2.1.169 doesn't set it → `check-bypass-permissions.sh` (`/proc/$CLAUDE_PID/cmdline`) OFF.

**CRITICAL PREREQUISITE (verified by both analyst and challenger):** this worktree branch is exactly 4 commits behind origin/main and 0 ahead. origin/main already merged the Claude Code pin bump 2.1.169→2.1.337 (commits 0217b79/6b55975/68c2337), with `ARG CLAUDE_CODE_VERSION=2.1.337`, `PINNED_CLAUDE_VERSION="2.1.337"`, brief=2.1.337, and recaptured `fixtures/pane-signal/*.2.1.337.pane.txt` — yet `PROMPT_READY_MARKER` is STILL "for shortcuts" there, so the readiness bug is unfixed on origin/main. **Step 0 of implementation MUST integrate origin/main (rebase/merge) so the run is based on 2.1.337 + its fixtures**, rather than hand-bumping the (UC-85-gated, already-upstream) pin inside this UC.

## Proposed Solution

**Step 0 (prerequisite):** integrate origin/main into the work branch. Re-run the `SandboxDockerfileContractTest` lockstep test afterward (ARG must equal PINNED_CLAUDE_VERSION = 2.1.337). Local commits only — no push/PR/tag.

**Production code (developer):**
1. `server/src/main/java/com/aisandbox/server/stream/service/InputInjectionService.java` — replace the single `PROMPT_READY_MARKER` substring with a composer-ready predicate: `promptReady(pane) == (composer-ready footer present) AND NOT (blocking-overlay present)`. Positive footers: default (`for shortcuts`) AND bypass (stable fragment of `⏵⏵ bypass permissions on … ← for agents`), matched on the existing whitespace-flattened/case-folded capture (tolerates 80-col wrap → AC2). **The NOT-overlay guard is load-bearing** (AC3): because spawned sessions always run bypass, the bypass footer persists *under* a trust/login/onboarding/question/boot overlay, so a positive-only match would wrongly fire TRUE on those screens — the overlay negatives are what prevent it. Keep it a substring/affordance check (off the Node pane-parser pin surface). Pin to PINNED_CLAUDE_VERSION (2.1.337). Choreography/`SpawnInjectOutcome`/`typeMultiline`/exactly-one-Enter unchanged.
2. `server/src/main/java/com/aisandbox/server/sessions/SpawnPromptInjector.java` — change `inject(...)` to RETURN the outcome (not void). Define a **sessions-domain outcome enum** here (SUBMITTED/PROMPT_NOT_READY/TYPE_NOT_CONFIRMED); do NOT reference stream's `SpawnInjectOutcome` (keeps stream→sessions acyclic per the interface's DI-seam contract).
3. `server/src/main/java/com/aisandbox/server/stream/facade/ConversationFacade.java` — map stream's `SpawnInjectOutcome` to the sessions enum and return it; keep the truthful `CONVERSATION_INPUT` audit.
4. `server/src/main/java/com/aisandbox/server/sessions/facade/SessionFacade.java` — log `SESSION_WORKSPACE_INJECT="ok"` ONLY when the returned outcome is SUBMITTED, else a failure outcome (`prompt-not-ready`/`type-not-confirmed`) (AC5); keep existing skip/fail branches. Change the injected string (AC4) to exactly `We will work in the project /workspace/<folder>.` (developer confirms the in-container mount path of a selected workspace project; entrypoint session root is `/workspace`, WorkspaceProject.name() is the folder simple name).
5. `entrypoint.sh` (launch loop 294-295) — export `CLAUDE_PID` = the session's own claude PID via a per-iteration self-exec subshell: `sh -c 'exec env CLAUDE_PID=$$ claude --session-id "$1" --dangerously-skip-permissions' _ "$cid"`. `$$` is the subshell PID; exec env→env→claude all keep that PID; `env VAR=…` is an env assignment (not an argv token) so `/proc/<pid>/cmdline` stays byte-identical → `ps` grep, `--session-id`, and `aisandbox-conversation-tail` parsing unaffected (AC11). Per-iteration → never stale across the restart loop. Developer MUST first determine empirically whether 2.1.337 sets CLAUDE_PID natively and record the finding in PLAN_FILE + commit (AC9).
6. `SandboxDockerfile` (apt install 61-64) — add `procps` (AC8).
7. **NOT edited (flag):** `check-bypass-permissions.sh` and the legacy `ps` check live in project-builder tooling under SESSION_DIR (off-limits). AC10 is satisfied by fixing the container ENV (procps + CLAUDE_PID); the container-verification replicates/invokes both checks in-container, never edits host tooling. Also NOT edited: `use-cases/98-*.md` and its plan (immutable use-case records — write-ownership rule); the UC-98 message-contract single source of truth is the code + tests below.

**Test code (qa):**
- `server/src/test/java/com/aisandbox/server/stream/service/InputInjectionServiceTest.java` — update the marker-equals-"for shortcuts" assertion (~line 931); add predicate tests driven by REAL captured fixtures: positives (bypass/default/wrapped footer) → TRUE; negatives (bypass-ON boot/trust/login/onboarding/question) → FALSE. Keep gate/type/confirm/submit argv-ordering tests green.
- `fixtures/pane-signal/` + `README.md` — add real captures per a stated per-version MANDATORY matrix. **2.1.337 (full set, from the AC12 image):** footer-bypass, footer-default, footer-wrapped-80col, boot, trust, login, onboarding, bypass-on question sheet. **2.1.169 (from a throwaway `@2.1.169` capture container, discarded; nothing on host):** footer-bypass + ≥1 bypass-on AC3 negative, rest captured-if-reachable else documented-reused. No fabrication (AC6). ALL AC3 negatives captured under `--dangerously-skip-permissions`.
- `server/src/test/java/com/aisandbox/server/stream/facade/ConversationFacadeSpawnInjectTest.java` — adapt to `inject` returning the outcome.
- `server/src/test/java/com/aisandbox/server/sessions/facade/SessionFacadeWorkspaceInjectTest.java` — assert `ok` only on SUBMITTED + failure outcome otherwise; assert the `/workspace/<folder>` message; keep AC3(None→nothing)/AC10(stale→skip).
- `server/src/test/java/com/aisandbox/server/release/SandboxDockerfileContractTest.java` — assert an apt line contains `procps`.
- New entrypoint contract test (none exists) over `entrypoint.sh`: asserts the loop exports `CLAUDE_PID`, still passes `--session-id`, preserves restart/detach/clear.
- `container-bin/aisandbox-conversation-tail.test.js` — regression: claude cmdline still parsed (identity + `--session-id`) under the wrapped launch.
- **Real-container verification (AC12)** — new `server/ci/real-docker-uc102-*.sh` (mirrors `server/ci/real-docker-uc91-isolation.sh` + env-gated Gradle `Exec` task): builds the image; in a real container asserts (a) `ps`/`pgrep` present + usable as 997:0; (b) `CLAUDE_PID` resolves, `/proc/$CLAUDE_PID/cmdline` has `--dangerously-skip-permissions`; (c) legacy ps-grep ON; (d) `/proc/$CLAUDE_PID/cmdline` check ON; (e) spawn WITH project delivers+submits the `/workspace/<folder>` message, present in the agent transcript; (f) spawn with NO project injects nothing (AC7); (g) with bypass on, an overlay (question/trust) fires NO injection (live AC3). Nothing installed on host.

## Files Affected
**Production (developer):** InputInjectionService.java, SpawnPromptInjector.java, ConversationFacade.java, SessionFacade.java (+ javadoc string refs in AuditAction.java, ApiDtos.java), entrypoint.sh, SandboxDockerfile.
**Test (qa):** InputInjectionServiceTest.java, SessionFacadeWorkspaceInjectTest.java, ConversationFacadeSpawnInjectTest.java, SandboxDockerfileContractTest.java, new entrypoint contract test, container-bin/aisandbox-conversation-tail.test.js, fixtures/pane-signal/* + README.md, new server/ci/real-docker-uc102-*.sh + Gradle task.

## Risks & Considerations
- **Branch behind origin/main** — integrate first (Step 0), else AC6 unsatisfiable and collision with the merged pin. Re-run lockstep contract test after.
- **UC-98 contract change (AC4)** — message goes folder-name → `/workspace/<folder>`; update code+tests (not the immutable UC-98 .md).
- **Brittle pane scraping (AC2/AC3)** — pin exact footer shape with 2.1.337 fixtures so a future bump fails loudly; the NOT-overlay guard is load-bearing for AC3.
- **Helper/subagent PID (AC9)** — self-referential per-iteration export; every in-container claude runs bypass, so even a subagent reading the parent PID answers ON (no wrong answer).
- **procps under 997:0 / hidepid (AC8)** — container verification confirms ps/pgrep not blocked.
- **Two-version support (AC6)** — matcher+fixtures cover 2.1.337 AND 2.1.169.
- **Profile** — facade→port (no repo call), sessions-domain enum keeps stream→sessions acyclic, no @Transactional on services, no API-DTO leak, no build-dependency version change. No brief conflict.

## Challenger verdict — APPROVED (after 1 revision round)

Verified the analyst's proposal against source — all claims accurate. Requested revision on 2 Majors + 2 Minors; all four resolved and re-verified. Confirmed against flagged risk areas:
- (a) Readiness gate predicate `composer-footer present AND NOT blocking-overlay present`, AC3 negatives captured bypass-ON (load-bearing); recognizes real bypass + default + 80-col-wrapped footers, rejects boot/trust/login/onboarding/question; at-most-one-Enter preserved.
- (b) `SESSION_WORKSPACE_INJECT` can no longer be `ok` without a real submit (outcome enum; `ok` only on SUBMITTED).
- (c) `CLAUDE_PID` via `sh -c 'exec env CLAUDE_PID=$$ claude …'` — self-referential, per-launch, cmdline byte-identical; subagents still answer ON. Developer records whether 2.1.337 sets it natively (AC9).
- (d) Entrypoint restart loop, `--session-id`, `aisandbox-conversation-tail` parsing preserved.
- (e) Both 2.1.169 and pinned 2.1.337 fixtures covered — real captures only, no fabrication.
- (f) AC12 real built-image container verification included + a live AC3 overlay assertion.

All 12 ACs mapped, profile-compliant. Carry-in for implementation: re-run the SandboxDockerfile lockstep contract test after integrating origin/main; keep local-commits-only (no push/PR/tag).

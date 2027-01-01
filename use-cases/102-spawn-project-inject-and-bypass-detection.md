# Use Case 102: Spawned sessions are never told their project, and cannot detect bypass permissions

## Summary
Two defects in the spawn path are fixed together because both are rooted in Claude Code TUI/runtime drift on the pinned version. **Problem 1 — the workspace-project message (UC-98) is never delivered.** `SessionFacade` schedules `We will work in the project <folder>.` after a spawn carrying `workspaceProject`, and `InputInjectionService.injectSpawnPrompt` waits up to 30 s for `PROMPT_READY_MARKER = "for shortcuts"` to appear in the pane before injecting. But the entrypoint launches `claude` with `--dangerously-skip-permissions`, whose footer reads `⏵⏵ bypass permissions on (shift+tab to cycle) · ← for agents` and never contains `for shortcuts`, so every attempt times out ("spawn-inject gate timed out (prompt-not-ready); injecting nothing" — observed live on sessions 23, 24, 25, 27) and nothing is injected, while the `session_workspace_inject` audit event is nonetheless logged with outcome `ok` — a false positive. **Problem 2 — sessions cannot tell bypass permissions is on.** The image ships without `ps`/`pgrep` (`procps` absent), so project-builder's legacy `ps aux | grep -q "[c]laude.*dangerously-skip-permissions"` check always answers OFF; its newer `check-bypass-permissions.sh` reads `/proc/$CLAUDE_PID/cmdline`, but Claude Code 2.1.169 does not set `CLAUDE_PID` (verified live), so it also answers OFF. The fix teaches the readiness gate to recognise the real bypass-permissions footer (and the default footer, including when a narrow pane wraps it) without firing on boot/trust/login/onboarding/question screens, makes the injected message carry the absolute folder path, makes the audit outcome truthful, installs `procps`, and guarantees `CLAUDE_PID` resolves to the session's own `claude` process — all verified in a freshly built image running in a real container, not only via unit tests. Touches `InputInjectionService` and its `PROMPT_READY_MARKER`/gate logic, `SessionFacade` message construction, the audit-event emitter, the container entrypoint launch loop, the `SandboxDockerfile`, `check-bypass-permissions.sh`, and `aisandbox-conversation-tail`. Relates to UC-98 (the injection feature this repairs), UC-97 (Claude Code pin), UC-95/UC-96 (spawn readiness gate), and UC-94 (spawn infra).

## Acceptance Criteria

### Problem 1 — project message delivery
1. Spawning a session with a workspace project selected delivers the message **exactly once**, **submitted** (Enter pressed), and the spawned agent's transcript contains it. The existing **at-most-one-Enter** guarantee is preserved.
2. The readiness check recognises the **real bypass-permissions footer** (`⏵⏵ bypass permissions on (shift+tab to cycle) · ← for agents`) **as well as** the default footer (`for shortcuts`), **including when a narrow pane wraps the footer** across lines.
3. The readiness check does **not** fire during boot, nor on the trust / login / onboarding screens, nor on a question sheet — it only signals ready on a genuine composer-ready prompt.
4. The injected message names the **absolute folder** — `/workspace/<folder>` — not just the folder name.
5. The `session_workspace_inject` audit event records the **real outcome**: it is **never** logged as `ok` unless the message was actually submitted. A gate timeout / not-ready path logs a failure outcome, not `ok`.
6. Unit tests assert the readiness check against **real captured pane text** for the **pinned** Claude Code version (`origin/main` pins `2.1.337`), and also keep `2.1.169` working (the version still on the running containers). Captured fixtures include the bypass-permissions footer, the default footer, the narrow-pane wrapped footer, and at least one boot/trust/login/onboarding/question screen that must **not** be treated as ready.
7. With **no** project selected, spawn behaviour is **unchanged** (no message injected, no regression to UC-98's "None" default).

### Problem 2 — bypass-permissions detection
8. `ps` and `pgrep` are available in **every** session and work when run as the arbitrary host uid the container runs as (`997:0`).
9. `CLAUDE_PID` holds the PID of the **session's own** `claude` process for commands the agent runs. If the pinned Claude Code version does not set it natively, the entrypoint's launch loop exports it just before `exec`'ing `claude`. Helper/subagents must **not** inherit a wrong PID that yields a wrong ON/OFF answer.
10. **Both** forms of the project-builder check report **ON** in a spawned session: the legacy `ps aux | grep -q "[c]laude.*dangerously-skip-permissions"` form **and** the `check-bypass-permissions.sh` (`/proc/$CLAUDE_PID/cmdline`) form.
11. The entrypoint **restart loop**, `--session-id` handling, and everything that parses the `claude` command line (notably `aisandbox-conversation-tail`) keep working unchanged.

### Verification
12. The fix is proven by **building the image and exercising both problems in a real container** of that image — project message delivered + submitted + in transcript, and both bypass checks reporting ON — not only by unit tests. Nothing is installed on the host server to achieve this.

## Potential Pitfalls & Open Questions
- **Open question (to resolve during implementation)** — Does Claude Code `2.1.337` set `CLAUDE_PID` natively? AC9 requires checking the pinned version first; the entrypoint export is the fallback only if it does not. Record the finding.
- **Open question** — Exact footer/boot/trust/login/onboarding/question pane text for `2.1.337` must be **captured from the pinned version** (AC6). The strings quoted here are from live observation on `2.1.169`; the `2.1.337` equivalents may differ and must be captured, not assumed.
- **Risk (UC-98 contract change)** — AC4 changes the injected message from UC-98's `We will work in the project {folder}.` (folder name) to an **absolute path** form. The developer must update UC-98's behaviour/fixtures accordingly rather than leaving two conflicting specs.
- **Risk (brittle pane scraping)** — Like UC-97/UC-50, the readiness signal scrapes the Claude Code TUI and is version-pinned; prefer the most stable affordance and pin its shape with the captured fixtures so a future bump fails loudly rather than silently reverting to "inject nothing".
- **Edge case (helper/subagent PID)** — A globally exported `CLAUDE_PID` could leak the root session's PID to helper agents or be stale after the entrypoint restart loop re-`exec`s `claude`; AC9 forbids a wrong-PID answer, so the export must be re-derived per launch and scoped so subagents don't read a stale value.
- **Edge case (narrow-pane wrap)** — The footer can wrap across lines on a narrow pane (AC2); the matcher must tolerate whitespace/line-break insertion rather than requiring the footer on a single contiguous line.
- **Risk (procps as root-uid)** — `procps` must function under the container's arbitrary `997:0` uid and within the session's `/proc` view (AC8); confirm `ps`/`pgrep` are not blocked by a hidepid mount or similar.
- **Assumption** — The running containers are `2.1.169` while `origin/main` pins `2.1.337`; both must keep working (AC6), so fixtures and matchers cover both versions rather than only the pinned one.

## Verification Addendum (found during implementation)
- **Addition (build freeze → base image moved to node:22)** — While building the image on the server to prove this fix, `npm install -g @anthropic-ai/claude-code@2.1.337` froze during `docker build`. Measured on the live server with minimal `FROM <image>; RUN npm install …` builds:
  - **node:20-bookworm-slim (npm 10.8.2), inside `docker build`:** froze **every** run — fetched the ~1 MB package metadata and never started the ~200 MB download; npm ignored SIGTERM (needed a `-k` SIGKILL). It **also froze with `UV_USE_IO_URING=0` and with `--network=host`**, and **retrying re-froze at the same point**, so retry alone does not fix it.
  - **Same command via `docker run` on the same image:** worked normally (4–31 s).
  - **node:22-bookworm-slim (npm 10.9.9), inside `docker build`:** succeeded in ~4 s (2/2). Claude Code 2.1.337 declares `node >=22` anyway.
  - The exact Node 20 / npm 10.8.2 defect is **not identified** (no invented cause).
  The **primary fix** is moving the default base image to `node:22-bookworm-slim` (`SandboxDockerfile` `ARG BASE_IMAGE`, and every other place it is set or assumed — compose is unaffected, CI's `setup-node` moved to 22, brief/README/docs/container-bin comments updated; old use cases left as-is). As a **second line of defence**, the install is still wrapped in a hard per-attempt `timeout -k` + a bounded retry loop (default **4 × 120 s**, overridable via `NPM_INSTALL_*`, under the server's 1800 s cap) that cleans the npm cache between attempts and fails the build (`set -eu` + explicit `exit 1`) if every attempt fails; the same stall/retry limits (`--retry`, `--connect-timeout`, `--speed-limit`/`--speed-time`) were added to the curl fetches in that layer, and the gitleaks download was de-piped to a temp file (the RUN shell is `/bin/sh`/dash — no `pipefail`, so `curl | tar` would hide a curl failure). Covered by `server/src/test/e2e/uc102-npm-install-retry-unit.sh` (retry logic against fake hang/fail npm) and `SandboxDockerfileContractTest` (base-image + construct drift guards). Added directly during verification, outside the dev-team flow.

## Original Description
> TITLE: Bugfix - spawned sessions are never told their project, and cannot detect bypass permissions
>
> PROBLEM 1 - project message never delivered. SessionFacade schedules "We will work in the project <folder>." after a spawn with workspaceProject. InputInjectionService.injectSpawnPrompt waits up to 30 s for PROMPT_READY_MARKER = "for shortcuts" in the pane. The entrypoint launches claude with --dangerously-skip-permissions, whose footer reads "⏵⏵ bypass permissions on (shift+tab to cycle) · ← for agents" and never contains "for shortcuts". Seen on the live server: every logged attempt (sessions 23, 24, 25, 27) ended in "spawn-inject gate timed out (prompt-not-ready); injecting nothing". In the same run the audit event session_workspace_inject was logged with outcome "ok", which is false.
> Acceptance:
> - Spawning with a project delivers the message exactly once, submitted, and the agent's transcript contains it.
> - The ready check recognises the real bypass-permissions prompt as well as the default footer, also when a narrow pane wraps the footer, and does not fire during boot, on the trust/login/onboarding screens or on a question sheet. The existing at-most-one-Enter guarantee stays.
> - The message tells the agent the absolute folder (/workspace/<folder>), not just a name.
> - session_workspace_inject records the real outcome: never "ok" unless the message was submitted.
> - Unit tests use real captured pane text for the pinned Claude Code version. Note: origin/main pins 2.1.337 while the running containers still have 2.1.169, so capture the footer from the pinned version and keep 2.1.169 working too.
> - No project selected: behaviour unchanged.
>
> PROBLEM 2 - sessions cannot tell that bypass permissions is on. The image has no ps (procps is not installed). project-builder's older check is `ps aux | grep -q "[c]laude.*dangerously-skip-permissions"`, which therefore always answers OFF. Its newer check-bypass-permissions.sh reads /proc/$CLAUDE_PID/cmdline, but Claude Code 2.1.169 does not set CLAUDE_PID (verified in a live session), so it also answers OFF. Check whether 2.1.337 sets it.
> Acceptance:
> - ps and pgrep work in every session, run as the arbitrary host uid (997:0).
> - CLAUDE_PID holds the PID of the session's own claude process for commands the agent runs. One idea: export it in the entrypoint's launch loop just before exec'ing claude, if the pinned version does not set it. Helper agents must not be left with a wrong PID that gives a wrong answer.
> - Both forms of the project-builder check report ON in a spawned session.
> - The entrypoint restart loop, --session-id handling and everything that parses the claude command line (aisandbox-conversation-tail) keep working.
>
> VERIFICATION: build the image and prove both problems fixed in a real container of it, not only with unit tests. Do not install anything on the host server.

## Clarifications
- Requirements confirmed by Harold up front; no clarification round was run. Genuinely undecided items (whether `2.1.337` sets `CLAUDE_PID`, the exact captured pane text for `2.1.337`) are recorded as Open Questions above for the dev-team to resolve during implementation.

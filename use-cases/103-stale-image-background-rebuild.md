# Use Case 103: Bugfix — an interrupted image rebuild leaves the server on a stale session image forever

## Summary
On the live server (2026-12-08, self-update 0.0.59 → 0.0.60) the upgrade was killed mid-image-build: `ai-sandbox-updater.service` has `TimeoutStartSec=600`, but its postinst runs `timeout 1800 aisandboxctl onboard --rebuild-image-if-stale`, so systemd SIGKILLed the whole unit at 10 minutes while a session-image build was stalled inside `npm install claude-code@2.1.337` (that install takes ~5s on retry today — the stall cause is unknown and probably transient). The package was left `install ok half-configured` (postinst steps after the rebuild never ran), and at every subsequent start `SandboxImageService.warm()` logs `already present (STALE); warm build skipped` — so new sessions keep getting the 0.0.59 image (Claude Code 2.1.169) even though 0.0.60 pins 2.1.337, with no operator signal. This bug fix makes the running server self-heal a STALE image by rebuilding it in the background (non-blocking, spawning stays available on the old image), with a bounded retry on failure, a single-build guarantee across all build triggers, and a packaging change so that a slow/hung rebuild can never again leave the package half-configured or be killed by the updater unit's start timeout. Expected scope is server (Java `SandboxImageService` + its layer), dpkg packaging (postinst), and the systemd updater unit, plus README staleness wording; no Android or public-API changes unless the plan shows they are needed.

## Acceptance Criteria
1. On server start, when the session image is **present but STALE** (its version/metadata is older than the server's expected pinned version), the server initiates a rebuild of the image **in the background** and does not block startup, readiness, or spawning on it.
2. While a stale-triggered background rebuild is in progress, **session spawning stays available using the existing (old) image** — no 503 and no blocking wait. New spawns keep succeeding on the old image until the rebuild completes.
3. Once the background rebuild completes successfully, **subsequent new spawns use the newly built image**. Sessions that were already running are **not affected** by the rebuild.
4. A **failed** background rebuild (a) leaves the old image present and usable for spawning, (b) is logged **and audited** with a distinct, identifiable entry, and (c) is **retried later in a bounded way** — no tight/busy retry loop, and no permanent give-up after a single failure.
5. **At most one image build runs at a time.** The background stale-rebuild is mutually exclusive with the postinst `--rebuild-image-if-stale` rebuild and with `onboard --rebuild-image` (a shared single-flight that holds across separate processes), so concurrent triggers never run two builds simultaneously.
6. When the image is **ABSENT** (not merely stale), behaviour is **unchanged** from today (the existing cold-build path).
7. The updater systemd unit's time budget is reconciled with the postinst rebuild allowance so the unit **no longer SIGKILLs a rebuild that postinst still legitimately runs** (e.g. `TimeoutStartSec` ≥ the postinst rebuild allowance, or the rebuild is decoupled from the unit's start timeout).
8. A slow or hung rebuild **can never leave the package `half-configured`**: postinst reaches a configured/installed state regardless of image-build duration or interruption, because final image recovery is owned by the running server's background rebuild rather than gated on an inline postinst build.
9. Recovery is **self-sufficient under the old unit**: because the *next* upgrade still runs under the currently installed unit (600 s limit), the newly installed 0.0.60+ server MUST, on its own startup, detect the stale image and rebuild it in the background with **no manual intervention**, even if that upgrade's postinst was killed halfway.
10. **Upgrading over a `half-configured` package succeeds** — `dpkg -i` / `dpkg --configure -a` / reinstall converges to `installed` cleanly.
11. **Unit tests cover**: STALE detection, successful background rebuild, failed rebuild (old image retained + audited), bounded retry after failure, and single-build concurrency (no two concurrent builds).
12. The implementation respects the repo's **layering rules** (`profile-java-server-architecture`: Controller/Job → Facade → Service → Repository; repositories return DTOs; transactions owned by the facade) to the extent applicable to `SandboxImageService`.
13. The **README staleness text is updated** to describe the new background-rebuild-on-stale behaviour.
14. **Scope guard:** no Android or public-API changes unless the plan demonstrates they are required.

## Potential Pitfalls & Open Questions
- **Missing input** — The root cause of the original ~9-minute `npm install claude-code@2.1.337` stall is unknown (it completes in ~5s on retry). This fix targets resilience to a slow/hung build, not the stall's root cause; whether to also mitigate the stall itself (e.g. npm timeout/retry) is open.
- **Open question** — Exact mechanism for "at most one build": a JVM in-process lock only guards the server; the postinst rebuild and `onboard --rebuild-image` are separate processes, so a **cross-process lock** (e.g. `flock` on a well-known state path) is likely required. Lock location, contract, and stale-lock recovery are undecided.
- **Open question** — Retry policy parameters (initial delay, backoff curve, max interval, capped-count vs capped-interval-unbounded) are unspecified — to be decided in the plan.
- **Open question** — How to satisfy criterion 7/8 given the next upgrade still runs under the old 600 s unit: options include raising `TimeoutStartSec` in the new unit, running the rebuild as a detached transient unit (`systemd-run`) that outlives postinst, or having postinst not run the rebuild inline at all (defer entirely to the server's background rebuild). The chosen approach is open; note that unit-file changes only take effect from the upgrade *after* the one that installs them.
- **Edge case** — Staleness is currently surfaced as `already present (STALE); warm build skipped`. The precise staleness signal (image label/version vs expected pinned version) must be pinned down so the new trigger keys off the same signal without flapping.
- **Edge case** — A rebuild in-progress across a server restart, or a second start racing the first, must not double-build; the single-flight must survive process restart (lock/state-based, not purely in-memory).
- **Assumption** — "Audited clearly" maps to the project's existing audit mechanism used by `SandboxImageService`; the exact audit surface is to be confirmed by the analyst against the codebase.
- **Risk** — Background rebuild competing for CPU/IO with running sessions must not degrade them (criterion 3); resource contention during rebuild is a consideration.
- **Risk** — `half-configured` recovery must be idempotent and must not re-trigger a blocking inline rebuild that could be killed again — the upgrade path must converge.

## Original Description
TITLE: Bugfix - an interrupted image rebuild leaves the server on a stale session image forever

WHAT HAPPENED on the live server on 2026-12-08, upgrading 0.0.59 to 0.0.60 through the self-updater:
- ai-sandbox-updater.service ran dpkg -i, whose postinst runs `timeout 1800 aisandboxctl onboard --rebuild-image-if-stale`. The unit has TimeoutStartSec=600, so systemd killed everything at exactly 10 minutes, in the middle of the image build. The build's last output was during `npm install` of claude-code 2.1.337, 9 minutes earlier; that install takes 5 seconds when repeated today, so the stall was probably temporary and its cause is unknown.
- dpkg still shows ai-sandbox-server 0.0.60 as "install ok half-configured", so the postinst steps after the rebuild never ran.
- At every start since, SandboxImageService.warm() logs "already present (STALE); warm build skipped". New sessions still get the 0.0.59 image with Claude Code 2.1.169, although 0.0.60 pins 2.1.337. Nobody was told.

ACCEPTANCE:
- When the server starts with a STALE image, it rebuilds it in the background. Spawning stays available with the old image meanwhile: no 503 and no blocking. Once built, new spawns use the new image. Running sessions are not affected.
- A failed rebuild keeps the old image usable, is logged and audited clearly, and is retried later in a bounded way: no tight loop and no permanent give-up after one failure.
- At most one build runs at a time, also with respect to the postinst rebuild and onboard --rebuild-image. ABSENT behaviour is unchanged.
- The updater unit's time limit no longer kills a rebuild that postinst still allows, and a slow or hung rebuild can never leave the package half-configured. Note: the NEXT upgrade still runs under the currently installed unit (600 s limit), so the background rebuild in the new server must recover the image by itself even if that upgrade is killed halfway.
- Upgrading over a half-configured package works.
- Unit tests cover stale, success, failure, retry and concurrency. Keep to the repo's layering rules, and update the README text on staleness.

Keep it small: no Android or API changes unless the plan shows they are needed.

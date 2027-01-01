package com.aisandbox.server.sessions.service;

import com.aisandbox.server.audit.AuditAction;
import com.aisandbox.server.audit.AuditLogger;
import com.aisandbox.server.cli.secrets.EnsureSandboxImage;
import com.aisandbox.server.cli.secrets.EnsureSandboxImage.Staleness;
import com.aisandbox.server.cli.secrets.ImageBuildLock;
import com.aisandbox.server.cli.secrets.ServerVersion;
import com.aisandbox.server.config.ServerProperties;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * UC-77 — server-side warm-up of the {@code ai-context:latest} sandbox image.
 *
 * <p>The root cause this service fixes: the first interactive
 * {@code POST /v1/sessions} runs {@code spawn.sh}, which ends in
 * {@code docker compose up -d}; on a cold cache that {@code up} builds the
 * absent image, and the build legitimately exceeds the tight
 * {@code spawn-timeout-seconds} (60s), so the spawn is aborted and returned as
 * a hard 500. This service decouples the heavy build from the request path: it
 * builds the image ahead of time (kicked at startup by
 * {@code SandboxImageWarmupRunner}, and lazily re-kicked by the spawn gate),
 * stamping the SAME {@code --build-arg IMAGE_VERSION=<ServerVersion.current()>}
 * the onboard build uses, so the warm-built image is label-identical and
 * {@link EnsureSandboxImage#classify(int, String, String)} reports it CURRENT
 * (no double build).
 *
 * <p><b>Reuse, not reinvention.</b> The exact {@code docker} argv (inspect +
 * compose build) and the staleness decision come from the static helpers on
 * {@link EnsureSandboxImage}; this service only runs them through the server's
 * {@link ProcessExecutor} (instead of the CLI {@code ProcessRunner}) and
 * bounds the build by {@link ServerProperties.Limits#imageBuildTimeoutSeconds()}
 * rather than the per-request spawn timeout.
 *
 * <p><b>Concurrency.</b> {@link #state} is an {@link AtomicReference}; a single
 * CAS into {@link SandboxImageState#BUILDING} serialises concurrent warm
 * callers (the startup runner and any number of spawn-triggered async kicks),
 * so the image is built at most once. Losers of the CAS observe BUILDING/READY
 * and return without building.
 *
 * <p><b>UC-103 — stale-image background rebuild.</b> An interrupted upgrade can
 * leave a present-but-{@link Staleness#STALE STALE} image that the old warm path
 * merely logged and skipped, so new sessions kept getting the old image forever.
 * Now a STALE image on {@link #warm()} is rebuilt <em>in the background</em>:
 * {@link #state} is set {@link SandboxImageState#READY READY} immediately (the
 * gate never flips to {@code BUILDING}, so spawning stays available on the old
 * image — AC2), and a rebuild runs off-thread (AC1) under a cross-process
 * {@link ImageBuildLock} (AC5) so it never double-builds with the CLI. A
 * <em>failed</em> stale rebuild leaves the old image usable (never {@code FAILED}
 * — AC4a) and is retried — fast exponential backoff first, then a slow fixed
 * interval indefinitely while the server runs, so it never busy-loops and never
 * permanently gives up (AC4c). Stale-rebuild
 * health lives in {@link #staleRebuildStatus} — a field <em>separate</em> from
 * the gate's {@link #state} — precisely because a stale-rebuild failure must not
 * 503 the spawn gate.
 *
 * <p>Layering: a domain service ({@code profile-java-server-architecture}
 * rule 6) — called only by {@code SandboxImageFacade}. No {@code @Transactional}
 * (there is no data store). The dependency on {@code ..cli.secrets} is a pure
 * static-helper reuse (argv + classify + the shared {@link ImageBuildLock}),
 * introducing no package cycle. The lock + retry scheduler are service-internal
 * infrastructure, consistent with the existing {@link #warmAsync()} daemon-thread
 * pattern.
 */
@Service
public class SandboxImageService {

    private static final Logger LOG = LoggerFactory.getLogger(SandboxImageService.class);

    private final ProcessExecutor executor;
    private final HostScriptLocator locator;
    private final ServerProperties props;
    private final AuditLogger audit;

    private final AtomicReference<SandboxImageState> state = new AtomicReference<>(SandboxImageState.ABSENT);

    /**
     * UC-103 — in-process single-flight guard for the background stale rebuild,
     * so repeated {@link #warm()} calls in one JVM never stack rebuild chains.
     * Held for the whole attempt chain (initial attempt, scheduled retries, and
     * contention re-checks) and cleared only when the chain ENDS — i.e. the image
     * became current (this JVM rebuilt it, or another process did). The chain
     * never ends on failure alone: it keeps retrying (fast then slow) for as long
     * as the JVM runs.
     */
    private final AtomicBoolean staleRebuildInFlight = new AtomicBoolean(false);

    /**
     * UC-103 — health of the stale-rebuild workflow, tracked <em>separately</em>
     * from the gate {@link #state} so a rebuild failure never 503s the spawn gate
     * (AC4a). Observability / test seam only.
     */
    private volatile StaleRebuildStatus staleRebuildStatus = StaleRebuildStatus.NONE;

    /** UC-103 — the shared OS lock path; overridable in tests via {@link #setLockPath(Path)}. */
    private volatile Path lockPath = ImageBuildLock.DEFAULT_LOCK_PATH;

    /** UC-103 — retry scheduler seam; lazily a single daemon thread, overridable in tests. */
    private volatile DelayedRunner delayedRunner;

    public SandboxImageService(
            ProcessExecutor executor, HostScriptLocator locator, ServerProperties props, AuditLogger audit) {
        this.executor = executor;
        this.locator = locator;
        this.props = props;
        this.audit = audit;
    }

    /** Current image state as last observed/updated by {@link #warm()}. */
    public SandboxImageState state() {
        return state.get();
    }

    /** UC-103 — health of the stale-rebuild workflow (observability / tests). */
    public StaleRebuildStatus staleRebuildStatus() {
        return staleRebuildStatus;
    }

    /** UC-103 — lifecycle of the background stale rebuild, independent of the spawn gate's {@link SandboxImageState}. */
    public enum StaleRebuildStatus {
        /** No stale rebuild has been triggered this JVM run. */
        NONE,
        /** A background rebuild is currently running. */
        IN_PROGRESS,
        /** The most recent background rebuild completed successfully. */
        SUCCEEDED,
        /** The most recent attempt failed (a retry may be scheduled). */
        FAILED,
        /**
         * The most recent check found another build holding the cross-process
         * lock; the build was skipped and a re-check was scheduled. NOT terminal —
         * the chain continues, so a failed/killed peer build is still recovered.
         */
        SKIPPED_LOCKED
    }

    /**
     * UC-103 — scheduler seam for bounded stale-rebuild retries. Defaults to a
     * single daemon-thread {@link ScheduledExecutorService}; tests inject a
     * synchronous/immediate runner to drive retries deterministically.
     */
    @FunctionalInterface
    interface DelayedRunner {
        void schedule(Runnable task, long delay, TimeUnit unit);
    }

    /** Package-private test seam — override the shared lock path. Production uses {@link ImageBuildLock#DEFAULT_LOCK_PATH}. */
    void setLockPath(Path lockPath) {
        this.lockPath = lockPath;
    }

    /** Package-private test seam — override the retry scheduler. */
    void setDelayedRunner(DelayedRunner runner) {
        this.delayedRunner = runner;
    }

    private DelayedRunner delayedRunner() {
        DelayedRunner runner = delayedRunner;
        if (runner == null) {
            synchronized (this) {
                if (delayedRunner == null) {
                    ScheduledExecutorService ses = Executors.newSingleThreadScheduledExecutor(r -> {
                        Thread t = new Thread(r, "sandbox-image-stale-rebuild-retry");
                        t.setDaemon(true);
                        return t;
                    });
                    delayedRunner = ses::schedule;
                }
                runner = delayedRunner;
            }
        }
        return runner;
    }

    /**
     * Ensure the sandbox image is present and current. Idempotent and
     * concurrency-safe: a single CAS claims the build slot, so concurrent
     * callers never trigger a second build.
     *
     * <ul>
     *   <li>{@link Staleness#CURRENT CURRENT} — nothing to do; state
     *       {@link SandboxImageState#READY READY}.</li>
     *   <li>{@link Staleness#STALE STALE} — UC-103: state {@code READY}
     *       immediately (the gate never flips to {@code BUILDING}, so spawning
     *       stays available on the old image — AC2) and a rebuild is kicked off
     *       the calling thread (AC1), lock-guarded + bounded-retry (AC4/AC5).</li>
     *   <li>{@link Staleness#ABSENT ABSENT} — the existing cold synchronous
     *       build with the gate held at {@code BUILDING} (unchanged — AC6), now
     *       participating in the shared {@link ImageBuildLock}.</li>
     * </ul>
     *
     * <p>Synchronous: the calling thread runs the cold {@code docker compose
     * build}. The startup runner and the spawn gate both invoke this OFF the
     * request thread (the runner on a daemon thread; the gate via
     * {@link #warmAsync()}), so a request is never blocked on the heavy build.
     *
     * @return the resulting state ({@link SandboxImageState#READY READY} on
     *     success or on a present image — including STALE, which rebuilds in the
     *     background; {@link SandboxImageState#FAILED FAILED} on an ABSENT
     *     build/classify failure; or {@link SandboxImageState#BUILDING BUILDING}
     *     when another caller already owns the build).
     */
    public SandboxImageState warm() {
        SandboxImageState observed = state.get();
        if (observed == SandboxImageState.READY) {
            return SandboxImageState.READY;
        }
        if (observed == SandboxImageState.BUILDING) {
            // Another caller already owns the build slot.
            return SandboxImageState.BUILDING;
        }
        // observed is ABSENT or FAILED — try to claim the build slot.
        if (!state.compareAndSet(observed, SandboxImageState.BUILDING)) {
            // Lost the race; report whatever the winner has set so far.
            return state.get();
        }

        String version = ServerVersion.current();
        long startNanos = System.nanoTime();
        try {
            Staleness staleness = classifyImage(version);
            if (staleness == Staleness.CURRENT) {
                // Present and current — no build on the warm path.
                LOG.info(
                        "Sandbox image {} already present (CURRENT); warm build skipped", EnsureSandboxImage.IMAGE_TAG);
                state.set(SandboxImageState.READY);
                return SandboxImageState.READY;
            }
            if (staleness == Staleness.STALE) {
                // UC-103 — the image is present and spawnable NOW. Do NOT flip the
                // gate to BUILDING (no 503, AC2): set READY, then rebuild in the
                // background (AC1) so new spawns pick up the fresh image once it
                // completes while the old image keeps serving in the meantime.
                LOG.info(
                        "Sandbox image {} present but STALE — spawning stays available on the current image; "
                                + "starting background rebuild",
                        EnsureSandboxImage.IMAGE_TAG);
                state.set(SandboxImageState.READY);
                triggerStaleRebuild(version);
                return SandboxImageState.READY;
            }
            LOG.info(
                    "Sandbox image {} absent — starting warm build (bounded at {}s)",
                    EnsureSandboxImage.IMAGE_TAG,
                    props.limits().imageBuildTimeoutSeconds());
            // UC-103 — AC5/AC6: the cold build participates in the shared lock so
            // it is mutually exclusive with the CLI rebuild and the background
            // stale rebuild. Bounded-wait acquire (first-spawn intent must
            // complete); DEGRADED lock infra still builds, so ABSENT behaviour is
            // unchanged on the happy path and on any lock-infra error.
            try (ImageBuildLock.Handle handle = ImageBuildLock.acquire(
                    lockPath, Duration.ofSeconds(props.limits().imageBuildTimeoutSeconds()))) {
                if (handle.contended()) {
                    LOG.warn(
                            "Sandbox image {} cold build proceeding despite a held build lock "
                                    + "(bounded wait elapsed)",
                            EnsureSandboxImage.IMAGE_TAG);
                }
                buildImage(version);
            }
            long ms = (System.nanoTime() - startNanos) / 1_000_000L;
            LOG.info("Sandbox image {} warm build succeeded in {} ms", EnsureSandboxImage.IMAGE_TAG, ms);
            // AC3 — a long cold build is logged/audited DISTINCTLY from a hard
            // spawn_failed, so operators can tell "warming up" from "broken".
            audit.logEvent(
                    AuditAction.SANDBOX_IMAGE_WARM, "ok", "image", EnsureSandboxImage.IMAGE_TAG, "durationMs", ms);
            state.set(SandboxImageState.READY);
            return SandboxImageState.READY;
        } catch (Exception e) {
            // Catch ANY failure (not just IOException) — e.g. a RuntimeException
            // bubbling out of the executor — so the state can NEVER stay stuck at
            // BUILDING after a non-success exit. Leaving it BUILDING would wedge
            // the SessionFacade gate at 503 for the life of the JVM (warm()
            // early-returns on BUILDING and warmAsync() no-ops on it). FAILED is
            // recoverable: the gate re-kicks warmAsync() on ABSENT/FAILED.
            long ms = (System.nanoTime() - startNanos) / 1_000_000L;
            LOG.warn(
                    "Sandbox image {} warm build failed after {} ms: {}",
                    EnsureSandboxImage.IMAGE_TAG,
                    ms,
                    e.toString());
            audit.logEvent(
                    AuditAction.SANDBOX_IMAGE_WARM,
                    "fail",
                    "image",
                    EnsureSandboxImage.IMAGE_TAG,
                    "durationMs",
                    ms,
                    "error",
                    e.getClass().getSimpleName());
            state.set(SandboxImageState.FAILED);
            return SandboxImageState.FAILED;
        }
    }

    /**
     * Kick {@link #warm()} on a daemon thread and return immediately — used by
     * the spawn gate so the request thread never runs the heavy build. A no-op
     * when a build is already in flight or the image is already ready (warm()
     * is itself CAS-guarded, so a redundant kick is harmless).
     */
    public void warmAsync() {
        SandboxImageState s = state.get();
        if (s == SandboxImageState.READY || s == SandboxImageState.BUILDING) {
            return;
        }
        Thread t = new Thread(this::warm, "sandbox-image-warm-async");
        t.setDaemon(true);
        t.start();
    }

    /**
     * UC-103 — kick the background stale rebuild on a daemon thread. Guarded by
     * {@link #staleRebuildInFlight} so repeated {@link #warm()} calls in one JVM
     * never stack rebuild chains (the guard is released when the chain ends).
     */
    private void triggerStaleRebuild(String version) {
        if (!staleRebuildInFlight.compareAndSet(false, true)) {
            // A rebuild chain is already running in this JVM.
            return;
        }
        Thread t = new Thread(() -> runStaleRebuild(version, 1), "sandbox-image-stale-rebuild");
        t.setDaemon(true);
        t.start();
    }

    /**
     * Run one background stale-rebuild attempt. Acquires the shared
     * {@link ImageBuildLock} non-blocking, then:
     *
     * <ul>
     *   <li><b>Contended</b> — another LIVE process currently holds the lock (the
     *       CLI {@code onboard --rebuild-image}, or the server's cold build). We
     *       do NOT end the chain: that other build might still fail or its process
     *       be killed, and giving up here would leave the image stale until the
     *       next server restart — exactly the bug UC-103 fixes. Instead we audit
     *       {@code skipped_locked} and schedule another re-check <em>without</em>
     *       consuming a retry attempt (fix&nbsp;1).</li>
     *   <li><b>Acquired / degraded</b> — we may build, but first we re-classify
     *       the image under the lock. If another process already produced a
     *       CURRENT image we finish WITHOUT rebuilding (audit
     *       {@code already_current}), so a peer's successful build is never
     *       pointlessly repeated (fix&nbsp;1). Otherwise we rebuild; on success the
     *       image is relabelled current and {@link #state} stays {@code READY}
     *       (AC3), audited {@code ok}.</li>
     * </ul>
     *
     * <p>A failed rebuild leaves the old image usable (never {@code FAILED} —
     * AC4a) and schedules the next attempt (AC4c); see
     * {@link #scheduleStaleRebuildRetry}.
     *
     * <p>A2 — an OS advisory {@link ImageBuildLock} is released by the kernel when
     * the holding process dies, so a build left behind by a <em>dead</em> JVM does
     * NOT hold the lock: the next start's non-blocking {@code tryAcquire} simply
     * succeeds. And because the image stays classified STALE until a build
     * actually completes and relabels it, a server restart mid-rebuild just
     * re-detects STALE on the next start and retriggers this.
     */
    private void runStaleRebuild(String version, int attempt) {
        long startNanos = System.nanoTime();
        try (ImageBuildLock.Handle handle = ImageBuildLock.tryAcquire(lockPath)) {
            if (handle.contended()) {
                // A LIVE process holds the lock (a dead JVM's FileLock is released
                // by the kernel, so contention is never a ghost of a dead build).
                // Re-check later instead of ending the chain, and do NOT burn a
                // retry attempt — contention is not a failure.
                long recheck = contentionRecheckSeconds();
                LOG.info(
                        "Sandbox image {} stale rebuild: another build holds the lock; re-checking in {}s "
                                + "(attempt {} unchanged)",
                        EnsureSandboxImage.IMAGE_TAG,
                        recheck,
                        attempt);
                staleRebuildStatus = StaleRebuildStatus.SKIPPED_LOCKED;
                audit.logEvent(
                        AuditAction.SANDBOX_IMAGE_STALE_REBUILD,
                        "skipped_locked",
                        "image",
                        EnsureSandboxImage.IMAGE_TAG,
                        "attempt",
                        attempt);
                // Keep the in-flight guard held; continue the SAME attempt later.
                delayedRunner().schedule(() -> runStaleRebuild(version, attempt), recheck, TimeUnit.SECONDS);
                return;
            }
            // ACQUIRED or DEGRADED (in-process guard only). Re-classify under the
            // lock: another process may have just completed a successful build, in
            // which case we must NOT rebuild an already-current image (fix 1).
            if (classifyImage(version) == Staleness.CURRENT) {
                long ms = (System.nanoTime() - startNanos) / 1_000_000L;
                LOG.info(
                        "Sandbox image {} is already current under the build lock — another build completed it; "
                                + "skipping the rebuild",
                        EnsureSandboxImage.IMAGE_TAG);
                staleRebuildStatus = StaleRebuildStatus.SUCCEEDED;
                audit.logEvent(
                        AuditAction.SANDBOX_IMAGE_STALE_REBUILD,
                        "already_current",
                        "image",
                        EnsureSandboxImage.IMAGE_TAG,
                        "durationMs",
                        ms,
                        "attempt",
                        attempt);
                staleRebuildInFlight.set(false);
                return;
            }
            staleRebuildStatus = StaleRebuildStatus.IN_PROGRESS;
            buildImage(version);
            long ms = (System.nanoTime() - startNanos) / 1_000_000L;
            LOG.info("Sandbox image {} stale rebuild succeeded in {} ms", EnsureSandboxImage.IMAGE_TAG, ms);
            staleRebuildStatus = StaleRebuildStatus.SUCCEEDED;
            audit.logEvent(
                    AuditAction.SANDBOX_IMAGE_STALE_REBUILD,
                    "ok",
                    "image",
                    EnsureSandboxImage.IMAGE_TAG,
                    "durationMs",
                    ms,
                    "attempt",
                    attempt);
            staleRebuildInFlight.set(false);
        } catch (Exception e) {
            // AC4 — the old image is still present and usable (we never removed
            // it); do NOT set the gate FAILED (that would 503 spawning, AC4a).
            long ms = (System.nanoTime() - startNanos) / 1_000_000L;
            staleRebuildStatus = StaleRebuildStatus.FAILED;
            scheduleStaleRebuildRetry(version, attempt, ms, e);
        }
    }

    /**
     * AC4c / fix 2 — schedule the next stale-rebuild attempt. The server NEVER
     * permanently gives up while it runs: the first
     * {@link ServerProperties.Limits#imageStaleRebuildMaxAttempts()} attempts use
     * exponential backoff (fast self-heal for a transient blip), after which the
     * cadence drops to the slow fixed
     * {@link ServerProperties.Limits#imageStaleRebuildSlowIntervalSeconds()}
     * interval and keeps retrying indefinitely, so a prolonged outage still heals
     * without a restart (no tight loop either). Exactly ONE audit entry is emitted
     * per attempt — this {@code fail} record, which also carries the next-attempt
     * schedule.
     */
    private void scheduleStaleRebuildRetry(String version, int attempt, long ms, Exception error) {
        int fastAttempts = props.limits().imageStaleRebuildMaxAttempts();
        int nextAttempt = attempt + 1;
        long delaySeconds;
        String phase;
        if (attempt < fastAttempts) {
            delaySeconds = backoffSeconds(attempt);
            phase = "fast";
        } else {
            delaySeconds = props.limits().imageStaleRebuildSlowIntervalSeconds();
            phase = "slow";
        }
        LOG.warn(
                "Sandbox image {} stale rebuild attempt {} failed after {} ms: {}; scheduling attempt {} in {}s ({})",
                EnsureSandboxImage.IMAGE_TAG,
                attempt,
                ms,
                error.toString(),
                nextAttempt,
                delaySeconds,
                phase);
        // One audit entry per attempt (fix 2): the fail record carries the schedule.
        audit.logEvent(
                AuditAction.SANDBOX_IMAGE_STALE_REBUILD,
                "fail",
                "image",
                EnsureSandboxImage.IMAGE_TAG,
                "durationMs",
                ms,
                "attempt",
                attempt,
                "error",
                error.getClass().getSimpleName(),
                "nextAttempt",
                nextAttempt,
                "delaySeconds",
                delaySeconds,
                "phase",
                phase);
        // The in-flight guard stays held across the gap; the chain continues.
        delayedRunner().schedule(() -> runStaleRebuild(version, nextAttempt), delaySeconds, TimeUnit.SECONDS);
    }

    /** Exponential backoff for retry after {@code attempt}: initial × 2^(attempt-1), capped. */
    private long backoffSeconds(int attempt) {
        long initial = props.limits().imageStaleRebuildInitialBackoffSeconds();
        long cap = props.limits().imageStaleRebuildMaxBackoffSeconds();
        int shift = Math.min(attempt - 1, 30); // guard against overflow on pathological attempt counts
        long scaled = initial << shift;
        if (scaled <= 0 || scaled > cap) {
            return cap;
        }
        return scaled;
    }

    /**
     * Fix 1 — delay before re-checking the image after the shared lock was held
     * by another build. Reuses the fast initial backoff so a peer build that
     * finishes (or dies) is picked up promptly, without a dedicated knob.
     */
    private long contentionRecheckSeconds() {
        return props.limits().imageStaleRebuildInitialBackoffSeconds();
    }

    /** Run the label-reading inspect through the server executor and classify it. */
    private Staleness classifyImage(String version) throws IOException {
        Duration timeout = Duration.ofSeconds(props.limits().spawnTimeoutSeconds());
        ProcessExecutor.Result res = executor.run(EnsureSandboxImage.inspectLabelArgv(), locator.repoRoot(), timeout);
        if (res == null) {
            throw new IOException("docker image inspect returned no result for " + EnsureSandboxImage.IMAGE_TAG);
        }
        String labelTrim = res.stdout() == null ? "" : res.stdout().trim();
        return EnsureSandboxImage.classify(res.exitCode(), labelTrim, version);
    }

    /**
     * Run the {@code docker compose build} (bounded by the warm-build timeout,
     * NOT the spawn timeout) and verify the image is present afterwards. Uses
     * the server's host-scripts repo root as both the compose file location and
     * the {@code --project-directory}, matching the runtime layout the onboard
     * build targets ({@code <installDir>/host}).
     */
    private void buildImage(String version) throws IOException {
        Path repoRoot = locator.repoRoot();
        Path composeFile = repoRoot.resolve("docker-compose.yml");
        Duration buildTimeout = Duration.ofSeconds(props.limits().imageBuildTimeoutSeconds());
        ProcessExecutor.Result build =
                executor.run(EnsureSandboxImage.buildArgv(composeFile, repoRoot, version), repoRoot, buildTimeout);
        if (build == null) {
            throw new IOException("warm build of " + EnsureSandboxImage.IMAGE_TAG + " returned no result");
        }
        if (build.exitCode() != 0) {
            throw new IOException("warm build of " + EnsureSandboxImage.IMAGE_TAG + " failed (exit=" + build.exitCode()
                    + "): " + build.stderr());
        }
        Duration probeTimeout = Duration.ofSeconds(props.limits().spawnTimeoutSeconds());
        ProcessExecutor.Result present = executor.run(EnsureSandboxImage.inspectPresentArgv(), repoRoot, probeTimeout);
        if (present == null || present.exitCode() != 0) {
            throw new IOException(
                    "warm build reported success but " + EnsureSandboxImage.IMAGE_TAG + " is still not present");
        }
    }
}

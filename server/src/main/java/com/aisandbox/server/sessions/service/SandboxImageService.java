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
 * — AC4a) and is retried with bounded exponential backoff (AC4c). Stale-rebuild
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
     * Held for the whole attempt chain (initial attempt + scheduled retries) and
     * cleared when the chain ends (success, max attempts, or skipped-locked).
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
        /** Skipped because another build already held the cross-process lock. */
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
     * {@link ImageBuildLock} non-blocking: if another build already holds it,
     * skip (someone else is producing a current image anyway — AC5/A2); on
     * success the image is relabelled current and state stays {@code READY}; on
     * failure the old image is left usable (never {@code FAILED} — AC4a) and a
     * bounded retry is scheduled (AC4c).
     *
     * <p>A2 — because the OS advisory lock releases on process death and the
     * image stays classified STALE until a build actually completes and
     * relabels it, a server restart mid-rebuild simply re-detects STALE on the
     * next start and retriggers this; a non-blocking {@code tryAcquire} means an
     * orphaned still-running build can never wedge the next attempt.
     */
    private void runStaleRebuild(String version, int attempt) {
        long startNanos = System.nanoTime();
        try (ImageBuildLock.Handle handle = ImageBuildLock.tryAcquire(lockPath)) {
            if (handle.contended()) {
                // Another build (CLI rebuild, or a still-running build from a dead
                // JVM) holds the lock — it will leave a current image; skip.
                LOG.info(
                        "Sandbox image {} stale rebuild skipped — another build holds the lock",
                        EnsureSandboxImage.IMAGE_TAG);
                staleRebuildStatus = StaleRebuildStatus.SKIPPED_LOCKED;
                audit.logEvent(
                        AuditAction.SANDBOX_IMAGE_STALE_REBUILD,
                        "skipped_locked",
                        "image",
                        EnsureSandboxImage.IMAGE_TAG,
                        "attempt",
                        attempt);
                staleRebuildInFlight.set(false);
                return;
            }
            // ACQUIRED or DEGRADED (lock infra unavailable → in-process guard only): build.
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
            LOG.warn(
                    "Sandbox image {} stale rebuild attempt {} failed after {} ms: {}",
                    EnsureSandboxImage.IMAGE_TAG,
                    attempt,
                    ms,
                    e.toString());
            staleRebuildStatus = StaleRebuildStatus.FAILED;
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
                    e.getClass().getSimpleName());
            scheduleStaleRebuildRetry(version, attempt);
        }
    }

    /**
     * AC4c — schedule the next stale-rebuild attempt with exponential backoff
     * (initial × 2^(attempt-1), capped), up to
     * {@link ServerProperties.Limits#imageStaleRebuildMaxAttempts()} attempts per
     * JVM run. No tight loop, and no permanent give-up after a single failure;
     * once the cap is hit the chain stops for this JVM run (the next server start
     * re-detects STALE and starts over).
     */
    private void scheduleStaleRebuildRetry(String version, int attempt) {
        int maxAttempts = props.limits().imageStaleRebuildMaxAttempts();
        if (attempt >= maxAttempts) {
            LOG.warn(
                    "Sandbox image {} stale rebuild giving up after {} attempt(s) this JVM run; "
                            + "the next server start will re-detect STALE and retry",
                    EnsureSandboxImage.IMAGE_TAG,
                    attempt);
            staleRebuildInFlight.set(false);
            return;
        }
        int nextAttempt = attempt + 1;
        long delaySeconds = backoffSeconds(attempt);
        LOG.info(
                "Sandbox image {} stale rebuild scheduling attempt {} in {}s",
                EnsureSandboxImage.IMAGE_TAG,
                nextAttempt,
                delaySeconds);
        audit.logEvent(
                AuditAction.SANDBOX_IMAGE_STALE_REBUILD,
                "retry_scheduled",
                "image",
                EnsureSandboxImage.IMAGE_TAG,
                "attempt",
                attempt,
                "nextAttempt",
                nextAttempt,
                "delaySeconds",
                delaySeconds);
        // The in-flight guard stays held across the scheduled gap so no second
        // chain starts; the retry continues the same chain.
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

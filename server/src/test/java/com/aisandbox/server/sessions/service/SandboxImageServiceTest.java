package com.aisandbox.server.sessions.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.aisandbox.server.audit.AuditAction;
import com.aisandbox.server.audit.AuditLogger;
import com.aisandbox.server.cli.secrets.EnsureSandboxImage;
import com.aisandbox.server.cli.secrets.ImageBuildLock;
import com.aisandbox.server.cli.secrets.ServerVersion;
import com.aisandbox.server.config.ServerProperties;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * UC-77 — the server-side warm-up of the {@code ai-context:latest} sandbox
 * image. Pins the contract the spawn gate relies on (AC1/AC3/AC5):
 *
 * <ul>
 *   <li>An <b>absent</b> image is built — through the SAME static
 *       {@link EnsureSandboxImage} argv (so the warm-built image is
 *       label-identical and {@code classify} later reports CURRENT, no double
 *       build) — and the resulting state is {@link SandboxImageState#READY}.
 *       The build argv carries {@code --build-arg IMAGE_VERSION=<version>}.</li>
 *   <li>A <b>current / stale</b> image is left in place: the warm path runs no
 *       {@code docker compose build} at all.</li>
 *   <li>The build is bounded by {@link
 *       ServerProperties.Limits#imageBuildTimeoutSeconds()} (30&nbsp;min), NOT
 *       the tight per-request {@code spawn-timeout-seconds}.</li>
 *   <li>Concurrency: an {@link java.util.concurrent.atomic.AtomicReference}
 *       CAS into {@link SandboxImageState#BUILDING} means exactly one build
 *       runs no matter how many callers race {@link
 *       SandboxImageService#warm()}.</li>
 *   <li>A build failure (non-zero compose exit, post-build image still absent,
 *       or an {@link ProcessExecutor.ExecTimeoutException}) lands the state in
 *       {@link SandboxImageState#FAILED}.</li>
 *   <li>AC3 — a successful warm build emits a distinct {@code
 *       SANDBOX_IMAGE_WARM / ok} audit line; a failed one emits {@code
 *       SANDBOX_IMAGE_WARM / fail} (never a {@code spawn_failed}), so an
 *       operator can tell "warming up" from "broken".</li>
 * </ul>
 */
class SandboxImageServiceTest {

    /** ServerVersion.current() returns the DEV_FALLBACK ("dev") outside a packaged jar (unit tests). */
    private static final String VERSION = ServerVersion.current();

    private static ServerProperties props() {
        return new ServerProperties(
                new ServerProperties.Tls(0, "127.0.0.1"),
                new ServerProperties.Pki(Path.of("/x")),
                new ServerProperties.Clients(Path.of("/y")),
                new ServerProperties.Hostscripts(Path.of("/z")),
                new ServerProperties.Limits(10, 10, 10, 5, 65536),
                new ServerProperties.Audit(Path.of("/a.log"), 7),
                new ServerProperties.Shutdown(1, 2),
                new ServerProperties.Streams(7200, 10, 100, 262144, 16384, 262144, 30, 15));
    }

    private static HostScriptLocator locatorAt(Path repoRoot) {
        HostScriptLocator locator = mock(HostScriptLocator.class);
        when(locator.repoRoot()).thenReturn(repoRoot);
        return locator;
    }

    /** True for the label-reading classify inspect (the only argv carrying {@code --format}). */
    private static boolean isClassifyInspect(List<String> argv) {
        return argv.contains("--format");
    }

    /** True for the {@code docker compose ... build} argv. */
    private static boolean isBuild(List<String> argv) {
        return argv.contains("build");
    }

    // ── AC1/AC5 — absent ⇒ build ⇒ READY, with the version-stamped argv ──

    @Test
    void absent_image_is_built_and_becomes_ready_stamping_the_server_version() throws Exception {
        ProcessExecutor executor = mock(ProcessExecutor.class);
        AuditLogger audit = mock(AuditLogger.class);
        AtomicReference<List<String>> buildArgv = new AtomicReference<>();
        AtomicReference<Duration> buildTimeout = new AtomicReference<>();

        when(executor.run(anyList(), any(), any(Duration.class))).thenAnswer(inv -> {
            List<String> argv = inv.getArgument(0);
            Duration to = inv.getArgument(2);
            if (isClassifyInspect(argv)) {
                return new ProcessExecutor.Result(125, "Error: no such image", ""); // ⇒ ABSENT
            }
            if (isBuild(argv)) {
                buildArgv.set(argv);
                buildTimeout.set(to);
                return new ProcessExecutor.Result(0, "", ""); // build OK
            }
            return new ProcessExecutor.Result(0, "", ""); // post-build present probe OK
        });

        SandboxImageService svc = new SandboxImageService(executor, locatorAt(Path.of("/repo")), props(), audit);

        assertThat(svc.warm()).isEqualTo(SandboxImageState.READY);
        assertThat(svc.state()).isEqualTo(SandboxImageState.READY);

        // Built through the SAME static argv builder the onboard path uses, and
        // it stamps the running server version via --build-arg IMAGE_VERSION=<v>.
        assertThat(buildArgv.get())
                .containsSequence("docker", "compose")
                .containsSequence("--build-arg", EnsureSandboxImage.BUILD_ARG + "=" + VERSION)
                .endsWith(
                        "build",
                        "--build-arg",
                        EnsureSandboxImage.BUILD_ARG + "=" + VERSION,
                        EnsureSandboxImage.COMPOSE_SERVICE);

        // AC1 — the heavy build is bounded by imageBuildTimeoutSeconds (30 min),
        // NOT the tight per-request spawn timeout (5s in this fixture).
        assertThat(buildTimeout.get())
                .as("warm build must use imageBuildTimeoutSeconds, not spawn-timeout-seconds")
                .isEqualTo(Duration.ofSeconds(ServerProperties.IMAGE_BUILD_TIMEOUT_SECONDS_DEFAULT));

        // AC3 — a distinct SANDBOX_IMAGE_WARM/ok audit line (NOT spawn_failed).
        verify(audit)
                .logEvent(
                        eq(AuditAction.SANDBOX_IMAGE_WARM),
                        eq("ok"),
                        eq("image"),
                        eq(EnsureSandboxImage.IMAGE_TAG),
                        eq("durationMs"),
                        any());
    }

    // ── AC5 — present (current) ⇒ no build ──────────────────────────────

    @Test
    void current_image_skips_the_build_and_is_ready() throws Exception {
        ProcessExecutor executor = mock(ProcessExecutor.class);
        AuditLogger audit = mock(AuditLogger.class);
        AtomicInteger buildCount = new AtomicInteger();

        when(executor.run(anyList(), any(), any(Duration.class))).thenAnswer(inv -> {
            List<String> argv = inv.getArgument(0);
            if (isClassifyInspect(argv)) {
                return new ProcessExecutor.Result(0, VERSION, ""); // label == version ⇒ CURRENT
            }
            if (isBuild(argv)) {
                buildCount.incrementAndGet();
            }
            return new ProcessExecutor.Result(0, "", "");
        });

        SandboxImageService svc = new SandboxImageService(executor, locatorAt(Path.of("/repo")), props(), audit);

        assertThat(svc.warm()).isEqualTo(SandboxImageState.READY);
        assertThat(buildCount.get())
                .as("a CURRENT image must not be rebuilt on the warm path")
                .isZero();
        // No warm-build audit line on the no-op path. (4 args pins the Object...
        // overload, disambiguating it from the Map<String,?> overload.)
        verify(audit, never()).logEvent(eq(AuditAction.SANDBOX_IMAGE_WARM), any(), any(), any());
    }

    // ── AC5 — CAS: exactly one build under concurrent warm() callers ─────

    @Test
    void concurrent_warm_callers_build_at_most_once() throws Exception {
        int threads = 8;
        ProcessExecutor executor = mock(ProcessExecutor.class);
        AtomicInteger buildCount = new AtomicInteger();
        CountDownLatch buildEntered = new CountDownLatch(1);
        CountDownLatch proceed = new CountDownLatch(1);

        when(executor.run(anyList(), any(), any(Duration.class))).thenAnswer(inv -> {
            List<String> argv = inv.getArgument(0);
            if (isClassifyInspect(argv)) {
                return new ProcessExecutor.Result(125, "", ""); // ABSENT
            }
            if (isBuild(argv)) {
                buildCount.incrementAndGet();
                buildEntered.countDown();
                // Hold the (single) winner inside the build so the other callers
                // genuinely race the CAS while BUILDING is observable.
                proceed.await(5, TimeUnit.SECONDS);
                return new ProcessExecutor.Result(0, "", "");
            }
            return new ProcessExecutor.Result(0, "", "");
        });

        SandboxImageService svc =
                new SandboxImageService(executor, locatorAt(Path.of("/repo")), props(), mock(AuditLogger.class));

        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CyclicBarrier startLine = new CyclicBarrier(threads);
        try {
            for (int i = 0; i < threads; i++) {
                pool.submit(() -> {
                    startLine.await();
                    return svc.warm();
                });
            }
            assertThat(buildEntered.await(5, TimeUnit.SECONDS))
                    .as("the winning caller should reach the build")
                    .isTrue();
        } finally {
            proceed.countDown();
            pool.shutdown();
            assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }

        assertThat(buildCount.get())
                .as("the AtomicReference CAS must serialise warm() to a single build")
                .isEqualTo(1);
        assertThat(svc.state()).isEqualTo(SandboxImageState.READY);
    }

    // ── AC1/AC3 — failure modes land FAILED + emit a fail audit line ─────

    @Test
    void non_zero_compose_build_lands_failed_and_audits_fail() throws Exception {
        ProcessExecutor executor = mock(ProcessExecutor.class);
        AuditLogger audit = mock(AuditLogger.class);

        when(executor.run(anyList(), any(), any(Duration.class))).thenAnswer(inv -> {
            List<String> argv = inv.getArgument(0);
            if (isClassifyInspect(argv)) {
                return new ProcessExecutor.Result(125, "", ""); // ABSENT
            }
            if (isBuild(argv)) {
                return new ProcessExecutor.Result(2, "", "compose build blew up"); // build FAILS
            }
            return new ProcessExecutor.Result(0, "", "");
        });

        SandboxImageService svc = new SandboxImageService(executor, locatorAt(Path.of("/repo")), props(), audit);

        assertThat(svc.warm()).isEqualTo(SandboxImageState.FAILED);
        assertThat(svc.state()).isEqualTo(SandboxImageState.FAILED);
        verify(audit)
                .logEvent(
                        eq(AuditAction.SANDBOX_IMAGE_WARM),
                        eq("fail"),
                        eq("image"),
                        eq(EnsureSandboxImage.IMAGE_TAG),
                        eq("durationMs"),
                        any(),
                        eq("error"),
                        any());
    }

    @Test
    void build_success_but_image_still_absent_lands_failed() throws Exception {
        ProcessExecutor executor = mock(ProcessExecutor.class);
        AuditLogger audit = mock(AuditLogger.class);

        when(executor.run(anyList(), any(), any(Duration.class))).thenAnswer(inv -> {
            List<String> argv = inv.getArgument(0);
            if (isClassifyInspect(argv)) {
                return new ProcessExecutor.Result(125, "", ""); // ABSENT
            }
            if (isBuild(argv)) {
                return new ProcessExecutor.Result(0, "", ""); // build CLAIMS success
            }
            return new ProcessExecutor.Result(1, "", "no such image"); // post-build probe: still absent
        });

        SandboxImageService svc = new SandboxImageService(executor, locatorAt(Path.of("/repo")), props(), audit);

        assertThat(svc.warm()).isEqualTo(SandboxImageState.FAILED);
        verify(audit)
                .logEvent(
                        eq(AuditAction.SANDBOX_IMAGE_WARM), eq("fail"), eq("image"), any(), any(), any(), any(), any());
    }

    @Test
    void exec_timeout_during_build_lands_failed() throws Exception {
        ProcessExecutor executor = mock(ProcessExecutor.class);
        AuditLogger audit = mock(AuditLogger.class);

        when(executor.run(anyList(), any(), any(Duration.class))).thenAnswer(inv -> {
            List<String> argv = inv.getArgument(0);
            if (isClassifyInspect(argv)) {
                return new ProcessExecutor.Result(125, "", ""); // ABSENT
            }
            if (isBuild(argv)) {
                throw new ProcessExecutor.ExecTimeoutException("exec timeout: docker");
            }
            return new ProcessExecutor.Result(0, "", "");
        });

        SandboxImageService svc = new SandboxImageService(executor, locatorAt(Path.of("/repo")), props(), audit);

        assertThat(svc.warm())
                .as("an ExecTimeoutException (an IOException subtype) during the build lands FAILED, not a crash")
                .isEqualTo(SandboxImageState.FAILED);
        verify(audit)
                .logEvent(
                        eq(AuditAction.SANDBOX_IMAGE_WARM), eq("fail"), eq("image"), any(), any(), any(), any(), any());
    }

    /**
     * Regression guard (UC-77) — a RuntimeException from the executor (e.g. it
     * returns {@code null}, NPEing the classify step, as a {@code @Primary}
     * Mockito mock does in the full-context integration test) MUST land the
     * state in {@link SandboxImageState#FAILED}, NOT leave it stuck at
     * {@link SandboxImageState#BUILDING}. A wedged BUILDING is unrecoverable —
     * {@code warm()} early-returns on BUILDING and {@code warmAsync()} no-ops on
     * it — so the spawn gate would 503 every session for the life of the JVM.
     * FAILED is recoverable (the gate re-kicks {@code warmAsync} on
     * ABSENT/FAILED).
     */
    @Test
    void runtime_exception_from_executor_lands_failed_not_stuck_building() throws Exception {
        ProcessExecutor executor = mock(ProcessExecutor.class);
        AuditLogger audit = mock(AuditLogger.class);

        // The classify inspect returns null (exactly what an un-stubbed Mockito
        // mock does) → classifyImage NPEs. A non-IOException must not wedge.
        when(executor.run(anyList(), any(), any(Duration.class))).thenReturn(null);

        SandboxImageService svc = new SandboxImageService(executor, locatorAt(Path.of("/repo")), props(), audit);

        SandboxImageState result = svc.warm();
        assertThat(result)
                .as("a RuntimeException during classify must not leave the warm path wedged at BUILDING")
                .isNotEqualTo(SandboxImageState.BUILDING);
        assertThat(svc.state())
                .as("state must be a terminal, recoverable FAILED — never a permanent BUILDING wedge")
                .isEqualTo(SandboxImageState.FAILED);
    }

    // ── warmAsync — kicks the build off-thread, idempotent when settled ──

    @Test
    void warm_async_kicks_a_build_and_eventually_becomes_ready() throws Exception {
        ProcessExecutor executor = mock(ProcessExecutor.class);

        when(executor.run(anyList(), any(), any(Duration.class))).thenAnswer(inv -> {
            List<String> argv = inv.getArgument(0);
            if (isClassifyInspect(argv)) {
                return new ProcessExecutor.Result(125, "", ""); // ABSENT
            }
            return new ProcessExecutor.Result(0, "", ""); // build + present probe OK
        });

        SandboxImageService svc =
                new SandboxImageService(executor, locatorAt(Path.of("/repo")), props(), mock(AuditLogger.class));

        svc.warmAsync();

        // The daemon thread should drive the state to READY shortly.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (svc.state() != SandboxImageState.READY && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(svc.state()).isEqualTo(SandboxImageState.READY);
    }

    @Test
    void warm_async_is_a_no_op_when_already_ready() throws Exception {
        ProcessExecutor executor = mock(ProcessExecutor.class);
        when(executor.run(anyList(), any(), any(Duration.class))).thenAnswer(inv -> {
            List<String> argv = inv.getArgument(0);
            if (isClassifyInspect(argv)) {
                return new ProcessExecutor.Result(0, VERSION, ""); // CURRENT
            }
            return new ProcessExecutor.Result(0, "", "");
        });

        SandboxImageService svc =
                new SandboxImageService(executor, locatorAt(Path.of("/repo")), props(), mock(AuditLogger.class));

        // Settle to READY first.
        assertThat(svc.warm()).isEqualTo(SandboxImageState.READY);

        // A redundant async kick when READY must not re-classify or rebuild.
        svc.warmAsync();
        Thread.sleep(100);
        // Only the single warm() classify ran; warmAsync short-circuited.
        verify(executor, times(1)).run(anyList(), any(), any(Duration.class));
    }

    // ══════════════════════════════════════════════════════════════════════
    // UC-103 — STALE image ⇒ non-blocking background rebuild
    // ══════════════════════════════════════════════════════════════════════

    /** A present-but-stale label (non-zero is ABSENT; equal is CURRENT; anything else is STALE). */
    private static final String STALE_LABEL = "server-v0.0.1";

    /**
     * AC1/AC2 + AC5 success path — a STALE image on {@code warm()}:
     *
     * <ul>
     *   <li>returns {@link SandboxImageState#READY} immediately (the gate never
     *       flips to {@code BUILDING} — spawning stays available on the old
     *       image, no 503 — AC2);</li>
     *   <li>rebuilds off-thread (AC1) through the SAME version-stamped {@link
     *       EnsureSandboxImage} build argv, bounded by {@code
     *       imageBuildTimeoutSeconds} (not the spawn timeout);</li>
     *   <li>on success leaves the state READY and emits a DISTINCT {@code
     *       SANDBOX_IMAGE_STALE_REBUILD / ok} audit line (AC4b) — never a
     *       {@code SANDBOX_IMAGE_WARM} line and never {@code spawn_failed}.</li>
     * </ul>
     */
    @Test
    void stale_image_triggers_background_rebuild_and_stays_ready(@TempDir Path tmp) throws Exception {
        ProcessExecutor executor = mock(ProcessExecutor.class);
        RecordingAudit audit = new RecordingAudit();
        AtomicReference<List<String>> buildArgv = new AtomicReference<>();
        AtomicReference<Duration> buildTimeout = new AtomicReference<>();
        AtomicInteger buildCount = new AtomicInteger();

        when(executor.run(anyList(), any(), any(Duration.class))).thenAnswer(inv -> {
            List<String> argv = inv.getArgument(0);
            Duration to = inv.getArgument(2);
            if (isClassifyInspect(argv)) {
                return new ProcessExecutor.Result(0, STALE_LABEL, ""); // present, label != version ⇒ STALE
            }
            if (isBuild(argv)) {
                buildCount.incrementAndGet();
                buildArgv.set(argv);
                buildTimeout.set(to);
                return new ProcessExecutor.Result(0, "", ""); // rebuild OK
            }
            return new ProcessExecutor.Result(0, "", ""); // post-build present probe OK
        });

        SandboxImageService svc = new SandboxImageService(executor, locatorAt(Path.of("/repo")), props(), audit);
        svc.setLockPath(tmp.resolve("image-build.lock"));

        // AC2 — warm() returns READY synchronously; the gate never flips to BUILDING.
        assertThat(svc.warm()).isEqualTo(SandboxImageState.READY);
        assertThat(svc.state()).isEqualTo(SandboxImageState.READY);

        // AC1 — the rebuild ran off-thread; wait for it to settle.
        awaitStaleRebuild(svc, SandboxImageService.StaleRebuildStatus.SUCCEEDED);

        assertThat(buildCount.get())
                .as("the STALE image must be rebuilt exactly once")
                .isEqualTo(1);
        // The rebuild went through the SAME static argv builder and stamped the version.
        assertThat(buildArgv.get())
                .containsSequence("docker", "compose")
                .endsWith(
                        "build",
                        "--build-arg",
                        EnsureSandboxImage.BUILD_ARG + "=" + VERSION,
                        EnsureSandboxImage.COMPOSE_SERVICE);
        // Bounded by the warm-build budget, NOT the tight per-request spawn timeout.
        assertThat(buildTimeout.get())
                .as("the background rebuild must use imageBuildTimeoutSeconds, not spawn-timeout-seconds")
                .isEqualTo(Duration.ofSeconds(ServerProperties.IMAGE_BUILD_TIMEOUT_SECONDS_DEFAULT));

        // State is still READY after a successful rebuild (never FAILED/BUILDING).
        assertThat(svc.state()).isEqualTo(SandboxImageState.READY);
        // AC4b — a DISTINCT stale-rebuild ok audit line (not SANDBOX_IMAGE_WARM).
        assertThat(audit.count(AuditAction.SANDBOX_IMAGE_STALE_REBUILD, "ok")).isEqualTo(1);
        assertThat(audit.count(AuditAction.SANDBOX_IMAGE_WARM, "ok"))
                .as("a stale rebuild must NOT masquerade as the UC-77 cold warm")
                .isZero();
    }

    /**
     * AC4a/AC4b — a FAILED background rebuild:
     *
     * <ul>
     *   <li>leaves the gate state {@code READY} (NOT {@code FAILED}) — the old
     *       image is still present and spawnable, so the spawn gate must never
     *       503 on a stale-rebuild failure (AC4a);</li>
     *   <li>emits a DISTINCT {@code SANDBOX_IMAGE_STALE_REBUILD / fail} audit
     *       line (AC4b).</li>
     * </ul>
     *
     * <p>Retries are suppressed here (a no-op {@link
     * SandboxImageService.DelayedRunner}) so this test pins the single-failure
     * contract; the bounded-retry behaviour is pinned separately below.
     */
    @Test
    void failed_background_rebuild_keeps_old_image_ready_and_audits_fail(@TempDir Path tmp) throws Exception {
        ProcessExecutor executor = mock(ProcessExecutor.class);
        RecordingAudit audit = new RecordingAudit();

        when(executor.run(anyList(), any(), any(Duration.class))).thenAnswer(inv -> {
            List<String> argv = inv.getArgument(0);
            if (isClassifyInspect(argv)) {
                return new ProcessExecutor.Result(0, STALE_LABEL, ""); // STALE
            }
            if (isBuild(argv)) {
                return new ProcessExecutor.Result(2, "", "compose build blew up"); // rebuild FAILS
            }
            return new ProcessExecutor.Result(0, "", "");
        });

        SandboxImageService svc = new SandboxImageService(executor, locatorAt(Path.of("/repo")), props(), audit);
        svc.setLockPath(tmp.resolve("image-build.lock"));
        // Swallow the retry so exactly one attempt runs for this assertion.
        svc.setDelayedRunner((task, delay, unit) -> {
            /* no retry */
        });

        assertThat(svc.warm()).isEqualTo(SandboxImageState.READY);
        awaitStaleRebuild(svc, SandboxImageService.StaleRebuildStatus.FAILED);

        // AC4a — the failure does NOT flip the spawn gate to FAILED; the old
        // image is still present and spawnable.
        assertThat(svc.state())
                .as("a stale-rebuild failure must leave the gate READY (old image still usable) — NOT FAILED")
                .isEqualTo(SandboxImageState.READY);
        // AC4b — a distinct fail audit line (never a spawn_failed).
        assertThat(audit.count(AuditAction.SANDBOX_IMAGE_STALE_REBUILD, "fail")).isEqualTo(1);
    }

    /**
     * AC4c / AC11 + fix 2 — a repeatedly-failing rebuild retries in a
     * BOUNDED-rate but UNBOUNDED-duration way: the first {@code
     * imageStaleRebuildMaxAttempts} attempts use exponential backoff, after which
     * the cadence drops to the slow fixed {@code imageStaleRebuildSlowIntervalSeconds}
     * interval and keeps going — the server never permanently gives up while it
     * runs, so a long outage still self-heals without a restart. The build here
     * finally succeeds one attempt INTO the slow phase, proving the chain survived
     * past the fast cap. The gate state stays READY throughout (old image keeps
     * serving), and exactly one audit entry is emitted per failed attempt.
     */
    @Test
    void failed_rebuild_retries_fast_then_slow_interval_without_giving_up(@TempDir Path tmp) throws Exception {
        int fastAttempts = props().limits().imageStaleRebuildMaxAttempts();
        long slowInterval = props().limits().imageStaleRebuildSlowIntervalSeconds();
        long initialBackoff = props().limits().imageStaleRebuildInitialBackoffSeconds();
        int succeedOnAttempt = fastAttempts + 1; // one attempt into the slow phase

        ProcessExecutor executor = mock(ProcessExecutor.class);
        RecordingAudit audit = new RecordingAudit();
        AtomicInteger buildCount = new AtomicInteger();

        when(executor.run(anyList(), any(), any(Duration.class))).thenAnswer(inv -> {
            List<String> argv = inv.getArgument(0);
            if (isClassifyInspect(argv)) {
                return new ProcessExecutor.Result(0, STALE_LABEL, ""); // STALE on every re-classify
            }
            if (isBuild(argv)) {
                int n = buildCount.incrementAndGet();
                return n < succeedOnAttempt
                        ? new ProcessExecutor.Result(2, "", "still failing")
                        : new ProcessExecutor.Result(0, "", ""); // succeeds one attempt into the slow phase
            }
            return new ProcessExecutor.Result(0, "", "");
        });

        SandboxImageService svc = new SandboxImageService(executor, locatorAt(Path.of("/repo")), props(), audit);
        svc.setLockPath(tmp.resolve("image-build.lock"));
        // Record each scheduled delay and run every retry synchronously (ignoring
        // the real wall-clock delay) so the chain drives deterministically.
        List<Long> delays = new CopyOnWriteArrayList<>();
        svc.setDelayedRunner((task, delay, unit) -> {
            delays.add(unit.toSeconds(delay));
            task.run();
        });

        assertThat(svc.warm()).isEqualTo(SandboxImageState.READY);
        awaitStaleRebuild(svc, SandboxImageService.StaleRebuildStatus.SUCCEEDED);

        assertThat(buildCount.get())
                .as("the chain must survive past the fast cap and succeed in the slow phase")
                .isEqualTo(succeedOnAttempt);
        // One audit entry per FAILED attempt (the fast attempts); then one ok.
        assertThat(audit.count(AuditAction.SANDBOX_IMAGE_STALE_REBUILD, "fail"))
                .as("exactly one audit entry per failed attempt")
                .isEqualTo(fastAttempts);
        assertThat(audit.count(AuditAction.SANDBOX_IMAGE_STALE_REBUILD, "ok")).isEqualTo(1);
        // fix 2 — after the fast attempts the cadence became the slow fixed
        // interval rather than giving up: one schedule per failed attempt, the
        // first at the initial fast backoff and the last at the slow interval.
        assertThat(delays).hasSize(fastAttempts);
        assertThat(delays.get(0))
                .as("the first retry uses the initial fast backoff")
                .isEqualTo(initialBackoff);
        assertThat(delays.get(delays.size() - 1))
                .as("fix 2 — after the fast attempts the cadence is the slow fixed interval (never give up)")
                .isEqualTo(slowInterval);
        assertThat(svc.state()).isEqualTo(SandboxImageState.READY);
    }

    /**
     * AC5 + fix 1 — on contention the chain must NOT end. When another build
     * already holds the shared {@link ImageBuildLock}, the background rebuild
     * acquires it NON-BLOCKING, sees the contention, audits {@code skipped_locked},
     * and schedules another re-check WITHOUT consuming a retry attempt — so that
     * if the other build later fails or its process is killed the image still gets
     * rebuilt, rather than staying stale until the next server restart. It never
     * starts a second concurrent build while the lock is held.
     */
    @Test
    void stale_rebuild_on_contention_reschedules_a_recheck_without_consuming_an_attempt(@TempDir Path tmp)
            throws Exception {
        Path lock = tmp.resolve("image-build.lock");
        long initialBackoff = props().limits().imageStaleRebuildInitialBackoffSeconds();
        ProcessExecutor executor = mock(ProcessExecutor.class);
        RecordingAudit audit = new RecordingAudit();
        AtomicInteger buildCount = new AtomicInteger();

        when(executor.run(anyList(), any(), any(Duration.class))).thenAnswer(inv -> {
            List<String> argv = inv.getArgument(0);
            if (isClassifyInspect(argv)) {
                return new ProcessExecutor.Result(0, STALE_LABEL, ""); // STALE
            }
            if (isBuild(argv)) {
                buildCount.incrementAndGet();
            }
            return new ProcessExecutor.Result(0, "", "");
        });

        SandboxImageService svc = new SandboxImageService(executor, locatorAt(Path.of("/repo")), props(), audit);
        svc.setLockPath(lock);

        // Capture the re-check the contention path schedules (do NOT run it), so we
        // can assert it was scheduled rather than the chain being ended.
        AtomicReference<Runnable> recheck = new AtomicReference<>();
        List<Long> delays = new CopyOnWriteArrayList<>();
        svc.setDelayedRunner((task, delay, unit) -> {
            delays.add(unit.toSeconds(delay));
            recheck.set(task);
        });

        try (ImageBuildLock.Handle other = ImageBuildLock.tryAcquire(lock)) {
            assertThat(other.acquired())
                    .as("test precondition — the simulated other builder must hold the lock")
                    .isTrue();

            assertThat(svc.warm()).isEqualTo(SandboxImageState.READY);
            awaitStaleRebuild(svc, SandboxImageService.StaleRebuildStatus.SKIPPED_LOCKED);
            // Let the post-status schedule settle (it fires microseconds later).
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (recheck.get() == null && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
        }

        assertThat(buildCount.get())
                .as("AC5 — the background rebuild must NOT start a second concurrent build while the lock is held")
                .isZero();
        assertThat(audit.count(AuditAction.SANDBOX_IMAGE_STALE_REBUILD, "skipped_locked"))
                .as("the skip must be audited distinctly")
                .isEqualTo(1);
        // fix 1 — a re-check was SCHEDULED (the chain continues), at the contention
        // re-check cadence, and NO failed attempt was consumed.
        assertThat(recheck.get())
                .as("fix 1 — contention must schedule a re-check, not end the chain")
                .isNotNull();
        assertThat(delays).containsExactly(initialBackoff);
        assertThat(audit.count(AuditAction.SANDBOX_IMAGE_STALE_REBUILD, "fail"))
                .as("contention must NOT count as a failed attempt")
                .isZero();
        assertThat(svc.state()).isEqualTo(SandboxImageState.READY);
    }

    /**
     * fix 1 — every scheduled run re-classifies the image after taking the lock
     * and finishes WITHOUT building when it is already CURRENT, so a peer
     * process's successful build is never pointlessly repeated. Here {@code warm()}
     * sees STALE and triggers the rebuild, but by the time the background attempt
     * holds the lock the image has been relabelled CURRENT (another build finished
     * first) — the attempt must skip the build and audit {@code already_current}.
     */
    @Test
    void stale_rebuild_skips_the_build_when_reclassify_finds_image_already_current(@TempDir Path tmp) throws Exception {
        ProcessExecutor executor = mock(ProcessExecutor.class);
        RecordingAudit audit = new RecordingAudit();
        AtomicInteger classifyCount = new AtomicInteger();
        AtomicInteger buildCount = new AtomicInteger();

        when(executor.run(anyList(), any(), any(Duration.class))).thenAnswer(inv -> {
            List<String> argv = inv.getArgument(0);
            if (isClassifyInspect(argv)) {
                // First classify (warm()) sees STALE; the re-classify under the
                // lock sees CURRENT (a peer build completed in between).
                int n = classifyCount.incrementAndGet();
                return n == 1
                        ? new ProcessExecutor.Result(0, STALE_LABEL, "")
                        : new ProcessExecutor.Result(0, VERSION, ""); // label == version ⇒ CURRENT
            }
            if (isBuild(argv)) {
                buildCount.incrementAndGet();
            }
            return new ProcessExecutor.Result(0, "", "");
        });

        SandboxImageService svc = new SandboxImageService(executor, locatorAt(Path.of("/repo")), props(), audit);
        svc.setLockPath(tmp.resolve("image-build.lock"));

        assertThat(svc.warm()).isEqualTo(SandboxImageState.READY);
        awaitStaleRebuild(svc, SandboxImageService.StaleRebuildStatus.SUCCEEDED);

        assertThat(buildCount.get())
                .as("fix 1 — an already-CURRENT image under the lock must NOT be rebuilt")
                .isZero();
        assertThat(audit.count(AuditAction.SANDBOX_IMAGE_STALE_REBUILD, "already_current"))
                .as("the no-op-because-already-current outcome is audited distinctly")
                .isEqualTo(1);
        assertThat(audit.count(AuditAction.SANDBOX_IMAGE_STALE_REBUILD, "ok"))
                .as("no build ran, so no ok(build) line")
                .isZero();
        assertThat(svc.state()).isEqualTo(SandboxImageState.READY);
    }

    /**
     * A2 (re-detect on next start) — a server restart is a FRESH {@link
     * SandboxImageService} with an empty in-process guard; as long as the image
     * is still STALE (the interrupted build never completed and relabelled it),
     * the new instance re-detects STALE on {@code warm()} and re-triggers the
     * background rebuild. Here the lock is free (the dead JVM released its OS
     * advisory lock on death), so the rebuild proceeds to success.
     */
    @Test
    void next_start_redetects_stale_and_retriggers_rebuild(@TempDir Path tmp) throws Exception {
        ProcessExecutor executor = mock(ProcessExecutor.class);
        RecordingAudit audit = new RecordingAudit();
        AtomicInteger buildCount = new AtomicInteger();

        when(executor.run(anyList(), any(), any(Duration.class))).thenAnswer(inv -> {
            List<String> argv = inv.getArgument(0);
            if (isClassifyInspect(argv)) {
                return new ProcessExecutor.Result(0, STALE_LABEL, ""); // still STALE on the next start
            }
            if (isBuild(argv)) {
                buildCount.incrementAndGet();
                return new ProcessExecutor.Result(0, "", "");
            }
            return new ProcessExecutor.Result(0, "", "");
        });

        // A brand-new service instance == the next server start after an
        // interrupted rebuild (fresh in-process single-flight guard + ABSENT state).
        SandboxImageService nextStart = new SandboxImageService(executor, locatorAt(Path.of("/repo")), props(), audit);
        nextStart.setLockPath(tmp.resolve("image-build.lock")); // free lock — the dead JVM released it on death

        assertThat(nextStart.warm()).isEqualTo(SandboxImageState.READY);
        awaitStaleRebuild(nextStart, SandboxImageService.StaleRebuildStatus.SUCCEEDED);

        assertThat(buildCount.get())
                .as("A2 — the next start must re-detect STALE and re-trigger the background rebuild")
                .isEqualTo(1);
        assertThat(audit.count(AuditAction.SANDBOX_IMAGE_STALE_REBUILD, "ok")).isEqualTo(1);
    }

    // ── helpers ──────────────────────────────────────────────────────────

    /** Poll until the background stale-rebuild reaches {@code target} (or fail after a deadline). */
    private static void awaitStaleRebuild(SandboxImageService svc, SandboxImageService.StaleRebuildStatus target)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (svc.staleRebuildStatus() != target && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(svc.staleRebuildStatus())
                .as("the background stale rebuild should reach %s within the deadline", target)
                .isEqualTo(target);
    }

    /**
     * Recording {@link AuditLogger} double — captures (action, outcome) pairs so
     * the background-thread audit lines can be counted deterministically without
     * the fragility of Mockito varargs matchers. Thread-safe: the stale-rebuild
     * daemon thread writes while the test thread reads.
     */
    private static final class RecordingAudit extends AuditLogger {
        private final List<Entry> entries = new CopyOnWriteArrayList<>();

        private record Entry(AuditAction action, String outcome) {}

        @Override
        public void logEvent(AuditAction action, String outcome, Object... fields) {
            entries.add(new Entry(action, outcome));
        }

        long count(AuditAction action, String outcome) {
            return entries.stream()
                    .filter(e -> e.action() == action && outcome.equals(e.outcome()))
                    .count();
        }
    }
}

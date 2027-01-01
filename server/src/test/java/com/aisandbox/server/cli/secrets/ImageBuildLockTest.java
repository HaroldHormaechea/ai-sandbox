package com.aisandbox.server.cli.secrets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.aisandbox.server.cli.secrets.ImageBuildLock.Handle;
import com.aisandbox.server.cli.secrets.ImageBuildLock.Mode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * UC-103 — the cross-process single-flight guard {@link ImageBuildLock} (AC5).
 *
 * <p>Pinned behaviour:
 *
 * <ul>
 *   <li>A free lock {@link ImageBuildLock#tryAcquire(Path) tryAcquire} ⇒
 *       {@link Mode#ACQUIRED}; a second holder while the first is held ⇒
 *       {@link Mode#CONTENDED} (the cross-process exclusion the background
 *       stale rebuild skips on).</li>
 *   <li>Releasing (closing) the first handle frees the lock so the NEXT
 *       attempt re-acquires cleanly — the stale-lock recovery an OS advisory
 *       lock gives us for free on process death (A2).</li>
 *   <li>A lock-infra failure (the packaged state dir is absent) degrades to
 *       {@link Mode#DEGRADED} <em>without throwing</em>, so every build path
 *       that works today keeps working on its in-process guard alone — lock
 *       availability is never a precondition for building (AC6).</li>
 *   <li><b>A1 / symlink safety (fix 3)</b> — a freshly-created lock file is made
 *       world read-write so both uids can lock it, but a PRE-EXISTING file is
 *       used as-is and NEVER chmodded ({@code setPosixFilePermissions} follows
 *       symlinks, so a root chmod through a service-user-planted symlink would
 *       expose an arbitrary target). A symlink at the lock path is refused
 *       ({@link Mode#DEGRADED}) rather than followed. Cross-user sharing for a
 *       pre-existing file comes from the packaging {@code 0666} pre-create.</li>
 *   <li>The bounded-wait {@link ImageBuildLock#acquire(Path, Duration) acquire}
 *       used by the operator/first-spawn paths returns {@link Mode#CONTENDED}
 *       when the wait elapses while another holder keeps the lock.</li>
 * </ul>
 */
class ImageBuildLockTest {

    private static Path lockFileIn(Path dir) {
        return dir.resolve("image-build.lock");
    }

    private static boolean posixSupported(Path dir) {
        return Files.getFileAttributeView(dir, PosixFileAttributeView.class) != null;
    }

    // ── ACQUIRED / CONTENDED — the cross-process exclusion ───────────────

    @Test
    void free_lock_is_acquired(@TempDir Path dir) {
        try (Handle h = ImageBuildLock.tryAcquire(lockFileIn(dir))) {
            assertThat(h.mode()).isEqualTo(Mode.ACQUIRED);
            assertThat(h.acquired()).isTrue();
            assertThat(h.contended()).isFalse();
            assertThat(h.degraded()).isFalse();
        }
    }

    @Test
    void second_holder_while_first_is_held_is_contended(@TempDir Path dir) {
        Path lock = lockFileIn(dir);
        try (Handle first = ImageBuildLock.tryAcquire(lock)) {
            assertThat(first.acquired()).isTrue();
            // A second acquire while the first is held must NOT get the lock —
            // this is the "someone else is already building" signal the
            // background stale rebuild skips on (AC5).
            try (Handle second = ImageBuildLock.tryAcquire(lock)) {
                assertThat(second.mode()).isEqualTo(Mode.CONTENDED);
                assertThat(second.acquired()).isFalse();
            }
        }
    }

    @Test
    void lock_is_released_on_close_and_reacquirable(@TempDir Path dir) {
        Path lock = lockFileIn(dir);
        // Acquire then release (close) — mirrors a process dying mid-build; the
        // OS frees the advisory lock so the next start acquires cleanly (A2).
        try (Handle first = ImageBuildLock.tryAcquire(lock)) {
            assertThat(first.acquired()).isTrue();
        }
        try (Handle next = ImageBuildLock.tryAcquire(lock)) {
            assertThat(next.mode())
                    .as("a released lock must be re-acquirable (stale-lock recovery — A2)")
                    .isEqualTo(Mode.ACQUIRED);
        }
    }

    // ── DEGRADED — lock-infra failure never blocks a build (AC6) ─────────

    @Test
    void absent_state_dir_degrades_without_throwing(@TempDir Path dir) {
        // The packaged state dir does not exist (e.g. an ad-hoc run outside the
        // packaged layout, or a not-yet-provisioned host). Acquisition must
        // DEGRADE — not throw — so the caller proceeds on its in-process guard.
        Path lock = dir.resolve("missing-state-dir").resolve("image-build.lock");
        try (Handle h = ImageBuildLock.tryAcquire(lock)) {
            assertThat(h.mode()).isEqualTo(Mode.DEGRADED);
            assertThat(h.degraded()).isTrue();
            assertThat(h.acquired()).isFalse();
        }
        // The bounded-wait variant degrades identically (never throws).
        try (Handle h = ImageBuildLock.acquire(lock, Duration.ofMillis(50))) {
            assertThat(h.mode()).isEqualTo(Mode.DEGRADED);
        }
    }

    // ── A1 / fix 3 — pre-existing file used as-is, never chmodded ─────────

    @Test
    void pre_existing_restrictive_regular_file_is_lockable_and_not_chmodded(@TempDir Path dir) throws IOException {
        assumeTrue(posixSupported(dir), "POSIX FS required to exercise the symlink-safety (fix 3) no-chmod path");
        Path lock = lockFileIn(dir);
        // A pre-existing owner-only file (as root would create it under a tight umask).
        Files.createFile(lock, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));

        try (Handle h = ImageBuildLock.tryAcquire(lock)) {
            // The owning uid can still lock its own pre-existing regular file.
            assertThat(h.mode())
                    .as("a pre-existing regular lock file must still be lockable by its owner")
                    .isEqualTo(Mode.ACQUIRED);
        }

        // fix 3 — a PRE-EXISTING file must NOT be chmodded: setPosixFilePermissions
        // follows symlinks, so widening here would be a root symlink-attack vector.
        // Cross-user sharing is instead guaranteed by the packaging 0666 pre-create.
        assertThat(Files.getPosixFilePermissions(lock))
                .as("fix 3 — a pre-existing lock file's mode must be left untouched (no widening chmod)")
                .containsExactlyInAnyOrderElementsOf(PosixFilePermissions.fromString("rw-------"));
    }

    // ── fix 3 — a symlink at the lock path is refused, never followed ─────

    @Test
    void symlink_at_lock_path_degrades_and_never_touches_the_target(@TempDir Path dir) throws IOException {
        assumeTrue(posixSupported(dir), "POSIX FS required for the symlink-safety (fix 3) path");
        Path target = dir.resolve("victim");
        Files.createFile(target, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        Path link = lockFileIn(dir);
        Files.createSymbolicLink(link, target);

        try (Handle h = ImageBuildLock.tryAcquire(link)) {
            assertThat(h.mode())
                    .as("fix 3 — a symlink at the lock path must NOT be followed; degrade instead")
                    .isEqualTo(Mode.DEGRADED);
        }

        // The root-chmod/open-through-symlink vector is closed: the target is
        // untouched — its restrictive mode was not widened and it was not
        // created/opened/truncated through the link.
        assertThat(Files.getPosixFilePermissions(target))
                .as("fix 3 — the symlink target must never be chmodded (no follow)")
                .containsExactlyInAnyOrderElementsOf(PosixFilePermissions.fromString("rw-------"));
        assertThat(Files.size(target))
                .as("fix 3 — the symlink target must never be created/truncated through the link")
                .isZero();
    }

    @Test
    void tryAcquire_creates_the_lock_file_world_read_write_when_absent(@TempDir Path dir) throws IOException {
        assumeTrue(posixSupported(dir), "POSIX FS required to assert the created-file mode (A1)");
        Path lock = lockFileIn(dir);
        assertThat(Files.exists(lock)).isFalse();
        try (Handle h = ImageBuildLock.tryAcquire(lock)) {
            assertThat(h.acquired()).isTrue();
        }
        assertThat(Files.exists(lock))
                .as("the lock file is created on first acquire")
                .isTrue();
        assertThat(Files.getPosixFilePermissions(lock))
                .as("A1 — a freshly-created lock file is world read-write so both uids can lock it")
                .contains(
                        PosixFilePermission.GROUP_READ,
                        PosixFilePermission.GROUP_WRITE,
                        PosixFilePermission.OTHERS_READ,
                        PosixFilePermission.OTHERS_WRITE);
    }

    // ── bounded-wait acquire — elapses to CONTENDED while held ───────────

    @Test
    void bounded_wait_acquire_elapses_to_contended_when_held(@TempDir Path dir) {
        Path lock = lockFileIn(dir);
        try (Handle held = ImageBuildLock.tryAcquire(lock)) {
            assertThat(held.acquired()).isTrue();
            long start = System.nanoTime();
            try (Handle waiter = ImageBuildLock.acquire(lock, Duration.ofMillis(250))) {
                long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
                assertThat(waiter.mode())
                        .as("the bounded wait must give up as CONTENDED when the holder keeps the lock")
                        .isEqualTo(Mode.CONTENDED);
                assertThat(elapsedMs)
                        .as("acquire must actually wait ~the timeout before conceding")
                        .isGreaterThanOrEqualTo(200L);
            }
        }
    }

    @Test
    void bounded_wait_acquire_succeeds_once_the_holder_releases(@TempDir Path dir) throws Exception {
        Path lock = lockFileIn(dir);
        Handle held = ImageBuildLock.tryAcquire(lock);
        assertThat(held.acquired()).isTrue();
        // Release the lock shortly after a waiter starts polling.
        Thread releaser = new Thread(() -> {
            try {
                Thread.sleep(120);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            held.close();
        });
        releaser.start();
        try (Handle waiter = ImageBuildLock.acquire(lock, Duration.ofSeconds(5))) {
            assertThat(waiter.mode())
                    .as("the bounded wait must win the lock once the holder releases")
                    .isEqualTo(Mode.ACQUIRED);
        } finally {
            releaser.join(2_000);
        }
    }
}

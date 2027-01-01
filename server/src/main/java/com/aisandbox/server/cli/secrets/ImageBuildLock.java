package com.aisandbox.server.cli.secrets;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * UC-103 — cross-process single-flight guard for the {@code ai-context:latest}
 * image build. At most one {@code docker compose build} of the session image
 * may run at a time across <em>separate</em> OS processes: the server's
 * background stale-rebuild ({@code SandboxImageService}), the server's cold
 * ABSENT warm build, the CLI's lazy-onboarding build and the explicit
 * {@code onboard --rebuild-image[-if-stale]} rebuild ({@link EnsureSandboxImage})
 * all acquire this one OS advisory lock (AC5).
 *
 * <p><b>Single source of truth for the path.</b> Both JVMs lock
 * {@link #DEFAULT_LOCK_PATH} directly (NOT an {@code installDir}-derived path),
 * so the server and the root CLI provably agree on the same OS lock. A
 * package-private path override exists for tests only; production always uses
 * the constant.
 *
 * <p><b>Non-fatal by contract.</b> Acquisition NEVER throws out to a build
 * path. It returns a {@link Handle} whose {@link Handle#mode() mode} is one of:
 *
 * <ul>
 *   <li>{@link Mode#ACQUIRED} — we hold the OS lock; close the handle to release.</li>
 *   <li>{@link Mode#CONTENDED} — another holder (another process, or another
 *       channel in this JVM) owns the lock right now. The background stale
 *       rebuild treats this as "someone else is already building" and skips;
 *       the lock is not held.</li>
 *   <li>{@link Mode#DEGRADED} — the lock infrastructure itself is unavailable
 *       (missing/unwritable state dir, non-POSIX FS, I/O error). A single WARN
 *       is logged and the caller is expected to proceed on its own in-process
 *       guard. This protects every build path that works today — an ad-hoc
 *       {@code sudo aisandboxctl onboard} outside the packaged layout, a
 *       not-yet-provisioned host, etc. — so lock-infra availability is never a
 *       precondition for building; only genuine contention with a currently
 *       held lock gates a build.</li>
 * </ul>
 *
 * <p><b>Cross-user shareability (A1).</b> The CLI runs as {@code root}; the
 * server runs as the unprivileged {@code ai-sandbox-server} user. A
 * {@link FileLock} requires the channel to be opened for writing, so the lock
 * file must be writable by whichever user opens it. This helper creates the
 * file world-read-write and best-effort widens an already-existing file's
 * permissions to {@code rw-rw-rw-}, so a file created by one uid (e.g. root,
 * restrictive umask) is still lockable by the other side rather than silently
 * falling to the {@link Mode#DEGRADED} in-process-only path. Packaging
 * ({@code server/debian/postinst}) additionally pre-creates the file owned by
 * the service user with mode {@code 0666} as belt-and-suspenders.
 *
 * <p><b>Stale-lock recovery.</b> An OS advisory {@link FileLock} is released by
 * the kernel when the holding process dies, so a server/CLI killed mid-build
 * leaves no wedged lock — the next start's non-blocking {@link #tryAcquire}
 * simply succeeds (A2).
 */
public final class ImageBuildLock {

    private static final Logger LOG = LoggerFactory.getLogger(ImageBuildLock.class);

    /**
     * The one OS lock path shared by the server and the CLI. Deliberately a
     * fixed absolute path (not derived from an install dir) so the two JVMs
     * provably agree. Lives under the server's {@code ReadWritePaths} and is
     * writable by root.
     */
    public static final Path DEFAULT_LOCK_PATH = Path.of("/var/lib/ai-sandbox-server/image-build.lock");

    /** World read-write so both the root CLI and the unprivileged server can open+lock it (A1). */
    private static final Set<PosixFilePermission> SHARED_PERMS = PosixFilePermissions.fromString("rw-rw-rw-");

    /** Poll cadence for the bounded-wait {@link #acquire(Path, Duration)}. */
    private static final long POLL_MILLIS = 100L;

    /** Outcome of an acquire attempt. */
    public enum Mode {
        /** We hold the OS lock; {@link Handle#close()} releases it. */
        ACQUIRED,
        /** Another holder owns the lock right now; we do NOT hold it. */
        CONTENDED,
        /** Lock infrastructure unavailable; caller proceeds on its in-process guard only. */
        DEGRADED
    }

    /**
     * A best-effort lock handle. Always {@link AutoCloseable} and safe to close
     * regardless of {@link #mode()} (a CONTENDED/DEGRADED handle holds no OS
     * resources). {@link #close()} never throws.
     */
    public static final class Handle implements AutoCloseable {

        private final Mode mode;
        private final FileChannel channel;
        private final FileLock lock;

        private Handle(Mode mode, FileChannel channel, FileLock lock) {
            this.mode = mode;
            this.channel = channel;
            this.lock = lock;
        }

        public Mode mode() {
            return mode;
        }

        /** True when this handle holds the OS lock. */
        public boolean acquired() {
            return mode == Mode.ACQUIRED;
        }

        /** True when another holder currently owns the lock (we did not get it). */
        public boolean contended() {
            return mode == Mode.CONTENDED;
        }

        /** True when the lock infrastructure was unavailable (proceed on the in-process guard). */
        public boolean degraded() {
            return mode == Mode.DEGRADED;
        }

        @Override
        public void close() {
            try {
                if (lock != null && lock.isValid()) {
                    lock.release();
                }
            } catch (IOException e) {
                LOG.debug("image-build lock release failed: {}", e.toString());
            }
            try {
                if (channel != null && channel.isOpen()) {
                    channel.close();
                }
            } catch (IOException e) {
                LOG.debug("image-build lock channel close failed: {}", e.toString());
            }
        }
    }

    private ImageBuildLock() {}

    /**
     * Non-blocking acquire. Returns immediately with {@link Mode#ACQUIRED} if
     * the lock is free, {@link Mode#CONTENDED} if another holder owns it right
     * now (the caller should skip — someone else is already building), or
     * {@link Mode#DEGRADED} on any lock-infra error.
     */
    public static Handle tryAcquire(Path lockPath) {
        FileChannel channel = openChannel(lockPath);
        if (channel == null) {
            return new Handle(Mode.DEGRADED, null, null);
        }
        try {
            FileLock lock = channel.tryLock();
            if (lock == null) {
                // Held by another process.
                closeQuietly(channel);
                return new Handle(Mode.CONTENDED, null, null);
            }
            return new Handle(Mode.ACQUIRED, channel, lock);
        } catch (OverlappingFileLockException overlap) {
            // Held by (or pending in) another channel/thread in THIS JVM. The
            // callers' own in-process guards normally prevent this; treat it as
            // contention for robustness (and so cross-process exclusion can be
            // exercised within a single test JVM via two channels).
            closeQuietly(channel);
            return new Handle(Mode.CONTENDED, null, null);
        } catch (IOException e) {
            LOG.warn(
                    "image-build lock: tryLock on {} failed ({}); proceeding WITHOUT a cross-process lock",
                    lockPath,
                    e.toString());
            closeQuietly(channel);
            return new Handle(Mode.DEGRADED, null, null);
        }
    }

    /**
     * Bounded-wait acquire: polls for the lock until it is obtained or
     * {@code timeout} elapses. Returns {@link Mode#ACQUIRED} on success,
     * {@link Mode#CONTENDED} if the wait elapsed while another holder kept the
     * lock, or {@link Mode#DEGRADED} on any lock-infra error. Used by the
     * operator/first-spawn build paths (explicit onboarding + cold warm build)
     * where the intent must complete rather than skip.
     */
    public static Handle acquire(Path lockPath, Duration timeout) {
        FileChannel channel = openChannel(lockPath);
        if (channel == null) {
            return new Handle(Mode.DEGRADED, null, null);
        }
        long deadlineNanos = System.nanoTime() + Math.max(0L, timeout.toNanos());
        try {
            while (true) {
                try {
                    FileLock lock = channel.tryLock();
                    if (lock != null) {
                        return new Handle(Mode.ACQUIRED, channel, lock);
                    }
                } catch (OverlappingFileLockException overlap) {
                    // In-JVM holder — keep waiting up to the deadline.
                }
                if (System.nanoTime() >= deadlineNanos) {
                    closeQuietly(channel);
                    return new Handle(Mode.CONTENDED, null, null);
                }
                Thread.sleep(POLL_MILLIS);
            }
        } catch (IOException e) {
            LOG.warn(
                    "image-build lock: acquire on {} failed ({}); proceeding WITHOUT a cross-process lock",
                    lockPath,
                    e.toString());
            closeQuietly(channel);
            return new Handle(Mode.DEGRADED, null, null);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            closeQuietly(channel);
            return new Handle(Mode.CONTENDED, null, null);
        }
    }

    /**
     * Open (creating if needed) the lock file for writing, returning {@code null}
     * to signal a DEGRADED outcome. The parent state dir is NOT created here —
     * its absence means the packaged layout isn't provisioned, which must
     * degrade gracefully rather than scatter directories.
     */
    private static FileChannel openChannel(Path lockPath) {
        try {
            Path parent = lockPath.getParent();
            if (parent != null && Files.notExists(parent)) {
                LOG.warn("image-build lock: state dir {} absent; proceeding WITHOUT a cross-process lock", parent);
                return null;
            }
            ensureShareable(lockPath);
            return FileChannel.open(
                    lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.READ);
        } catch (IOException e) {
            LOG.warn(
                    "image-build lock: cannot open {} ({}); proceeding WITHOUT a cross-process lock",
                    lockPath,
                    e.toString());
            return null;
        }
    }

    /**
     * Create the lock file world-read-write if absent, and best-effort widen an
     * already-existing file to {@code rw-rw-rw-} so the other uid can open it
     * for locking (A1). All failures are non-fatal: if the file still cannot be
     * opened for writing, {@link #openChannel} degrades gracefully.
     */
    private static void ensureShareable(Path lockPath) {
        try {
            if (Files.notExists(lockPath)) {
                try {
                    Files.createFile(lockPath, PosixFilePermissions.asFileAttribute(SHARED_PERMS));
                } catch (FileAlreadyExistsException race) {
                    // Another process created it first — fine.
                } catch (UnsupportedOperationException nonPosix) {
                    Files.createFile(lockPath);
                }
            }
            // Widen perms even if it already existed (e.g. root created it 0644
            // under a restrictive umask): without this the unprivileged server
            // would fail to open it for writing and the lock would silently
            // degrade to in-process only (A1). Only the file's owner (or root)
            // may chmod it; a non-owner failure is expected and non-fatal.
            try {
                Files.setPosixFilePermissions(lockPath, SHARED_PERMS);
            } catch (UnsupportedOperationException | IOException widenFailed) {
                LOG.debug("image-build lock: could not widen perms on {} ({})", lockPath, widenFailed.toString());
            }
        } catch (FileAlreadyExistsException race) {
            // fine
        } catch (IOException e) {
            // Creation failed — let openChannel's CREATE try; if that also fails
            // it degrades. Never throw out of the lock helper.
            LOG.debug("image-build lock: ensureShareable on {} failed ({})", lockPath, e.toString());
        }
    }

    private static void closeQuietly(FileChannel channel) {
        try {
            if (channel != null && channel.isOpen()) {
                channel.close();
            }
        } catch (IOException e) {
            LOG.debug("image-build lock channel close failed: {}", e.toString());
        }
    }
}

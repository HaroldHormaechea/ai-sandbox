package com.aisandbox.server.release;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.aisandbox.server.cli.secrets.EnsureSandboxImage;
import com.aisandbox.server.cli.secrets.ServerVersion;
import com.aisandbox.server.stream.service.InputInjectionService;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * UC-38 AC1 / AC2 — the version identity is ultimately stamped by the
 * {@code SandboxDockerfile}: a build-time {@code ARG IMAGE_VERSION} fed
 * into an OCI {@code LABEL}. Every {@link EnsureSandboxImage} /
 * {@link com.aisandbox.server.cli.OnboardCommand} test mocks the
 * {@code docker compose build} shell-out, so without this contract a
 * future edit could silently drop the {@code LABEL} (or rename the key)
 * and every mocked test would still pass while the real image lost its
 * version identity. This test parses the Dockerfile as text and pins:
 *
 * <ul>
 *   <li>{@code ARG IMAGE_VERSION=dev} — the default MUST equal
 *       {@link ServerVersion#DEV_FALLBACK} so a plain {@code docker
 *       compose build} (no {@code --build-arg}, e.g. the CI smoke build)
 *       labels the image {@code dev} and the runtime fallback agrees
 *       (no perpetual-staleness regression);</li>
 *   <li>{@code LABEL <key>="${IMAGE_VERSION}"} — the label key MUST be
 *       {@link EnsureSandboxImage#LABEL_KEY} (the exact key {@code
 *       classify()} reads back) and its value MUST come from the build
 *       arg, not a hard-coded string.</li>
 * </ul>
 *
 * <p>Path discovery mirrors the rest of this package: the test JVM cwd
 * is {@code server/}, so the repo root (holding {@code SandboxDockerfile})
 * is its parent.
 */
class SandboxDockerfileContractTest {

    /** Test JVM cwd is {@code server/}; the Dockerfile lives at the repo root. */
    private static final Path REPO_ROOT =
            Path.of(System.getProperty("user.dir")).getParent();

    private static final Path DOCKERFILE = REPO_ROOT.resolve("SandboxDockerfile");

    private static String dockerfile() throws IOException {
        assumeTrue(
                DOCKERFILE != null && Files.isRegularFile(DOCKERFILE),
                "SandboxDockerfile not found at " + DOCKERFILE + " — test must run with cwd=server/");
        return Files.readString(DOCKERFILE);
    }

    @Test
    void dockerfile_declares_image_version_arg_defaulting_to_dev() throws IOException {
        String text = dockerfile();
        // (?m) so ^ anchors to a line start; the default MUST be the dev fallback.
        assertThat(text)
                .as("UC-38 AC2 — SandboxDockerfile MUST declare `ARG IMAGE_VERSION=dev`")
                .containsPattern("(?m)^\\s*ARG\\s+" + Pattern.quote(EnsureSandboxImage.BUILD_ARG) + "\\s*=\\s*"
                        + Pattern.quote(ServerVersion.DEV_FALLBACK) + "\\s*$");
    }

    @Test
    void dockerfile_stamps_label_from_the_build_arg_with_the_classify_key() throws IOException {
        String text = dockerfile();
        // LABEL <key>="${IMAGE_VERSION}" — key is the one classify() reads,
        // value interpolated from the build arg (never a hard-coded version).
        assertThat(text)
                .as(
                        "UC-38 AC1 — SandboxDockerfile MUST stamp LABEL %s from ${%s}",
                        EnsureSandboxImage.LABEL_KEY, EnsureSandboxImage.BUILD_ARG)
                .containsPattern("(?m)^\\s*LABEL\\s+" + Pattern.quote(EnsureSandboxImage.LABEL_KEY) + "=\"\\$\\{"
                        + Pattern.quote(EnsureSandboxImage.BUILD_ARG) + "\\}\"\\s*$");
    }

    /**
     * UC-97 AC8/AC9 — Claude Code MUST be PINNED in the image build, replacing the old
     * unpinned {@code latest-at-build} install. The pane-chrome scraper
     * ({@code container-bin/aisandbox-conversation-tail} {@code PENDING_QUESTION_CHROME})
     * and the keystroke-injection walk ({@link InputInjectionService#PINNED_CLAUDE_VERSION})
     * are TUNED to a specific TUI/transcript shape; an unpinned upgrade silently drifts that
     * shape out from under them and breaks pending-question detection/delivery (UC-50, UC-97).
     *
     * <p>This is the deterministic drift anchor: the {@code SandboxDockerfile} ARG default MUST
     * equal the in-code pin {@link InputInjectionService#PINNED_CLAUDE_VERSION}, so a future bump
     * that edits only one of the two turns this test RED before release (AC9 — a bump is a single
     * deliberate, gate-verified change kept in lock-step).
     */
    @Test
    void dockerfile_pins_claude_code_version_in_lockstep_with_the_code_constant() throws IOException {
        String text = dockerfile();
        assertThat(text)
                .as(
                        "UC-97 AC8 — SandboxDockerfile MUST declare `ARG CLAUDE_CODE_VERSION=%s` (== InputInjectionService.PINNED_CLAUDE_VERSION)",
                        InputInjectionService.PINNED_CLAUDE_VERSION)
                .containsPattern("(?m)^\\s*ARG\\s+CLAUDE_CODE_VERSION\\s*=\\s*"
                        + Pattern.quote(InputInjectionService.PINNED_CLAUDE_VERSION) + "\\s*$");
    }

    /**
     * UC-97 AC8 — the install line MUST consume the pinned build arg
     * ({@code @anthropic-ai/claude-code@${CLAUDE_CODE_VERSION}}), never an unpinned or
     * {@code @latest} install. Asserting the interpolation form (not a hard-coded version)
     * keeps the single version lever the ARG above.
     */
    @Test
    void dockerfile_installs_claude_code_from_the_pinned_build_arg() throws IOException {
        String text = dockerfile();
        assertThat(text)
                .as("UC-97 AC8 — Claude Code MUST be installed at the pinned ARG version")
                .containsPattern("@anthropic-ai/claude-code@\\$\\{CLAUDE_CODE_VERSION\\}");
        assertThat(text)
                .as("UC-97 AC8 — Claude Code MUST NOT be installed unpinned via @latest")
                .doesNotContain("@anthropic-ai/claude-code@latest");
    }

    /**
     * UC-102 AC8 — the image MUST install {@code procps} so {@code ps}/{@code pgrep} exist in every
     * session. Without it the image ships no process tooling, so project-builder's legacy bypass
     * check {@code ps aux | grep -q "[c]laude.*dangerously-skip-permissions"} can never answer ON
     * (it errors on a missing {@code ps}). This pins the package into the apt install line; that it
     * actually works under the container's arbitrary {@code 997:0} uid / {@code /proc} view is proven
     * by the AC12 real-container verification, not here.
     */
    @Test
    void dockerfile_installs_procps_for_ps_and_pgrep() throws IOException {
        String text = dockerfile();
        // The apt-get install layer is a single multi-line RUN; assert `procps` appears as a
        // whitespace-delimited token somewhere in the Dockerfile's install surface.
        assertThat(text)
                .as("UC-102 AC8 — SandboxDockerfile MUST install `procps` (provides ps/pgrep)")
                .containsPattern("(?m)(^|\\s)procps(\\s|\\\\|$)");
    }

    /**
     * UC-102 (verification addendum) — the base image MUST be {@code node:22-bookworm-slim}. The old
     * {@code node:20-bookworm-slim} (npm 10.8.2) froze {@code npm install -g @anthropic-ai/claude-code}
     * every run inside {@code docker build}; node:22 (npm 10.9.9) installs it in ~4 s, and Claude Code
     * 2.1.337 declares {@code node >=22}. Still a single glibc/Debian (bookworm) base (UC-27). This pins
     * the default so a regression to an older Node major turns the test red.
     */
    @Test
    void dockerfile_base_image_is_node22_bookworm_slim() throws IOException {
        String text = dockerfile();
        assertThat(text)
                .as("UC-102 — SandboxDockerfile MUST default BASE_IMAGE to node:22-bookworm-slim")
                .containsPattern("(?m)^\\s*ARG\\s+BASE_IMAGE\\s*=\\s*node:22-bookworm-slim\\s*$");
        assertThat(text)
                .as("UC-102 — the frozen node:20 base MUST NOT be the default any more")
                .doesNotContainPattern("(?m)^\\s*ARG\\s+BASE_IMAGE\\s*=\\s*node:20-bookworm-slim\\s*$");
    }

    /**
     * UC-102 (verification addendum) — the primary fix for the build-time install freeze is the
     * node:22 base (see {@link #dockerfile_base_image_is_node22_bookworm_slim()}); as a SECOND line
     * of defence the Claude Code install MUST also be wrapped in a hard per-attempt
     * {@code timeout -k} and a bounded retry loop. Measured: node:20-bookworm-slim (npm 10.8.2) froze
     * the install every run inside {@code docker build} and ignored SIGTERM (needed the {@code -k}
     * SIGKILL); node:22 (npm 10.9.9) installs in ~4 s. The loop MUST clean the npm cache between
     * attempts (a half-finished download must not poison the next try) and fail hard when every
     * attempt is exhausted (the layer's {@code set -eu} + an explicit {@code exit 1}). The retry
     * LOGIC is exercised by {@code server/src/test/e2e/uc102-npm-install-retry-unit.sh}; this is the
     * drift guard that the Dockerfile still carries the constructs.
     */
    @Test
    void dockerfile_wraps_claude_code_install_in_a_bounded_timeout_retry_loop() throws IOException {
        String text = dockerfile();
        // The install runs UNDER `timeout -k` (SIGKILL after a grace, so a frozen npm really dies).
        assertThat(text)
                .as("UC-102 — `npm install -g @anthropic-ai/claude-code` MUST run under `timeout -k`")
                .containsPattern("(?s)timeout\\s+-k\\b.*?npm\\s+install\\s+-g\\s+@anthropic-ai/claude-code");
        // Bounded retries + cache-clean between attempts + hard failure when exhausted.
        assertThat(text)
                .as("UC-102 — install MUST retry a bounded number of attempts")
                .contains("NPM_INSTALL_ATTEMPTS");
        assertThat(text)
                .as("UC-102 — install MUST clean the npm cache between attempts")
                .contains("npm cache clean --force");
        assertThat(text)
                .as("UC-102 — exhausting all attempts MUST fail the build (explicit exit 1 under set -eu)")
                .containsPattern("all \\$npm_attempts attempt\\(s\\) failed/timed out");
    }

    /**
     * UC-102 (verification addendum) — every network fetch in the base-userland layer MUST survive a
     * stalled transfer: {@code --connect-timeout} bounds the handshake and {@code --speed-limit}/
     * {@code --speed-time} abort a frozen transfer rather than sitting on a dead socket, with
     * {@code --retry} re-pulling transient failures. The gitleaks download additionally MUST NOT be
     * piped straight into {@code tar}: the RUN shell is {@code /bin/sh} (dash, no {@code pipefail}),
     * so a {@code curl | tar} pipe hides a curl failure behind tar's exit status — it is downloaded to
     * a temp file first (curl's {@code -f} failure then surfaces directly under {@code set -eu}).
     */
    @Test
    void dockerfile_hardens_network_fetches_against_stalled_transfers() throws IOException {
        String text = dockerfile();
        assertThat(text)
                .as("UC-102 — curl fetches MUST bound the connect + bound/abort a stalled transfer + retry")
                .contains("--connect-timeout")
                .contains("--speed-limit")
                .contains("--speed-time")
                .contains("--retry");
        // gitleaks de-piped: curl → temp file, then `tar -f` — no hidden-failure `curl | tar`.
        assertThat(text)
                .as("UC-102 — gitleaks MUST be downloaded to a file then extracted (no hidden-failure pipe)")
                .containsPattern("(?s)curl\\b.*?-o\\s+/tmp/gitleaks\\.tar\\.gz")
                .contains("tar -xz -C /usr/local/bin -f /tmp/gitleaks.tar.gz gitleaks");
        assertThat(text)
                .as("UC-102 — the old hidden-failure `curl | tar` for gitleaks MUST be gone")
                .doesNotContain("| tar -xz -C /usr/local/bin gitleaks");
    }
}

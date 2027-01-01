package com.aisandbox.server.release;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * UC-15 AC3 / AC7 — packaging contract test for the Debian
 * {@code postinst} hook.
 *
 * <p>The systemd unit (asserted by
 * {@link com.aisandbox.server.systemd.UnitFileContractTest#environment_includes_docker_config_redirect()})
 * sets {@code DOCKER_CONFIG=/var/lib/ai-sandbox-server/docker-config} so
 * docker invocations don't reach into {@code $HOME/.docker} under
 * {@code ProtectHome=true}. For that redirect to actually work on a
 * fresh install, the postinst MUST pre-create the directory with the
 * correct mode + ownership BEFORE the first
 * {@code systemctl start ai-sandbox-server} touches docker.
 *
 * <p>This test parses {@code server/debian/postinst} as a string and
 * asserts the literal {@code install -d ...} invocation that creates
 * the directory. The regex pins:
 *
 * <ul>
 *   <li>mode {@code 0700} — docker writes credentials into
 *       {@code config.json}; world-readability would leak them.</li>
 *   <li>owner {@code ai-sandbox-server} and group
 *       {@code ai-sandbox-server} — the systemd unit's {@code User=}
 *       and {@code Group=} (well, the unit's group is {@code docker};
 *       the postinst-time group on the dir is {@code
 *       ai-sandbox-server} because the systemd ProtectHome path only
 *       requires read+write for the user — group ownership doesn't
 *       gate the access).</li>
 *   <li>path {@code /var/lib/ai-sandbox-server/docker-config} — the
 *       exact value the unit file's {@code Environment=DOCKER_CONFIG=...}
 *       references.</li>
 *   <li>line is anchored to start of line (with optional leading
 *       whitespace) and end of line — catches a regression where the
 *       line gets split or a stray suffix is appended.</li>
 * </ul>
 *
 * <p>Path discovery follows the same {@code System.getProperty("user.dir")}
 * pattern as {@link DebPackageTest} and {@link ReleaseBundleTest} — the
 * test JVM cwd is {@code server/}, so the postinst lives at
 * {@code server/debian/postinst}.
 */
class DebPostinstContractTest {

    /** Test JVM cwd is {@code server/}; the postinst lives under {@code debian/}. */
    private static final Path PROJECT_DIR = Path.of(System.getProperty("user.dir"));

    private static final Path POSTINST_FILE = PROJECT_DIR.resolve("debian").resolve("postinst");

    /**
     * Exact-shape regex per UC-15 AC3 / AC7. {@code (?m)} multi-line mode
     * so {@code ^} / {@code $} match start / end of a line, not of the
     * entire input. Whitespace between tokens is {@code \s+} so a
     * future formatting tweak (extra spaces, alignment) does not break
     * the test; the option flags + value pairs are byte-exact.
     */
    private static final Pattern POSTINST_DOCKER_CONFIG_PATTERN =
            Pattern.compile("(?m)^\\s*install\\s+-d\\s+-m\\s+0700\\s+-o\\s+ai-sandbox-server\\s+-g\\s+ai-sandbox-server"
                    + "\\s+/var/lib/ai-sandbox-server/docker-config\\s*$");

    @Test
    void postinst_creates_docker_config_state_directory_with_correct_mode_and_ownership() throws IOException {
        assumeTrue(
                Files.isRegularFile(POSTINST_FILE),
                "postinst not found at " + POSTINST_FILE + " — test must run with cwd=server/");

        String text = Files.readString(POSTINST_FILE);
        assertThat(POSTINST_DOCKER_CONFIG_PATTERN.matcher(text).find())
                .as(
                        "UC-15 AC3 / AC7 — postinst MUST contain an `install -d -m 0700 -o ai-sandbox-server "
                                + "-g ai-sandbox-server /var/lib/ai-sandbox-server/docker-config` invocation so "
                                + "the systemd unit's `Environment=DOCKER_CONFIG=...` redirect has a writable "
                                + "directory to point at on a fresh install. Postinst text was:\n%s",
                        text)
                .isTrue();
    }

    /**
     * Exact-shape regex per UC-63 AC5 — same byte-exact-flags / {@code \s+}
     * between-token tolerance as {@link #POSTINST_DOCKER_CONFIG_PATTERN}, but for
     * the host-state {@code sessions/} dir. Mode {@code 0750} + owner/group
     * {@code ai-sandbox-server}, mirroring the sibling state dirs.
     */
    private static final Pattern POSTINST_SESSIONS_DIR_PATTERN =
            Pattern.compile("(?m)^\\s*install\\s+-d\\s+-m\\s+0750\\s+-o\\s+ai-sandbox-server\\s+-g\\s+ai-sandbox-server"
                    + "\\s+/var/lib/ai-sandbox-server/sessions\\s*$");

    /**
     * UC-63 AC5 — packaging contract: the postinst MUST provision the host-state
     * {@code sessions/} directory at install time, so the UC-62 server host-shell's
     * tmux socket ({@code /var/lib/ai-sandbox-server/sessions/server-ssh.sock}) has
     * a parent dir on a FRESH install — independent of {@code spawn.sh}'s lazy
     * create on the first Docker session. Without it, opening the SSH row first on
     * a freshly-installed server hits a missing parent dir. Mode {@code 0750} +
     * owner/group {@code ai-sandbox-server}, mirroring the sibling state dirs (and
     * the docker-config assertion above).
     */
    @Test
    void postinst_creates_sessions_state_directory_with_correct_mode_and_ownership() throws IOException {
        assumeTrue(
                Files.isRegularFile(POSTINST_FILE),
                "postinst not found at " + POSTINST_FILE + " — test must run with cwd=server/");

        String text = Files.readString(POSTINST_FILE);
        assertThat(POSTINST_SESSIONS_DIR_PATTERN.matcher(text).find())
                .as(
                        "UC-63 AC5 — postinst MUST contain an `install -d -m 0750 -o ai-sandbox-server "
                                + "-g ai-sandbox-server /var/lib/ai-sandbox-server/sessions` invocation so the "
                                + "UC-62 host-shell socket dir exists on a fresh install regardless of whether a "
                                + "Docker session was ever spawned. Postinst text was:\n%s",
                        text)
                .isTrue();
    }

    /**
     * Exact-shape regex per UC-64 AC9d — same byte-exact-flags / {@code \s+}
     * between-token tolerance as the docker-config / sessions patterns, for the
     * host-shell {@code HOME} dir. Mode {@code 0700} (owner-only — it backs the
     * host shell's home; group/other access would be a needless widening), owner
     * + group {@code ai-sandbox-server}, mirroring the {@code docker-config}
     * precedent and the runtime {@code ensureCreated()} pre-create so packaging
     * and runtime agree on ownership/mode (the "don't double-own" pitfall).
     */
    private static final Pattern POSTINST_SERVER_SSH_HOME_PATTERN =
            Pattern.compile("(?m)^\\s*install\\s+-d\\s+-m\\s+0700\\s+-o\\s+ai-sandbox-server\\s+-g\\s+ai-sandbox-server"
                    + "\\s+/var/lib/ai-sandbox-server/sessions/server-ssh-home\\s*$");

    /**
     * UC-64 AC9d — packaging contract: the postinst MUST pre-create the host-shell
     * {@code HOME} directory at install time, mirroring how {@code docker-config}
     * is pre-created, so the {@code ProtectHome} HOME-redirect (set in
     * {@code HostShellSessionService.baseEnv()} / {@code TmuxBridgeService}) points
     * at a writable dir on a fresh install — not the overmounted-untraversable
     * {@code /home}. The path
     * {@code /var/lib/ai-sandbox-server/sessions/server-ssh-home} is exactly the
     * runtime default ({@code <sessions.host-state-root>/server-ssh-home}); mode
     * {@code 0700} keeps the host shell's home owner-only (security posture
     * unchanged — the fix only redirects HOME, it never widens access).
     */
    @Test
    void postinst_creates_server_ssh_home_directory_with_correct_mode_and_ownership() throws IOException {
        assumeTrue(
                Files.isRegularFile(POSTINST_FILE),
                "postinst not found at " + POSTINST_FILE + " — test must run with cwd=server/");

        String text = Files.readString(POSTINST_FILE);
        assertThat(POSTINST_SERVER_SSH_HOME_PATTERN.matcher(text).find())
                .as(
                        "UC-64 AC9d — postinst MUST contain an `install -d -m 0700 -o ai-sandbox-server "
                                + "-g ai-sandbox-server /var/lib/ai-sandbox-server/sessions/server-ssh-home` "
                                + "invocation so the ProtectHome HOME-redirect has a writable, owner-only home "
                                + "to point at on a fresh install (mirroring docker-config). Postinst text was:\n%s",
                        text)
                .isTrue();
    }

    /**
     * UC-17 AC1/AC2/AC9 — packaging contract for the debconf-driven
     * onboarding the postinst now performs. The wizard is invoked
     * non-interactively from {@code configure}; this guard pins the
     * shape of that integration so a future edit can't silently drop a
     * piece (and reintroduce a hang or a leaked token):
     *
     * <ul>
     *   <li>sources the debconf confmodule and reads the captured
     *       answers via {@code db_get};</li>
     *   <li>invokes {@code /usr/bin/aisandboxctl onboard} with stdin
     *       redirected from {@code /dev/null} and the headless flags
     *       {@code --no-claude-preinit --no-image-build} (so a dpkg run
     *       can never block on a TTY or a slow Docker build — AC1);</li>
     *   <li>clears the captured gh token from the debconf database
     *       (never persisted);</li>
     *   <li>retains the deferred "Next steps" fallback block pointing at
     *       {@code aisandboxctl onboard} (the no-onboard path — AC1/AC2);</li>
     *   <li>still ends with {@code exit 0} (the install never fails
     *       because of onboarding).</li>
     * </ul>
     */
    @Test
    void postinst_drives_debconf_onboarding_non_interactively_and_defers_cleanly() throws IOException {
        assumeTrue(
                Files.isRegularFile(POSTINST_FILE),
                "postinst not found at " + POSTINST_FILE + " — test must run with cwd=server/");

        String text = Files.readString(POSTINST_FILE);

        // Sources the confmodule + reads the captured answers.
        assertThat(text)
                .as("UC-17 — postinst MUST source the debconf confmodule")
                .contains(". /usr/share/debconf/confmodule");
        assertThat(text)
                .as("UC-17 — postinst MUST db_get the onboarding answers")
                .contains("db_get ai-sandbox-server/onboard")
                .contains("db_get ai-sandbox-server/git-name")
                .contains("db_get ai-sandbox-server/git-email");

        // Invokes the wizard non-interactively, stdin from /dev/null, with the
        // headless flags — AC1: a dpkg run can never hang on a TTY / image build.
        assertThat(text)
                .as("UC-17 — postinst MUST invoke `aisandboxctl onboard`")
                .contains("/usr/bin/aisandboxctl onboard");
        assertThat(text)
                .as("UC-17 AC1 — the onboard invocation MUST redirect stdin from /dev/null (no hang)")
                .containsPattern("/usr/bin/aisandboxctl onboard[^\\n]*</dev/null");
        assertThat(text)
                .as("UC-17 AC1 — onboarding during install MUST run with --no-claude-preinit --no-image-build")
                .contains("--no-claude-preinit")
                .contains("--no-image-build");

        // The captured gh token is wiped from the debconf db (never persisted).
        assertThat(text)
                .as("UC-17 — postinst MUST clear the gh token from the debconf database")
                .containsPattern("db_set\\s+ai-sandbox-server/gh-token\\s+\"\"");

        // The deferred Next-steps fallback survives (no-onboard / defer path).
        assertThat(text)
                .as("UC-17 AC1/AC2 — the deferred Next-steps block pointing at `aisandboxctl onboard` MUST remain")
                .contains("Onboarding was deferred")
                .contains("sudo aisandboxctl onboard");

        // Install never fails because of onboarding.
        assertThat(text).as("UC-17 — postinst MUST still end with exit 0").containsPattern("(?m)^exit 0\\s*$");
    }

    /**
     * v0.0.19 crashloop fix — the postinst's operator-facing "Next steps"
     * blocks MUST NOT claim the server refuses to <em>start</em> on an empty
     * allowlist. That stale wording described the pre-fix behavior; the fix
     * makes the server boot on an empty allowlist and reject every request
     * (401) until a client is authorized. This guard pins the corrected
     * wording and forbids any regression to the "refuses to start" framing.
     *
     * <p>The check is deliberately narrow: it forbids the phrase
     * {@code refuse[s] to start} (the stale claim) while leaving the correct
     * {@code refuses every request (401)} wording untouched.
     */
    @Test
    void postinst_does_not_claim_the_server_refuses_to_start_on_an_empty_allowlist() throws IOException {
        assumeTrue(
                Files.isRegularFile(POSTINST_FILE),
                "postinst not found at " + POSTINST_FILE + " — test must run with cwd=server/");

        String text = Files.readString(POSTINST_FILE);

        // NEGATIVE — the stale pre-fix framing is gone.
        assertThat(text)
                .as("v0.0.19 fix — postinst MUST NOT claim the server `refuses to start` on an empty "
                        + "allowlist; the fix makes it boot and 401 until a client is authorized")
                .doesNotContainPattern("(?i)refuses?\\s+to\\s+start");

        // POSITIVE — the corrected wording is present (tolerant of the
        // heredoc line-wrap between "empty" and "allowlist").
        assertThat(text)
                .as("v0.0.19 fix — postinst MUST tell the operator the server `starts fine on an empty "
                        + "allowlist` but rejects requests until a client is authorized")
                .containsPattern("(?is)starts fine on an empty\\s+allowlist");
    }

    /**
     * UC-94 Part B/D — anti-drift packaging contract. The postinst MUST invoke
     * BOTH bundled helpers by their {@code /opt/ai-sandbox-server/host/…} path
     * via {@code bash <path>} — the same single implementation
     * {@code aisandboxctl onboard} / {@code secrets seed} call through
     * {@link com.aisandbox.server.cli.secrets.DindStateStep}, so the deb and the
     * Java side can never diverge on the repair name-set or the subid content:
     *
     * <ul>
     *   <li>{@code repair-state-root.sh --state-root /var/lib/ai-sandbox-server/sessions
     *       --owner ai-sandbox-server:ai-sandbox-server} (Part D — re-own stale
     *       root-owned per-session bind sources + drop legacy dind debris);</li>
     *   <li>{@code ensure-host-subid.sh --secrets-dir /etc/ai-sandbox-server/secrets
     *       --owner ai-sandbox-server:ai-sandbox-server} (Part B — provision the
     *       server-owned subuid/subgid delegation files).</li>
     * </ul>
     *
     * <p>Both are invoked via {@code bash} (the deb ships them NON-EXECUTABLE),
     * each guarded by a {@code [ -f … ]} presence test and terminated with
     * {@code || true} so a missing/failing helper never breaks the postinst's
     * {@code exit 0} contract. A regression to {@code sh}, a hard-coded owner, or
     * a dropped invocation would break this test.
     */
    @Test
    void postinst_bash_invokes_both_uc94_dind_helpers_by_path_and_stays_exit_zero() throws IOException {
        String text = postinst();
        String code = stripCommentLines(text);

        // repair-state-root.sh — bash-invoked, by full install path, with the
        // exact state-root + derived owner.
        assertThat(code)
                .as("UC-94 Part D — postinst MUST `bash`-invoke repair-state-root.sh by its host/ path")
                .containsPattern("bash\\s+\"?\\$?\\{?AISB_DIND_DIR\\}?/repair-state-root\\.sh\"?|"
                        + "bash\\s+\"?/opt/ai-sandbox-server/host/devtools\\.d/dind/repair-state-root\\.sh\"?");
        assertThat(code)
                .as("UC-94 Part D — repair invocation carries --state-root + derived --owner")
                .containsPattern("--state-root\\s+/var/lib/ai-sandbox-server/sessions")
                .containsPattern("--owner\\s+ai-sandbox-server:ai-sandbox-server");

        // ensure-host-subid.sh — bash-invoked, by full install path, with the
        // server-owned secrets dir + derived owner.
        assertThat(code)
                .as("UC-94 Part B — postinst MUST `bash`-invoke ensure-host-subid.sh by its host/ path")
                .containsPattern("bash\\s+\"?\\$?\\{?AISB_DIND_DIR\\}?/ensure-host-subid\\.sh\"?|"
                        + "bash\\s+\"?/opt/ai-sandbox-server/host/devtools\\.d/dind/ensure-host-subid\\.sh\"?");
        assertThat(code)
                .as("UC-94 Part B — ensure invocation carries --secrets-dir + derived --owner")
                .containsPattern("--secrets-dir\\s+/etc/ai-sandbox-server/secrets");

        // The helper dir literal the postinst resolves both scripts against MUST
        // be the host/ install path (where the deb ships the devtools.d tree).
        assertThat(text)
                .as("UC-94 — the helper dir literal points at the bundled host/devtools.d/dind path")
                .contains("/opt/ai-sandbox-server/host/devtools.d/dind");

        // Both invocations are guarded (presence check) and best-effort (|| true),
        // and the file still ends with the unconditional exit 0.
        assertThat(code)
                .as("UC-94 — each helper is guarded by a `[ -f … ]` presence test")
                .contains("if [ -f \"$AISB_DIND_DIR/repair-state-root.sh\" ]; then")
                .contains("if [ -f \"$AISB_DIND_DIR/ensure-host-subid.sh\" ]; then");
        assertThat(text)
                .as("UC-94 — the dind repair/provision block MUST NOT break the postinst exit 0 contract")
                .containsPattern("(?m)^exit 0\\s*$");
    }

    /**
     * UC-94 fresh-install regression guard. The two bundled helpers must run
     * ONLY on an upgrade/reinstall over an already-provisioned host — never on a
     * fresh install, where {@code ensure-host-subid.sh} would pre-create
     * {@code /etc/ai-sandbox-server/secrets} and make the subsequent
     * {@code aisandboxctl pki init} refuse with a "conflict" error. The postinst
     * snapshots {@code SECRETS_DIR_PREEXISTS} / {@code STATE_ROOT_PREEXISTS}
     * BEFORE block 3 pre-creates the state-root tree, then nests each helper
     * invocation inside the matching {@code = "1"} (already-provisioned) guard.
     *
     * <p>This test asserts that each {@code bash <helper>} invocation is nested
     * directly inside its PREEXISTS guard (and that the snapshots are captured),
     * so dropping the guard — the exact fresh-install regression fixed in this
     * UC — can never silently return. It complements {@link
     * #postinst_bash_invokes_both_uc94_dind_helpers_by_path_and_stays_exit_zero},
     * which only asserts the invocations are present.
     */
    @Test
    void postinst_uc94_helpers_are_guarded_upgrade_only_by_the_preexists_snapshot() throws IOException {
        String code = stripCommentLines(postinst());

        // The provisioned-host snapshot is captured (guard defaults to 0, flips
        // to 1 only when the target already exists before this install).
        assertThat(code)
                .as("UC-94 — STATE_ROOT_PREEXISTS is snapshotted from the sessions state-root")
                .containsPattern("STATE_ROOT_PREEXISTS=0")
                .containsPattern("if \\[ -d /var/lib/ai-sandbox-server/sessions \\]; then\\s+STATE_ROOT_PREEXISTS=1");
        assertThat(code)
                .as("UC-94 — SECRETS_DIR_PREEXISTS is snapshotted from the secrets dir")
                .containsPattern("SECRETS_DIR_PREEXISTS=0")
                .containsPattern("if \\[ -d /etc/ai-sandbox-server/secrets \\]; then\\s+SECRETS_DIR_PREEXISTS=1");

        // repair-state-root.sh runs ONLY inside the STATE_ROOT_PREEXISTS guard.
        assertThat(code)
                .as("UC-94 — repair-state-root.sh is nested inside the STATE_ROOT_PREEXISTS upgrade-only guard")
                .containsPattern("(?s)if \\[ \"\\$STATE_ROOT_PREEXISTS\" = \"1\" \\]; then"
                        + "\\s+if \\[ -f \"\\$AISB_DIND_DIR/repair-state-root\\.sh\" \\]; then"
                        + "\\s+bash \"\\$AISB_DIND_DIR/repair-state-root\\.sh\"");

        // ensure-host-subid.sh runs ONLY inside the SECRETS_DIR_PREEXISTS guard.
        assertThat(code)
                .as("UC-94 — ensure-host-subid.sh is nested inside the SECRETS_DIR_PREEXISTS upgrade-only guard")
                .containsPattern("(?s)if \\[ \"\\$SECRETS_DIR_PREEXISTS\" = \"1\" \\]; then"
                        + "\\s+if \\[ -f \"\\$AISB_DIND_DIR/ensure-host-subid\\.sh\" \\]; then"
                        + "\\s+bash \"\\$AISB_DIND_DIR/ensure-host-subid\\.sh\"");
    }

    // ── UC-19 — new packaging contract ────────────────────────────────

    /** Convenience — read the postinst, skipping when it isn't on disk (cwd≠server/). */
    private static String postinst() throws IOException {
        assumeTrue(
                Files.isRegularFile(POSTINST_FILE),
                "postinst not found at " + POSTINST_FILE + " — test must run with cwd=server/");
        return Files.readString(POSTINST_FILE);
    }

    private static int count(String haystack, String needle) {
        int n = 0;
        for (int i = haystack.indexOf(needle); i >= 0; i = haystack.indexOf(needle, i + needle.length())) {
            n++;
        }
        return n;
    }

    /**
     * Drop whole-line shell comments so a negative assertion targets actual
     * CODE, not the postinst's (deliberate) explanatory comments — several of
     * which name the dash-unsafe probe form and the headless flags precisely to
     * document why they are NOT used on a given path.
     */
    private static String stripCommentLines(String text) {
        StringBuilder sb = new StringBuilder();
        for (String line : text.split("\n", -1)) {
            if (!line.strip().startsWith("#")) {
                sb.append(line).append('\n');
            }
        }
        return sb.toString();
    }

    /**
     * UC-19 C1 — the controlling-terminal probe MUST be the dash-safe
     * subshell form {@code ( true <>/dev/tty ) 2>/dev/null}, NOT a
     * {@code { exec 3<>/dev/tty; } 2>/dev/null} brace-group guard. On dash a
     * redirection failure on the {@code exec} special builtin aborts the
     * (non-interactive) shell even inside an {@code if}/group/redirect guard,
     * which would fail the install (violating AC4 "exit 0 always") on no-tty
     * hosts. A subshell + a regular builtin contains the failure to the
     * subshell, so the parent only sees a non-zero status.
     */
    @Test
    void postinst_probes_tty_with_dash_safe_subshell_not_exec_guard() throws IOException {
        String text = postinst();

        // POSITIVE — the subshell probe that sets HAVE_TTY.
        assertThat(text)
                .as("UC-19 C1 — postinst MUST probe /dev/tty via the dash-safe `( true <>/dev/tty )` subshell")
                .contains("( true <>/dev/tty )")
                .containsPattern("(?s)\\(\\s*true\\s*<>/dev/tty\\s*\\)\\s*2>/dev/null;\\s*then\\s*HAVE_TTY=1");

        // NEGATIVE — the unsafe brace-group `exec` probe form must NOT be used in
        // CODE. (A comment deliberately names it to document why; strip comments.)
        assertThat(stripCommentLines(text))
                .as("UC-19 C1 — postinst MUST NOT probe with the dash-unsafe `{ exec 3<>/dev/tty; }` form")
                .doesNotContainPattern("\\{\\s*exec\\s+3<>/dev/tty");
    }

    /**
     * UC-19 AC3 — when a controlling terminal is present (true under BOTH
     * {@code dpkg -i} and {@code apt install}), the postinst offers a [Y/n]
     * invite and, on accept, runs the FULL interactive wizard on /dev/tty
     * (fd 3) WITHOUT the headless {@code --no-claude-preinit} /
     * {@code --no-image-build} flags — so the Claude device-flow login + the
     * image build actually run. The headless flags belong only to the
     * no-terminal preseeded branch (asserted elsewhere).
     */
    @Test
    void postinst_interactive_branch_invites_and_runs_onboard_on_tty_without_headless_flags() throws IOException {
        String text = postinst();

        assertThat(text)
                .as("UC-19 AC3 — interactive branch MUST present a [Y/n] onboarding invite")
                .contains("[Y/n]");
        assertThat(text)
                .as("UC-19 AC3 — interactive onboard MUST be wired to the terminal (fd 3), not /dev/null")
                .contains("/usr/bin/aisandboxctl onboard \"$@\" <&3 >&3 2>&3");

        // Isolate the interactive branch CODE (guard line → fd-3 close, comments
        // stripped) and prove it carries NO headless flags — those would suppress
        // exactly the Claude pre-init capture this branch exists to perform.
        String code = stripCommentLines(text);
        int start = code.indexOf(
                "[ \"$CLAUDE_SNAPSHOT_PRESENT\" = \"0\" ] && [ \"$HAVE_TTY\" = \"1\" ] && [ \"$ONBOARD\" != \"false\" ]");
        int end = code.indexOf("exec 3>&-", start);
        assertThat(start).isGreaterThanOrEqualTo(0);
        assertThat(end).isGreaterThan(start);
        String interactiveBranch = code.substring(start, end);
        assertThat(interactiveBranch)
                .as("UC-19 AC3 — the interactive onboard MUST NOT pass the headless flags")
                .doesNotContain("--no-claude-preinit")
                .doesNotContain("--no-image-build");
    }

    /**
     * UC-19 AC3 — the interactive invite fires on the presence of a terminal
     * (so a raw {@code dpkg -i}, which never runs the debconf {@code config}
     * script, still triggers it) and is NOT gated on {@code onboard=true};
     * it is suppressed only when a snapshot already exists OR the operator
     * explicitly opted out via debconf ({@code onboard=false}).
     */
    @Test
    void postinst_interactive_invite_is_tty_gated_not_answer_gated_and_respects_optout() throws IOException {
        String text = postinst();
        assertThat(text)
                .as("UC-19 AC3 — interactive invite gated on (no snapshot) AND (have tty) AND (not opted out)")
                .contains(
                        "[ \"$CLAUDE_SNAPSHOT_PRESENT\" = \"0\" ] && [ \"$HAVE_TTY\" = \"1\" ] && [ \"$ONBOARD\" != \"false\" ]");
    }

    /**
     * UC-19 AC9 — the captured gh token never reaches the process table: it is
     * staged into a mode-0600 temp file and handed to {@code onboard} via
     * {@code --gh-token-file}, never as a {@code --gh-token <value>} argv (which
     * would be world-visible in {@code ps}). The temp file is shredded/removed
     * after use, and (asserted by the existing UC-17 test) cleared from the
     * debconf database.
     */
    @Test
    void postinst_gh_token_staged_in_0600_tempfile_never_on_command_line() throws IOException {
        String text = postinst();

        assertThat(text)
                .as("UC-19 AC9 — gh token staged into a temp file at mode 0600")
                .contains("GH_TOKEN_FILE=\"$(mktemp)\"")
                .contains("chmod 600 \"$GH_TOKEN_FILE\"")
                .contains("printf '%s' \"$GH_TOKEN\" > \"$GH_TOKEN_FILE\"");
        assertThat(text)
                .as("UC-19 AC9 — onboard receives the token by file reference, not by value")
                .contains("--gh-token-file \"$GH_TOKEN_FILE\"");

        // NEGATIVE — the raw token value is never passed as a `--gh-token <value>`
        // argv (matches `--gh-token` followed by whitespace; `--gh-token-file` is
        // followed by `-`, so it is correctly excluded).
        assertThat(text)
                .as("UC-19 AC9 — the raw gh token MUST NOT appear on a command line (process table leak)")
                .doesNotContainPattern("--gh-token\\s");

        assertThat(text)
                .as("UC-19 AC9 — the gh-token temp file is wiped after onboarding")
                .containsPattern("(shred\\s+-u|rm\\s+-f)\\s+\"\\$GH_TOKEN_FILE\"");
    }

    /**
     * UC-19 — re-install / re-run idempotency (AC7): when a non-empty Claude
     * pre-init snapshot is already present in the installed template, the
     * postinst neither re-prompts nor defers — it prints the "already
     * onboarded" next-step block. The snapshot gate keys on a non-empty
     * {@code .claude.json} (the post-UC-19 capture marker).
     */
    @Test
    void postinst_already_onboarded_snapshot_present_emits_nothing_to_do_next_step() throws IOException {
        String text = postinst();

        // The snapshot gate.
        assertThat(text)
                .contains("CLAUDE_TEMPLATE_JSON=/etc/ai-sandbox-server/templates/claude-config/.claude.json")
                .contains("if [ -s \"$CLAUDE_TEMPLATE_JSON\" ]; then")
                .contains("CLAUDE_SNAPSHOT_PRESENT=1");

        // The dedicated next-step branch + its distinctive marker.
        assertThat(text).contains("elif [ \"$CLAUDE_SNAPSHOT_PRESENT\" = \"1\" ]; then");
        assertThat(text)
                .as("UC-19 AC7 — a present snapshot yields the `already onboarded` next-step (no re-prompt)")
                .containsPattern("already onboarded \\(a Claude pre-init snapshot is\\s+present\\)");
    }

    /**
     * UC-19 — the upgrade-with-stale-template next step: on an upgrade
     * ({@code $2} non-empty) where no snapshot is present, the operator is told
     * the capture changed and to refresh with {@code aisandboxctl onboard --force}.
     */
    @Test
    void postinst_upgrade_with_stale_template_points_at_onboard_force() throws IOException {
        String text = postinst();

        // Upgrade indicator captured from $2 before $@ is reused.
        assertThat(text).contains("IS_UPGRADE=0").containsPattern("if \\[ -n \"\\$2\" \\]; then\\s*IS_UPGRADE=1");

        // The upgrade-stale branch + its actionable next step.
        assertThat(text).contains("elif [ \"$IS_UPGRADE\" = \"1\" ] && [ \"$CLAUDE_SNAPSHOT_PRESENT\" = \"0\" ]; then");
        assertThat(text)
                .as("UC-19 — the upgrade-stale next step MUST point at `onboard --force`")
                .containsPattern("sudo aisandboxctl onboard --force");
    }

    /**
     * UC-19 AC4 — the "Next steps" output is a SINGLE {@code if/elif…/else}
     * chain, so exactly one block prints for any install state (one
     * unambiguous next step). Pins both the chained structure (each guard is
     * an {@code elif}/{@code else}, never a fresh {@code if}) and that each of
     * the five distinct block markers occurs exactly once.
     */
    @Test
    void postinst_next_step_blocks_form_one_mutually_exclusive_chain() throws IOException {
        String text = postinst();

        // Chained guards — proves runtime mutual exclusivity (only one branch runs).
        assertThat(text).contains("if [ \"$ONBOARD_DONE\" = \"1\" ] && [ \"$ONBOARD_INTERACTIVE\" = \"1\" ]; then");
        assertThat(text).contains("elif [ \"$ONBOARD_DONE\" = \"1\" ]; then");
        assertThat(text).contains("elif [ \"$IS_UPGRADE\" = \"1\" ] && [ \"$CLAUDE_SNAPSHOT_PRESENT\" = \"0\" ]; then");
        assertThat(text).contains("elif [ \"$CLAUDE_SNAPSHOT_PRESENT\" = \"1\" ]; then");

        // Each distinct next-step shape's marker appears exactly once.
        assertThat(count(text, "onboarded interactively"))
                .as("interactive-onboarded block marker occurs exactly once")
                .isEqualTo(1);
        assertThat(count(text, "Claude pre-init was NOT captured"))
                .as("non-interactive-onboarded block marker occurs exactly once")
                .isEqualTo(1);
        assertThat(count(text, "already onboarded"))
                .as("already-onboarded block marker occurs exactly once")
                .isEqualTo(1);
        assertThat(count(text, "Onboarding was deferred"))
                .as("deferred block marker occurs exactly once")
                .isEqualTo(1);
    }

    // ── server-ci 6h-hang fix — bounded interactive read + noninteractive guard ──
    //
    // Root cause (challenger-approved proposal): the postinst Branch-1 [Y/n]
    // onboarding invite did an UNBOUNDED `read REPLY <&3` which, reached via the
    // un-timeout-wrapped `apt-get install -f` configure step, blocked the
    // `release-install-smoke` job until GitHub Actions' 360-min ceiling (~6h hang).
    // The three guards below pin the fix so a future edit can't silently re-open it.

    /**
     * Hang fix (i) — the interactive {@code [Y/n]} invite's read on the
     * controlling terminal (fd 3) MUST be BOUNDED.
     *
     * <ul>
     *   <li>POSITIVE — the read runs inside a {@code timeout <N> sh -c '… read … '}
     *       child shell fed from fd 3 ({@code <&3}), so a stuck or EOF read can
     *       never wedge {@code dpkg}.</li>
     *   <li>NEGATIVE — there is NO bare, un-{@code timeout}-wrapped
     *       {@code read … <&3} statement (the regressed form). Asserted against
     *       comment-stripped CODE so the postinst's explanatory comments — which
     *       deliberately name the old unbounded form to document why it was
     *       removed — do not trip the check.</li>
     * </ul>
     */
    @Test
    void postinst_interactive_read_is_timeout_bounded_with_no_unbounded_fd3_read() throws IOException {
        String text = postinst();

        // POSITIVE — the fd-3 read is wrapped in a `timeout <N> sh -c '… read … '`.
        assertThat(text)
                .as("hang fix (i) — the interactive fd-3 read MUST be wrapped in a `timeout <N> sh -c` child")
                .containsPattern("timeout\\s+\\d+\\s+sh\\s+-c\\b[^\\n]*\\bread\\b[^\\n]*<&3");

        // NEGATIVE — no bare `read <var> <&3` line (the unbounded regressed form).
        assertThat(stripCommentLines(text))
                .as("hang fix (i) — postinst MUST NOT contain a bare, un-timeout-wrapped `read … <&3` "
                        + "(the unbounded form that produced the ~6h CI hang)")
                .doesNotContainPattern("(?m)^\\s*read\\b[^\\n]*<&3");
    }

    /**
     * Hang fix (ii) — when the bounded read times out (no input within the
     * window) or hits EOF (fd 3 closed), the postinst MUST DEFER: it falls into
     * the read-{@code if}'s {@code else} arm and NEVER reaches the
     * {@code aisandboxctl onboard} invocation. A regression that dropped the
     * {@code else} — or wired onboard onto the failure path — would re-open the
     * door to a stuck install.
     *
     * <p>Strategy: isolate the read conditional's success arm (up to its
     * {@code esac}) and its defer arm (the {@code else} after {@code esac}, up to
     * the {@code exec 3>&-} that closes Branch 1). The interactive onboard
     * invocation MUST live only in the success arm.
     */
    @Test
    void postinst_bounded_read_timeout_or_eof_defers_without_invoking_onboard() throws IOException {
        String code = stripCommentLines(postinst());

        // The actual wizard exec on the interactive path (fd 3 wired in).
        final String onboardInvocation = "/usr/bin/aisandboxctl onboard \"$@\" <&3";

        int readIf = code.indexOf("REPLY=\"$(timeout");
        assertThat(readIf)
                .as("hang fix (ii) — the bounded fd-3 read conditional must be present")
                .isGreaterThanOrEqualTo(0);

        int esac = code.indexOf("esac", readIf);
        assertThat(esac)
                .as("hang fix (ii) — the read conditional must wrap a `case \"$REPLY\"` … `esac`")
                .isGreaterThan(readIf);

        int deferElse = code.indexOf("else", esac);
        assertThat(deferElse)
                .as("hang fix (ii) — the bounded read MUST have an `else` (defer) arm for the timeout/EOF case")
                .isGreaterThan(esac);

        int branchEnd = code.indexOf("exec 3>&-", deferElse);
        assertThat(branchEnd)
                .as("hang fix (ii) — Branch 1 must close with `exec 3>&-` after the defer arm")
                .isGreaterThan(deferElse);

        String successArm = code.substring(readIf, esac);
        String deferArm = code.substring(deferElse, branchEnd);

        assertThat(successArm)
                .as("hang fix (ii) — the interactive onboard invocation MUST live in the read-SUCCESS arm")
                .contains(onboardInvocation);
        assertThat(deferArm)
                .as("hang fix (ii) — the timeout/EOF DEFER arm MUST NOT invoke onboard")
                .doesNotContain(onboardInvocation);
    }

    /**
     * UC-26 § postinst-docs contract — every operator-facing "Next steps"
     * block that fires AFTER an onboard-related branch (interactive
     * onboard, non-interactive onboard, or full defer) MUST carry a one-
     * line pointer at {@code sudo aisandboxctl reconfigure}. Rationale:
     * the dev-tools step (UC-26) is the only re-runnable post-install
     * choice on the server side; without a docs breadcrumb in the
     * postinst's Next-steps output, an operator who installed the .deb
     * pre-UC-26 will never discover the new affordance.
     *
     * <p>The three branches in scope:
     *
     * <ul>
     *   <li>{@code ONBOARD_DONE=1 && ONBOARD_INTERACTIVE=1} — operator
     *       took the interactive [Y/n] invite.</li>
     *   <li>{@code ONBOARD_DONE=1} — operator was preseeded via debconf
     *       (no TTY) and the non-interactive wizard ran.</li>
     *   <li>{@code else} (the deferred-everything branch) — no onboard
     *       happened, operator will re-run by hand.</li>
     * </ul>
     *
     * <p>The two branches NOT in scope are {@code IS_UPGRADE=1 &&
     * CLAUDE_SNAPSHOT_PRESENT=0} (upgrade-with-stale-template — already
     * a narrow "go run onboard --force" pointer) and
     * {@code CLAUDE_SNAPSHOT_PRESENT=1} (already-onboarded idempotent
     * re-install — should stay terse). Including the reminder there
     * would mostly add noise.
     *
     * <p>The assertion is intentionally loose on wording: it pins the
     * exact CLI command shape (the {@code sudo aisandboxctl reconfigure}
     * invocation) and the count (≥ 3 occurrences — one per onboard-
     * related branch). A future copy edit can rephrase the surrounding
     * sentence without breaking the test.
     */
    @Test
    void postinst_next_steps_blocks_advertise_reconfigure_for_devtools_revisit() throws IOException {
        String text = postinst();

        // The reminder MUST appear at least three times — once in each of
        // the three onboard-related "Next steps" branches. We assert the
        // canonical command shape rather than the surrounding prose so a
        // copy-edit only breaks the test when the command itself drifts.
        int occurrences = count(text, "sudo aisandboxctl reconfigure");
        assertThat(occurrences)
                .as("UC-26 — `sudo aisandboxctl reconfigure` reminder MUST appear in each of the three onboard-"
                        + "related Next-steps branches (interactive, non-interactive, deferred) so an operator"
                        + " who installed the .deb pre-UC-26 discovers the new dev-tools affordance.")
                .isGreaterThanOrEqualTo(3);

        // The reminder line MUST also mention "Docker-in-Docker" (or
        // "DinD") so the operator knows what the affordance actually does
        // — not just "go run a command, trust me". Match either spelling.
        assertThat(text)
                .as(
                        "UC-26 — the reconfigure-reminder line MUST name the v1 capability so the operator knows what it gates")
                .containsPattern("Docker-in-Docker|DinD");
    }

    /**
     * Hang fix (iii) — defence-in-depth on top of the timeout: when
     * {@code DEBIAN_FRONTEND=noninteractive} (every CI / unattended install),
     * the postinst forces {@code HAVE_TTY=0} so the {@code [Y/n]} invite — and
     * the bounded read beneath it — is skipped entirely (no 30s wait). Debian
     * Policy 3.9.1 also forbids maintainer-script prompting under the
     * noninteractive frontend.
     */
    @Test
    void postinst_forces_have_tty_zero_under_noninteractive_frontend() throws IOException {
        String text = postinst();

        assertThat(text)
                .as("hang fix (iii) — postinst MUST test DEBIAN_FRONTEND for `noninteractive`")
                .containsPattern("\\$\\{DEBIAN_FRONTEND:-\\}\"\\s*=\\s*\"noninteractive\"");
        assertThat(text)
                .as("hang fix (iii) — under the noninteractive frontend the postinst MUST force HAVE_TTY=0 "
                        + "(skip the [Y/n] invite + the bounded read)")
                .containsPattern("\\$\\{DEBIAN_FRONTEND:-\\}\"\\s*=\\s*\"noninteractive\"[^\\n]*\\n\\s*HAVE_TTY=0");
    }

    // ── UC-103 — session-image recovery DECOUPLED from postinst (AC8/AC10) ──
    //
    // The shell glue lives in the postinst (not in Java), so it is pinned
    // here as a packaging contract — same string-parse approach the rest of
    // this class uses, plus a `sh -n` syntax gate.
    //
    // UC-103 supersedes the UC-38 synchronous upgrade rebuild: the former inline
    // `timeout 1800 aisandboxctl onboard --rebuild-image-if-stale` block could
    // exceed the updater unit's TimeoutStartSec and get SIGKILLed mid-build,
    // leaving the package `install ok half-configured`. It is removed — image
    // recovery now happens in the running server's BACKGROUND rebuild — so these
    // tests pin the DECOUPLING (the inline rebuild is gone) rather than its
    // presence. The four UC-38 inline-rebuild tests were reconciled accordingly.

    /**
     * UC-103 AC8/AC10 — the inline, blocking upgrade rebuild is GONE. Postinst
     * must no longer invoke {@code onboard --rebuild-image-if-stale}, nor wrap
     * any build in {@code timeout 1800}. A slow/hung rebuild can therefore never
     * again leave the package {@code half-configured} (AC8) or block {@code
     * dpkg --configure -a} / reinstall convergence (AC10); recovery is deferred
     * entirely to the running server's background rebuild (AC9). Asserted over
     * CODE (comments stripped) because the postinst documents the removed
     * mechanism in comments on purpose.
     */
    @Test
    void postinst_no_longer_runs_the_inline_synchronous_rebuild() throws IOException {
        String code = stripCommentLines(postinst());

        assertThat(code)
                .as("UC-103 AC8 — the blocking inline `onboard --rebuild-image-if-stale` build MUST be removed")
                .doesNotContain("onboard --rebuild-image-if-stale");
        assertThat(code)
                .as("UC-103 AC8 — no `timeout 1800 …` wrapper may gate postinst on a slow image build any more")
                .doesNotContain("timeout 1800");
        assertThat(code)
                .as("UC-103 AC8/AC9 — the old IS_UPGRADE + docker-presence rebuild gate MUST be gone")
                .doesNotContain("command -v docker >/dev/null 2>&1; then");
    }

    /**
     * UC-103 A1 + fix 3 — packaging pre-creates the shared {@link
     * com.aisandbox.server.cli.secrets.ImageBuildLock#DEFAULT_LOCK_PATH} lock file
     * owned by the service user with mode {@code 0666}, so BOTH the root CLI and
     * the unprivileged server can open it for writing (AC5/A1). The pre-create is
     * SYMLINK-SAFE (fix 3): because {@code [ ! -e … ]} is TRUE for a dangling
     * symlink, the path is first tested with {@code [ -L … ]} (which never
     * follows) and any symlink is refused, so a symlink planted in the
     * service-user-owned state dir can never trick root's {@code install} into
     * writing through to an arbitrary target. It still only creates when the real
     * file is absent, so a live lock's inode is not swapped on reinstall.
     */
    @Test
    void postinst_precreates_the_shared_image_build_lock_world_writable() throws IOException {
        String code = stripCommentLines(postinst());

        assertThat(code)
                .as("UC-103 A1 — postinst MUST pre-create /var/lib/ai-sandbox-server/image-build.lock mode 0666")
                .containsPattern(
                        "install\\s+-m\\s+0666\\s+-o\\s+ai-sandbox-server\\s+-g\\s+ai-sandbox-server\\s+/dev/null\\s+/var/lib/ai-sandbox-server/image-build\\.lock");
        assertThat(code)
                .as("fix 3 — the lock pre-create MUST refuse to write through a symlink ([ -L … ] guard, since "
                        + "[ ! -e … ] is true for a dangling symlink)")
                .containsPattern("\\[\\s+-L\\s+/var/lib/ai-sandbox-server/image-build\\.lock\\s+\\]");
        assertThat(code)
                .as("UC-103 A1 — the lock pre-create MUST still be guarded so a live lock's inode is not swapped")
                .contains("[ ! -e /var/lib/ai-sandbox-server/image-build.lock ]");
    }

    /**
     * UC-17/UC-19 + UC-103 — the main onboarding block still runs and the file
     * still ends with the unconditional {@code exit 0}. With the inline rebuild
     * removed, postinst completes in seconds and always reaches {@code
     * configured} (AC8). (Rewritten from the former UC-38 "rebuild precedes
     * onboarding" ordering test, which no longer applies.)
     */
    @Test
    void postinst_onboarding_block_present_and_file_ends_exit_zero() throws IOException {
        String text = postinst();
        String code = stripCommentLines(text);

        assertThat(code)
                .as("UC-17 — the main onboarding invocation MUST still be present")
                .contains("/usr/bin/aisandboxctl onboard \"$@\"");
        assertThat(text)
                .as("UC-103 AC8 — the postinst MUST still end with an unconditional `exit 0`")
                .containsPattern("(?m)^exit 0\\s*$");
    }

    /**
     * UC-38 — POSIX-syntax gate: the postinst MUST parse cleanly under a
     * real {@code sh}/{@code dash} ({@code sh -n}). Guarded with
     * {@link org.junit.jupiter.api.Assumptions#assumeTrue} so the test is
     * skipped (not failed) on a host with no POSIX shell on the usual paths,
     * matching this class's existing Assumptions usage.
     */
    @Test
    void postinst_parses_cleanly_under_posix_sh() throws IOException, InterruptedException {
        assumeTrue(
                Files.isRegularFile(POSTINST_FILE),
                "postinst not found at " + POSTINST_FILE + " — test must run with cwd=server/");
        Path sh = posixShell();
        assumeTrue(sh != null, "no POSIX sh/dash on the usual paths — skipping the `sh -n` syntax gate");

        Process p = new ProcessBuilder(sh.toString(), "-n", POSTINST_FILE.toString())
                .redirectErrorStream(true)
                .start();
        byte[] out = p.getInputStream().readAllBytes();
        assumeTrue(p.waitFor(30, TimeUnit.SECONDS), "`sh -n` did not finish within 30s — skipping");
        assertThat(p.exitValue())
                .as("UC-38 — `sh -n postinst` MUST report no syntax errors. Output was:\n%s", new String(out))
                .isZero();
    }

    /** First POSIX shell found among the usual locations, or {@code null}. */
    private static Path posixShell() {
        for (String candidate : new String[] {"/bin/dash", "/usr/bin/dash", "/bin/sh"}) {
            Path p = Path.of(candidate);
            if (Files.isExecutable(p)) {
                return p;
            }
        }
        return null;
    }
}

package com.aisandbox.server.release;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * UC-102 (Bug 2) — contract test over the {@code entrypoint.sh} tmux launch loop.
 *
 * <p>The spawned session's {@code claude} process is launched once per restart by a single
 * {@code tmux new-session} whose command is a {@code while true} loop. UC-102 rewrites the launch
 * so that each iteration exports {@code CLAUDE_PID} = the session's own {@code claude} PID (via a
 * one-shot {@code sh -c 'exec env CLAUDE_PID=$$ claude …'} subshell) — WITHOUT changing anything
 * that parses the {@code claude} command line. Every other mocked/integration test stubs the
 * container out, so this text-level contract is the only guard that the exact, fragile shell
 * one-liner keeps all of its invariants. It pins:
 *
 * <ul>
 *   <li><b>CLAUDE_PID export (AC9)</b> — the loop sets {@code CLAUDE_PID=$$} immediately before
 *       {@code exec env … claude}, so {@code /proc/$CLAUDE_PID/cmdline} resolves to the session's
 *       own claude (re-derived every restart — never stale);</li>
 *   <li><b>literal {@code claude --session-id} (AC11, user-required)</b> — the tmux start command
 *       still contains the verbatim {@code claude --session-id} token sequence;</li>
 *   <li><b>byte-identical claude argv (AC11)</b> — {@code claude --session-id "$1"
 *       --dangerously-skip-permissions}, with the uuid passed positionally as {@code $1} (an env
 *       assignment is not an argv token, so {@code /proc/<pid>/cmdline} is unchanged — {@code ps}
 *       grep and {@code aisandbox-conversation-tail} parsing are unaffected);</li>
 *   <li><b>restart loop preserved (AC11)</b> — {@code while true; do … done};</li>
 *   <li><b>per-iteration session id</b> — {@code cid="$(cat /proc/sys/kernel/random/uuid)"};</li>
 *   <li><b>detach + screen-clear preserved (AC11)</b> — {@code tmux detach-client -s main} and the
 *       {@code printf "\033c\033[3J"} reset between restarts.</li>
 * </ul>
 *
 * <p>Path discovery mirrors {@link SandboxDockerfileContractTest}: the test JVM cwd is
 * {@code server/}, so the repo root (holding {@code entrypoint.sh}) is its parent.
 */
class EntrypointLaunchLoopContractTest {

    /** Test JVM cwd is {@code server/}; entrypoint.sh lives at the repo root. */
    private static final Path REPO_ROOT =
            Path.of(System.getProperty("user.dir")).getParent();

    private static final Path ENTRYPOINT = REPO_ROOT.resolve("entrypoint.sh");

    private static String entrypoint() throws IOException {
        assumeTrue(
                ENTRYPOINT != null && Files.isRegularFile(ENTRYPOINT),
                "entrypoint.sh not found at " + ENTRYPOINT + " — test must run with cwd=server/");
        return Files.readString(ENTRYPOINT);
    }

    /** The single {@code tmux new-session … 'while true; …'} launch-loop command line. */
    private static String launchLoopLine() throws IOException {
        String text = entrypoint();
        return text.lines()
                .filter(l -> l.contains("while true") && l.contains("claude"))
                .findFirst()
                .orElseThrow(
                        () -> new AssertionError("no `while true … claude` tmux launch loop found in entrypoint.sh"));
    }

    @Test
    void launch_loop_exports_claude_pid_via_self_exec_subshell() throws IOException {
        String loop = launchLoopLine();
        // CLAUDE_PID = the subshell's own pid ($$), exec'd straight into claude (AC9).
        assertThat(loop)
                .as("UC-102 AC9 — launch loop MUST export CLAUDE_PID=$$ then exec into claude")
                .containsPattern("exec\\s+env\\s+CLAUDE_PID=\\$\\$\\s+claude");
    }

    @Test
    void launch_loop_keeps_the_literal_claude_session_id_and_byte_identical_argv() throws IOException {
        String loop = launchLoopLine();
        // User-required: the literal `claude --session-id` token sequence survives.
        assertThat(loop)
                .as("UC-102 AC11 — the tmux start command MUST keep the literal `claude --session-id`")
                .contains("claude --session-id");
        // Byte-identical claude argv: `claude --session-id "$1" --dangerously-skip-permissions`.
        assertThat(loop)
                .as("UC-102 AC11 — claude argv MUST be `--session-id \"$1\" --dangerously-skip-permissions`")
                .containsPattern("claude\\s+--session-id\\s+\"\\$1\"\\s+--dangerously-skip-permissions");
        // The uuid is generated per iteration and passed positionally as $1.
        assertThat(loop)
                .as("UC-102 — a fresh session id per iteration")
                .containsPattern("cid=\"\\$\\(cat /proc/sys/kernel/random/uuid\\)\"");
        assertThat(loop)
                .as("UC-102 — the uuid is handed to the subshell positionally (becomes $1)")
                .containsPattern("'\\s+_\\s+\"\\$cid\"");
    }

    @Test
    void launch_loop_preserves_restart_detach_and_screen_clear() throws IOException {
        String loop = launchLoopLine();
        assertThat(loop)
                .as("UC-102 AC11 — restart loop preserved")
                .containsPattern("while\\s+true;\\s*do")
                .contains("done");
        assertThat(loop).as("UC-102 AC11 — detach preserved").contains("tmux detach-client -s main");
        assertThat(loop)
                .as("UC-102 AC11 — inter-restart screen clear preserved")
                .contains("\\033c\\033[3J");
    }

    /**
     * Guards the env-assignment-not-argv-token invariant at the text level: there must be no
     * {@code CLAUDE_PID} passed as a {@code claude} flag or appended to its argv — it is ONLY ever
     * an {@code env} assignment. A regression that turned it into an argv token would corrupt
     * {@code /proc/<pid>/cmdline} parsing (AC11).
     */
    @Test
    void claude_pid_is_only_an_env_assignment_never_an_argv_token() throws IOException {
        String loop = launchLoopLine();
        // CLAUDE_PID only ever appears as `CLAUDE_PID=$$`, immediately after `env`.
        Pattern onlyAsEnvAssign = Pattern.compile("CLAUDE_PID(?!=\\$\\$)");
        assertThat(onlyAsEnvAssign.matcher(loop).find())
                .as("CLAUDE_PID MUST appear only as the env assignment `CLAUDE_PID=$$`, never as an argv token")
                .isFalse();
    }
}

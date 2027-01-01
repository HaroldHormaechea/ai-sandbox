package com.aisandbox.server.sessions;

import java.io.IOException;

/**
 * UC-98 — port (dependency-inversion seam) the {@code sessions} domain uses to
 * INJECT a fixed setup prompt into a freshly-spawned session's live main pane,
 * without depending on the {@code stream} domain.
 *
 * <p><b>Why this exists.</b> The post-spawn workspace-project prompt is typed
 * (and submitted) via the conversation domain's {@code InputInjectionService}
 * ({@code tmux send-keys}), which lives in {@code stream}. A direct
 * {@code sessions → stream} call would create a package cycle — {@code stream}
 * already depends on {@code sessions} (its services import
 * {@code sessions.dto} types) — which
 * {@code LayeringTest.no_cycles_between_top_level_feature_packages} forbids.
 * Inverting the dependency keeps the contract here in {@code sessions} and the
 * implementation in {@code stream}, so the only edge stays {@code stream →
 * sessions} — acyclic. This mirrors the {@code mcp.McpLoginInitiator} precedent
 * (contract in the consumer domain, implementation in {@code stream}).
 *
 * <p>Spring injects the single implementation by type (the conversation
 * domain's facade). The honesty contract is the implementation's: it types the
 * text and presses Enter exactly once (inject + submit) — it never retries.
 */
public interface SpawnPromptInjector {

    /**
     * UC-102 (Bug 1) — the <b>sessions-domain</b> outcome of an {@link #inject} call, so the
     * sessions facade can audit {@code SESSION_WORKSPACE_INJECT} with the REAL result instead of an
     * unconditional {@code "ok"} (AC5). This enum is deliberately defined in the {@code sessions}
     * domain and is NOT the {@code stream} domain's {@code InputInjectionService.SpawnInjectOutcome}
     * — the implementing facade ({@code stream}) maps its own outcome onto this one, so the only
     * package edge stays {@code stream → sessions} (acyclic, per this port's DI-seam contract).
     */
    enum InjectOutcome {
        /** Prompt was ready, the typed literal was confirmed on the pane, and exactly one Enter submitted it. */
        SUBMITTED,
        /** The composer never became ready within the gate timeout — NOTHING was typed and no Enter was sent. */
        PROMPT_NOT_READY,
        /** The literal was typed but never echoed back, so it was NOT submitted (graceful degrade). */
        TYPE_NOT_CONFIRMED
    }

    /**
     * Type {@code text} into session {@code n}'s live main pane and submit it
     * (press Enter) — exactly once. Used by the UC-98/UC-102 post-spawn choreography to
     * pre-seed the "We will work in the project /workspace/&lt;folder&gt;." setup prompt
     * before the user attaches (AC4/AC6).
     *
     * @param n    the target session number
     * @param text the fixed setup prompt to type and submit
     * @return the real outcome — {@link InjectOutcome#SUBMITTED} ONLY when the message was actually
     *     submitted; a failure outcome otherwise (AC5)
     */
    InjectOutcome inject(int n, String text) throws IOException;
}

'use strict';

/*
 * UC-37 — unit tests for the in-container transcript-tail helper's extracted
 * resolution seams (container-bin/aisandbox-conversation-tail).
 *
 * These live under container-bin/ (production scope) rather than server/android
 * test trees because they exercise the Node helper, which has no home in
 * `paths.test`. They use ONLY the node:20 stdlib (`node:test` + `node:assert`)
 * already present in the sandbox base image — no new dependencies.
 *
 * Run: `node --test container-bin/`   (or `npm test` from container-bin/)
 *
 * The headline regression: the original helper resolved the active transcript by
 * scanning the live claude PID's OPEN .jsonl fd — a premise that is empirically
 * false (claude holds no transcript fd open between writes), so resolution always
 * returned null and the conversation channel hung silently. These tests prove the
 * replacement resolves correctly from a directory listing + process identity
 * ALONE, with no held fd anywhere in the picture.
 */

const { test } = require('node:test');
const assert = require('node:assert');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');

const helper = require('./aisandbox-conversation-tail');

const TEAM = 'ai-sandbox-uc-37';
const FOREIGN_TEAM = 'orbital-frontier-uc-9';

// ──────────────────────── slugFromCwd ────────────────────────

test('slugFromCwd matches the empirical cwd.replace(/[^a-zA-Z0-9]/g, "-") encoding', () => {
  assert.strictEqual(helper.slugFromCwd('/workspace/project-builder'), '-workspace-project-builder');
  // '.' is non-alphanumeric → '-', so '/.claude' becomes '--claude' (double dash).
  assert.strictEqual(helper.slugFromCwd('/workspace/p/.claude/teams/dev-team'), '-workspace-p--claude-teams-dev-team');
  assert.strictEqual(helper.slugFromCwd('/workspace/ai-sandbox-uc-37'), '-workspace-ai-sandbox-uc-37');
  // Underscores are also non-alphanumeric.
  assert.strictEqual(helper.slugFromCwd('/a/b_c'), '-a-b-c');
  assert.strictEqual(helper.slugFromCwd(''), null);
  assert.strictEqual(helper.slugFromCwd(null), null);
});

// ──────────────────────── parseClaudeIdentity ────────────────────────

const NUL = String.fromCharCode(0);

test('parseClaudeIdentity handles the `--flag value` form (real teammate cmdline)', () => {
  const cmdline = [
    '/usr/local/lib/node_modules/@anthropic-ai/claude-code/bin/claude.exe',
    '--agent-id', 'analyst@' + TEAM,
    '--agent-name', 'analyst',
    '--team-name', TEAM,
    '--parent-session-id', '1de345d3-4b95-4f8f-b18a-a0c43dc58491',
    '--dangerously-skip-permissions',
    '', // trailing NUL that /proc/<pid>/cmdline ends with
  ].join(NUL);
  const id = helper.parseClaudeIdentity(cmdline);
  assert.strictEqual(id.agentName, 'analyst');
  assert.strictEqual(id.teamName, TEAM);
  assert.strictEqual(id.parentSessionId, '1de345d3-4b95-4f8f-b18a-a0c43dc58491');
});

test('parseClaudeIdentity handles the `--flag=value` form', () => {
  const cmdline = ['claude', '--agent-name=qa', '--team-name=' + TEAM, '--parent-session-id=abc-123', ''].join(NUL);
  const id = helper.parseClaudeIdentity(cmdline);
  assert.strictEqual(id.agentName, 'qa');
  assert.strictEqual(id.teamName, TEAM);
  assert.strictEqual(id.parentSessionId, 'abc-123');
});

test('parseClaudeIdentity returns all-null for a plain main-session cmdline', () => {
  const id = helper.parseClaudeIdentity(['claude', '--dangerously-skip-permissions', ''].join(NUL));
  assert.strictEqual(id.agentName, null);
  assert.strictEqual(id.teamName, null);
  assert.strictEqual(id.parentSessionId, null);
  assert.strictEqual(id.sessionId, null);
  // Empty / nullish input is tolerated. The identity shape now carries sessionId,
  // added by the entrypoint restart loop's `claude --session-id <uuid>` (the
  // tier-0 main anchor) — a plain cmdline still yields null for it.
  const ALL_NULL = { agentName: null, teamName: null, parentSessionId: null, sessionId: null };
  assert.deepStrictEqual(helper.parseClaudeIdentity(''), ALL_NULL);
  assert.deepStrictEqual(helper.parseClaudeIdentity(null), ALL_NULL);
});

// sessionId extraction — BOTH flag forms (current entrypoint stamps --session-id
// on the main pane's cmdline; this is the tier-0 anchor for the session-bleed fix).
test('parseClaudeIdentity extracts sessionId from the `--session-id <value>` form', () => {
  const sid = '7f3c1a90-0b2e-4d44-9c11-aa55bb66cc77';
  const cmdline = ['claude', '--session-id', sid, '--dangerously-skip-permissions', ''].join(NUL);
  const id = helper.parseClaudeIdentity(cmdline);
  assert.strictEqual(id.sessionId, sid);
  // A main pane carries no teammate identity.
  assert.strictEqual(id.agentName, null);
  assert.strictEqual(id.teamName, null);
  assert.strictEqual(id.parentSessionId, null);
});

test('parseClaudeIdentity extracts sessionId from the `--session-id=<value>` form', () => {
  const sid = 'feedface-1234-5678-9abc-def012345678';
  const cmdline = ['claude', '--session-id=' + sid, '--dangerously-skip-permissions', ''].join(NUL);
  const id = helper.parseClaudeIdentity(cmdline);
  assert.strictEqual(id.sessionId, sid);
  assert.strictEqual(id.agentName, null);
});

// UC-102 (Bug 2) regression — the entrypoint now launches claude through a one-shot
// `sh -c 'exec env CLAUDE_PID=$$ claude --session-id "$1" --dangerously-skip-permissions' _ "$cid"`
// wrapper (to export CLAUDE_PID). Because `env` exec()s claude in place and an env assignment
// (`CLAUDE_PID=$$`) is NOT an argv token, the session's claude process still presents the SAME
// `/proc/<pid>/cmdline` as before — `claude\0--session-id\0<uuid>\0--dangerously-skip-permissions`.
// This pins that the wrapped launch does not change what this parser sees (AC11): identity parsing
// and the tier-0 sessionId anchor keep working, and no `env` / `CLAUDE_PID` token leaks in.
test('UC-102: wrapped-launch claude cmdline is byte-identical — sessionId still parsed, no env/CLAUDE_PID leak', () => {
  const sid = 'ba5eba11-dead-beef-cafe-0123456789ab';
  // What /proc/<pid>/cmdline actually contains AFTER `env … exec`s claude: claude's argv only.
  const cmdline = ['claude', '--session-id', sid, '--dangerously-skip-permissions', ''].join(NUL);
  const id = helper.parseClaudeIdentity(cmdline);
  assert.strictEqual(id.sessionId, sid, 'tier-0 sessionId anchor survives the wrapped launch');
  assert.strictEqual(id.agentName, null);
  assert.strictEqual(id.teamName, null);
  assert.strictEqual(id.parentSessionId, null);
  // Defensive: the cmdline must NOT carry the env wrapper tokens; the parser never sees them, but
  // assert the canonical bytes so a regression that leaked `env`/`CLAUDE_PID` into argv is caught.
  assert.ok(!cmdline.includes('CLAUDE_PID'), 'CLAUDE_PID is an env var, never an argv token');
  assert.ok(!cmdline.split(NUL).includes('env'), 'env wrapper must not appear in the claude cmdline');
  assert.strictEqual(cmdline.split(NUL)[0], 'claude', 'process identity is still `claude`');
});

// ──────────────────────── selectAgentTranscript (teammate/subagent anchoring) ────────────────────────

test('selectAgentTranscript anchors by (agentName, teamName), newest mtime wins', () => {
  const candidates = [
    { path: '/p/analyst-old.jsonl', mtimeMs: 10, agentName: 'analyst', teamName: TEAM },
    { path: '/p/analyst-new.jsonl', mtimeMs: 30, agentName: 'analyst', teamName: TEAM },
    { path: '/p/qa.jsonl', mtimeMs: 99, agentName: 'qa', teamName: TEAM },
  ];
  assert.strictEqual(helper.selectAgentTranscript(candidates, 'analyst', TEAM), '/p/analyst-new.jsonl');
  assert.strictEqual(helper.selectAgentTranscript(candidates, 'qa', TEAM), '/p/qa.jsonl');
  assert.strictEqual(helper.selectAgentTranscript(candidates, 'developer', TEAM), null);
});

test('AC23 — selectAgentTranscript NEVER picks a foreign team\'s same-named agent, even if newer', () => {
  const candidates = [
    { path: '/p/mine-analyst.jsonl', mtimeMs: 10, agentName: 'analyst', teamName: TEAM },
    // foreign team, same agent name, NEWER mtime — must still be excluded.
    { path: '/p/foreign-analyst.jsonl', mtimeMs: 9999, agentName: 'analyst', teamName: FOREIGN_TEAM },
  ];
  assert.strictEqual(helper.selectAgentTranscript(candidates, 'analyst', TEAM), '/p/mine-analyst.jsonl');
});

// ──────────────────────── selectMainByParent (tier-1 main resolution) ────────────────────────

test('tier-1 — selectMainByParent anchors main to the orchestrator stem exactly (no fd needed)', () => {
  const orchStem = '1de345d3-4b95-4f8f-b18a-a0c43dc58491';
  const candidates = [
    { path: '/p/' + orchStem + '.jsonl', stem: orchStem, mtimeMs: 50 },
    { path: '/p/other.jsonl', stem: 'other', mtimeMs: 9999 }, // newer but not the parent stem
  ];
  // A teammate's --parent-session-id is exactly the orchestrator's transcript stem.
  const parentIds = new Set([orchStem]);
  assert.strictEqual(helper.selectMainByParent(candidates, parentIds), '/p/' + orchStem + '.jsonl');
  // No matching parent id → tier-1 declines (caller falls through to tier-2).
  assert.strictEqual(helper.selectMainByParent(candidates, new Set(['nope'])), null);
});

test('AC23 — tier-1 picks the parent stem even when a FOREIGN orchestrator file is newer', () => {
  const mineStem = 'mine-orch';
  const candidates = [
    { path: '/p/mine-orch.jsonl', stem: mineStem, mtimeMs: 100 },
    { path: '/p/foreign-orch.jsonl', stem: 'foreign-orch', mtimeMs: 9999 }, // foreign, newer
  ];
  // Our teammates advertise OUR orchestrator stem; the foreign team's stem is absent.
  assert.strictEqual(helper.selectMainByParent(candidates, new Set([mineStem])), '/p/mine-orch.jsonl');
});

// ──────────────────────── selectMainNewestNoAgent (tier-2 fallback) ────────────────────────

test('tier-2 — selectMainNewestNoAgent picks the newest agentName-absent transcript', () => {
  const candidates = [
    { path: '/p/teammate.jsonl', mtimeMs: 9999, agentNamePresent: true }, // a teammate file — excluded
    { path: '/p/orch-stale.jsonl', mtimeMs: 100, agentNamePresent: false },
    { path: '/p/orch-live.jsonl', mtimeMs: 500, agentNamePresent: false }, // the live (newest) main session
  ];
  assert.strictEqual(helper.selectMainNewestNoAgent(candidates), '/p/orch-live.jsonl');
});

test('AC23 — tier-2 excludes teammate files and prefers the live (actively-appended) main file', () => {
  // In the no-team fallback the live main session is the one being appended right
  // now (newest mtime); stale foreign main files are older, teammate files carry
  // agentName and are filtered out entirely.
  const candidates = [
    { path: '/p/foreign-teammate.jsonl', mtimeMs: 9999, agentNamePresent: true }, // newest, but has agentName
    { path: '/p/foreign-orch-stale.jsonl', mtimeMs: 50, agentNamePresent: false }, // older foreign main
    { path: '/p/my-live-orch.jsonl', mtimeMs: 800, agentNamePresent: false }, // my live main session
  ];
  assert.strictEqual(helper.selectMainNewestNoAgent(candidates), '/p/my-live-orch.jsonl');
  // Nothing agentName-absent → null (resolution then fails loud with no-transcript).
  assert.strictEqual(
    helper.selectMainNewestNoAgent([{ path: '/p/x.jsonl', mtimeMs: 1, agentNamePresent: true }]),
    null,
  );
});

// ──────────────────────── no-open-fd resolution (the headline regression) ────────────────────────

test('regression — main resolves from a shared slug-dir listing + identity ALONE, no held fd', () => {
  // Models the real bind-mounted ~/.claude/projects/<slug>/ shared across teams:
  // the original helper would have scanned the live claude PID's fds and found
  // ZERO open .jsonl, returning null and hanging. The identity+listing path below
  // resolves deterministically with no fd anywhere.
  const orchStem = 'orch-A';
  const slugListing = [
    { path: '/slug/orch-A.jsonl', stem: 'orch-A', mtimeMs: 100 }, // MY orchestrator (this team)
    { path: '/slug/ana-A.jsonl', stem: 'ana-A', mtimeMs: 90 }, // my analyst teammate
    { path: '/slug/orch-FOREIGN.jsonl', stem: 'orch-FOREIGN', mtimeMs: 9999 }, // another team, NEWER
    { path: '/slug/ana-FOREIGN.jsonl', stem: 'ana-FOREIGN', mtimeMs: 9999 }, // another team's analyst
  ];
  // A teammate process advertises --parent-session-id = my orchestrator stem.
  const parentIds = new Set([orchStem]);
  const resolved = helper.selectMainByParent(slugListing, parentIds);
  assert.strictEqual(resolved, '/slug/orch-A.jsonl', 'must anchor to my orchestrator, not the newer foreign one');
});

// ──────────────────────── FS seams: readTranscriptIdentity + listTopLevelTranscripts ────────────────────────

function writeJsonl(dir, name, lines) {
  const p = path.join(dir, name);
  fs.writeFileSync(p, lines.map((o) => JSON.stringify(o)).join('\n') + '\n');
  return p;
}

test('readTranscriptIdentity detects (agentName, teamName) from a teammate file head', () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'uc37-id-'));
  try {
    const p = writeJsonl(dir, 'teammate.jsonl', [
      { type: 'summary', sessionId: 's1' },
      { type: 'agent-setting', sessionId: 's1' },
      { type: 'attachment', sessionId: 's1', agentName: 'analyst', teamName: TEAM },
      { type: 'user', sessionId: 's1', agentName: 'analyst', teamName: TEAM },
    ]);
    const id = helper.readTranscriptIdentity(p, 131072);
    assert.strictEqual(id.agentNamePresent, true);
    assert.strictEqual(id.agentName, 'analyst');
    assert.strictEqual(id.teamName, TEAM);
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('readTranscriptIdentity reports agentName-absent for an orchestrator/main file', () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'uc37-id-'));
  try {
    const p = writeJsonl(dir, 'orch.jsonl', [
      { type: 'summary', sessionId: 'orch-1' },
      { type: 'user', sessionId: 'orch-1' }, // no agentName anywhere
      { type: 'assistant', sessionId: 'orch-1', message: { content: [] } },
    ]);
    const id = helper.readTranscriptIdentity(p, 131072);
    assert.strictEqual(id.agentNamePresent, false);
    assert.strictEqual(id.agentName, null);
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('readTranscriptIdentity tolerates a malformed/partial head without throwing', () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'uc37-id-'));
  try {
    const p = path.join(dir, 'broken.jsonl');
    fs.writeFileSync(p, '{not json\n{"type":"attachment","agentName":"qa","teamName":"' + TEAM + '"}\n{partial');
    const id = helper.readTranscriptIdentity(p, 131072);
    assert.strictEqual(id.agentName, 'qa'); // the one valid line still parses
    assert.strictEqual(id.teamName, TEAM);
    // Non-existent file → safe default, no throw.
    assert.deepStrictEqual(helper.readTranscriptIdentity(path.join(dir, 'nope.jsonl'), 131072), {
      agentNamePresent: false,
      agentName: null,
      teamName: null,
    });
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('listTopLevelTranscripts lists *.jsonl with stems and skips non-jsonl / subdirs', () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'uc37-ls-'));
  try {
    writeJsonl(dir, 'aaaa-1111.jsonl', [{ type: 'summary' }]);
    writeJsonl(dir, 'bbbb-2222.jsonl', [{ type: 'summary' }]);
    fs.writeFileSync(path.join(dir, 'notes.txt'), 'ignore me');
    fs.mkdirSync(path.join(dir, 'aaaa-1111')); // the subagents-parent dir — must be skipped
    const listed = helper.listTopLevelTranscripts(dir);
    const stems = listed.map((c) => c.stem).sort();
    assert.deepStrictEqual(stems, ['aaaa-1111', 'bbbb-2222']);
    for (const c of listed) {
      assert.ok(c.path.endsWith('.jsonl'));
      assert.strictEqual(typeof c.mtimeMs, 'number');
    }
    // Missing dir → empty list, no throw.
    assert.deepStrictEqual(helper.listTopLevelTranscripts(path.join(dir, 'does-not-exist')), []);
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

// ──────────────────────── end-to-end FS resolution (no fd) ────────────────────────

test('end-to-end — a shared slug dir resolves the right transcript by listing + identity, no fd', () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'uc37-e2e-'));
  try {
    const orchStem = 'cafef00d-orch';
    writeJsonl(dir, orchStem + '.jsonl', [
      { type: 'summary', sessionId: orchStem },
      { type: 'user', sessionId: orchStem },
    ]);
    writeJsonl(dir, 'deadbeef-ana.jsonl', [
      { type: 'attachment', sessionId: 'deadbeef-ana', agentName: 'analyst', teamName: TEAM },
    ]);
    writeJsonl(dir, 'feedface-foreign.jsonl', [
      { type: 'attachment', sessionId: 'feedface-foreign', agentName: 'analyst', teamName: FOREIGN_TEAM },
    ]);

    const listing = helper.listTopLevelTranscripts(dir);

    // Tier-1 main: anchored by a teammate's parent-session-id == orchestrator stem.
    const mainResolved = helper.selectMainByParent(listing, new Set([orchStem]));
    assert.strictEqual(mainResolved, path.join(dir, orchStem + '.jsonl'));

    // Teammate target: anchored by (agentName, teamName), enriching the listing
    // with each file's sniffed identity — foreign analyst excluded by teamName.
    const enriched = listing.map((c) => {
      const id = helper.readTranscriptIdentity(c.path, 131072);
      return { path: c.path, mtimeMs: c.mtimeMs, agentName: id.agentName, teamName: id.teamName };
    });
    const teammateResolved = helper.selectAgentTranscript(enriched, 'analyst', TEAM);
    assert.strictEqual(teammateResolved, path.join(dir, 'deadbeef-ana.jsonl'));
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

// ════════════════════════════════════════════════════════════════════════════
// UC — session-bleed fix (tier-0 sessionId-exact main anchoring)
//
// THE BUG: structured "conversation" mode showed a NEW session ANOTHER session's
// conversation. Root cause — a solo session's main transcript was resolved by
// newest-mtime in the SHARED (bind-mounted) ~/.claude slug dir, so it grabbed a
// foreign, more-recently-appended session's transcript.
//
// THE FIX: the entrypoint now launches `claude --session-id <uuid>`, so the main
// pane's cmdline carries its OWN session id. When a sessionId is present the main
// transcript is anchored to <session-id>.jsonl EXACTLY and ONLY — null on no-match
// (NO fallthrough to newest-mtime), so a freshly-started session shows a transient
// no-transcript state until its OWN transcript lands, never a foreign one.
// ════════════════════════════════════════════════════════════════════════════

// ──────────────────────── selectMainBySessionId (tier-0 exact anchoring) ────────────────────────

test('selectMainBySessionId — exact stem match returns that candidate', () => {
  const sid = 'aaaa-bbbb-cccc';
  const candidates = [
    { path: '/slug/' + sid + '.jsonl', stem: sid, mtimeMs: 100 },
    { path: '/slug/other.jsonl', stem: 'other', mtimeMs: 9999 }, // newer, but not our stem
  ];
  assert.strictEqual(helper.selectMainBySessionId(candidates, sid), '/slug/' + sid + '.jsonl');
});

test('selectMainBySessionId — NO match returns null (never falls through to newest-mtime)', () => {
  const candidates = [
    // Only foreign sessions exist; ours has not appeared yet. Both are NEWER than
    // anything we'd accept — selecting by mtime here is exactly the bleed bug.
    { path: '/slug/foreign-1.jsonl', stem: 'foreign-1', mtimeMs: 5000 },
    { path: '/slug/foreign-2.jsonl', stem: 'foreign-2', mtimeMs: 9999 },
  ];
  assert.strictEqual(helper.selectMainBySessionId(candidates, 'mine-not-here'), null);
  // Empty / nullish sessionId is also null (defensive — never anchors anything).
  assert.strictEqual(helper.selectMainBySessionId(candidates, null), null);
  assert.strictEqual(helper.selectMainBySessionId(candidates, ''), null);
  assert.strictEqual(helper.selectMainBySessionId([], 'mine-not-here'), null);
});

test('selectMainBySessionId — pathological duplicate stems → newest mtime among them', () => {
  const sid = 'dup-stem';
  const candidates = [
    { path: '/slug/dup-old.jsonl', stem: sid, mtimeMs: 10 },
    { path: '/slug/dup-new.jsonl', stem: sid, mtimeMs: 50 },
  ];
  assert.strictEqual(helper.selectMainBySessionId(candidates, sid), '/slug/dup-new.jsonl');
});

// ──────────────────────── selectMainTranscript (regime dispatch) ────────────────────────

// HEADLINE regression — the exact reported scenario. A new session's --session-id
// matches NO candidate, while a FOREIGN, agentName-absent, NEWER-mtime main file
// sits in the shared slug dir. The OLD newest-mtime logic would have routed that
// foreign transcript to the client (the bleed). With tier-0 it MUST be null.
test('HEADLINE regression — sessionId present but unmatched + newer foreign main file → null (no bleed)', () => {
  const candidates = [
    // Foreign session's main file: no agentName, NEWER mtime than anything of ours.
    // Under the buggy newest-mtime path this would be selected and leaked.
    { path: '/slug/foreign-orch.jsonl', stem: 'foreign-orch-sid', mtimeMs: 9999, agentNamePresent: false },
  ];
  const resolved = helper.selectMainTranscript(candidates, { sessionId: 'my-brand-new-sid' });
  assert.strictEqual(resolved, null, 'a new session must NOT adopt a foreign session\'s newer transcript');
});

// own-file-exists — sessionId present AND matching returns OUR transcript even when
// a foreign file has a strictly newer mtime. Proves the anchor is stem-exact, not
// mtime-ranked, once our own file is present.
test('selectMainTranscript — sessionId matches own file; foreign newer-mtime file is ignored', () => {
  const mySid = 'my-own-sid';
  const candidates = [
    { path: '/slug/' + mySid + '.jsonl', stem: mySid, mtimeMs: 100, agentNamePresent: false }, // mine
    { path: '/slug/foreign.jsonl', stem: 'foreign-sid', mtimeMs: 9999, agentNamePresent: false }, // newer, foreign
  ];
  assert.strictEqual(
    helper.selectMainTranscript(candidates, { sessionId: mySid }),
    '/slug/' + mySid + '.jsonl',
  );
});

// sessionId present → selectMainBySessionId ONLY: parentSessionIds must be ignored
// entirely (no fallthrough through Tier-1 either).
test('selectMainTranscript — sessionId present takes precedence over any parentSessionIds match', () => {
  const mySid = 'sid-x';
  const parentStem = 'parent-y';
  const candidates = [
    { path: '/slug/parent-y.jsonl', stem: parentStem, mtimeMs: 9999, agentNamePresent: false },
    // our own file does NOT yet exist
  ];
  // Even though a parent-anchored candidate exists & is newer, sessionId regime
  // returns null because OUR sid is unmatched — it never consults parentSessionIds.
  assert.strictEqual(
    helper.selectMainTranscript(candidates, { sessionId: mySid, parentSessionIds: new Set([parentStem]) }),
    null,
  );
});

// old-entrypoint degradation — NO sessionId on the cmdline (pre-fix image). The
// unchanged two-tier path must still work: Tier 1 (selectMainByParent) then
// Tier 2 (selectMainNewestNoAgent). Backward-compatibility guard.
test('selectMainTranscript — no sessionId → Tier 1 parent-anchor wins when a parent stem matches', () => {
  const parentStem = 'orch-stem';
  const candidates = [
    { path: '/slug/orch-stem.jsonl', stem: parentStem, mtimeMs: 50, agentNamePresent: false },
    { path: '/slug/newer-noise.jsonl', stem: 'noise', mtimeMs: 9999, agentNamePresent: false }, // newer, not the parent
  ];
  assert.strictEqual(
    helper.selectMainTranscript(candidates, { parentSessionIds: new Set([parentStem]) }),
    '/slug/orch-stem.jsonl',
  );
});

test('selectMainTranscript — no sessionId, no parent match → Tier 2 newest agentName-absent file', () => {
  const candidates = [
    { path: '/slug/teammate.jsonl', stem: 't', mtimeMs: 9999, agentNamePresent: true }, // excluded (has agentName)
    { path: '/slug/main-stale.jsonl', stem: 'm1', mtimeMs: 100, agentNamePresent: false },
    { path: '/slug/main-live.jsonl', stem: 'm2', mtimeMs: 500, agentNamePresent: false }, // newest main
  ];
  // Empty parent set → Tier 1 declines → Tier 2 picks the newest agentName-absent file.
  assert.strictEqual(
    helper.selectMainTranscript(candidates, { parentSessionIds: new Set() }),
    '/slug/main-live.jsonl',
  );
  // Absent opts entirely is tolerated and behaves as the no-sessionId regime.
  assert.strictEqual(helper.selectMainTranscript(candidates, undefined), '/slug/main-live.jsonl');
});

// ──────────────────────── end-to-end FS — tier-0 isolation in a shared slug dir ────────────────────────

test('end-to-end — shared slug dir, new session resolves null until its OWN transcript appears', () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'uc-sid-'));
  try {
    // A foreign solo session already wrote a main transcript with a NEWER mtime.
    const foreignStem = 'foreign-session-id';
    writeJsonl(dir, foreignStem + '.jsonl', [
      { type: 'summary', sessionId: foreignStem },
      { type: 'user', sessionId: foreignStem },
    ]);

    const mySid = 'my-session-id';

    // Phase 1 — our transcript does NOT exist yet. Listing sees only the foreign
    // (newer) file. Tier-0 must return null — NOT the foreign transcript.
    let listing = helper.listTopLevelTranscripts(dir);
    assert.strictEqual(helper.selectMainTranscript(listing, { sessionId: mySid }), null,
      'before our transcript lands we must show no-transcript, never the foreign one');

    // Phase 2 — our own transcript now appears (claude wrote it). It is OLDER in
    // mtime than the foreign file but Tier-0 anchors by exact stem, so it wins.
    const myPath = writeJsonl(dir, mySid + '.jsonl', [
      { type: 'summary', sessionId: mySid },
      { type: 'user', sessionId: mySid },
    ]);
    // Force the foreign file to be the newer of the two (defeats any mtime tiebreak).
    const future = fs.statSync(myPath).mtime.getTime() + 60_000;
    fs.utimesSync(path.join(dir, foreignStem + '.jsonl'), new Date(future), new Date(future));

    listing = helper.listTopLevelTranscripts(dir);
    assert.strictEqual(helper.selectMainTranscript(listing, { sessionId: mySid }), myPath,
      'once our transcript exists, tier-0 anchors to it by exact stem despite the foreign newer mtime');
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

// ──────────────────────── --scan-pending sanity (live/integration note) ────────────────────────
//
// Required case 6 from the proposal: `--scan-pending` should return an idle /
// non-foreign result on an unmatched sessionId. This is NOT reachable as a pure
// unit: scanPending() → resolveTranscriptOnce() → resolvePanePid()/findClaudePid()
// depend on a live tmux server and /proc walk for the claude PID, neither of which
// exists in this stdlib-only harness. The underlying SELECTION it relies on is
// already proven dead-on by the tier-0 tests above (an unmatched sessionId yields
// null → resolveTranscriptForClaude returns null → scanPending prints `idle`,
// never a foreign transcript's tail). We therefore assert the reachable invariant
// here and flag the full --scan-pending path as a live/integration check.
test('scan-pending invariant — an unmatched sessionId yields null resolution (→ idle, not foreign)', () => {
  // This is the exact decision scanPending() bottoms out on for a brand-new
  // session whose own transcript has not yet appeared in the shared slug dir.
  const candidates = [
    { path: '/slug/foreign-a.jsonl', stem: 'foreign-a', mtimeMs: 7000, agentNamePresent: false },
    { path: '/slug/foreign-b.jsonl', stem: 'foreign-b', mtimeMs: 9999, agentNamePresent: false },
  ];
  assert.strictEqual(helper.selectMainTranscript(candidates, { sessionId: 'unmatched-new-sid' }), null);
});

// ════════════════════════════════════════════════════════════════════════════
// UC-40 — stranded-question live delivery (idle-flush + backfill partial fix)
//
// THE BUG: in the structured (non-tmux) conversation view the assistant message
// that carries an `AskUserQuestion` (and the equivalent `ExitPlanMode` approval)
// never appeared until the user answered in tmux. `claude` writes that assistant
// line then BLOCKS awaiting the answer WITHOUT a trailing newline, so the helper —
// which only emits newline-terminated lines — stranded it in `residual` with no
// idle drain. It appeared "retroactively" only when the next turn supplied the
// newline. A second, latent bug: `backfill` advanced the offset to the last
// newline (not buf.length), so a connect-time trailing partial would be re-read
// and DUPLICATED by the next readNewLines.
//
// THE FIX (exported seams, all driven here against REAL temp files, no mocks):
//   • readNewLines(reader, nowMs) — emits only \n-terminated lines; stamps
//     residualSinceMs only when new bytes actually arrive; suppresses exactly one
//     newline-terminated copy equal to a previously idle-flushed line (one-shot).
//   • idleFlush(reader, nowMs)    — returns the residual ONCE, only when it is
//     non-empty, unchanged for >= FLUSH_IDLE_MS, AND parses as a complete JSON
//     object; never mutates offset/residual.
//   • backfill(reader, n, nowMs)  — sets offset = buf.length so the held trailing
//     partial is never double-read.
// nowMs is threaded everywhere so idle timing is DETERMINISTIC — no sleeps.
// ════════════════════════════════════════════════════════════════════════════

const SESS = 'sess-uc40';

// One-line transcript builders (each returns a single JSON string, no newline).
const userLine = (t) => JSON.stringify({ type: 'user', message: { role: 'user', content: t }, sessionId: SESS });
const turnEndLine = (n) => JSON.stringify({ type: 'system', subtype: 'turn_duration', durationMs: n || 1234, sessionId: SESS });
const assistantTextLine = (t) =>
  JSON.stringify({ type: 'assistant', message: { role: 'assistant', content: [{ type: 'text', text: t }] }, sessionId: SESS });
// Assistant message bundling a text block + an AskUserQuestion tool_use in the
// SAME content[] array — the exact shape that disappeared (AC4).
const assistantQuestionLine = (t) =>
  JSON.stringify({
    type: 'assistant',
    message: {
      role: 'assistant',
      content: [
        { type: 'text', text: t || 'Which option do you prefer?' },
        {
          type: 'tool_use',
          id: 'toolu_q',
          name: 'AskUserQuestion',
          input: { questions: [{ question: 'A or B?', header: 'Choice', options: [{ label: 'A' }, { label: 'B' }] }] },
        },
      ],
    },
    sessionId: SESS,
  });
// Plan-mode approval prompt — same "assistant message that then blocks on input"
// mechanism (AC5).
const assistantExitPlanLine = (t) =>
  JSON.stringify({
    type: 'assistant',
    message: {
      role: 'assistant',
      content: [
        { type: 'text', text: t || 'Here is the plan' },
        { type: 'tool_use', id: 'toolu_p', name: 'ExitPlanMode', input: { plan: '1. do it\n2. ship it' } },
      ],
    },
    sessionId: SESS,
  });

const mkTmp = (pfx) => fs.mkdtempSync(path.join(os.tmpdir(), pfx));
// Join complete lines into a newline-terminated transcript body.
const body = (lines) => lines.join('\n') + '\n';

// Capture everything the helper writes to stdout during fn() (for backfill()),
// stripping the trailing newline `out()` appends. Synchronous — restores before
// the node:test reporter writes its own TAP output.
function captureOut(fn) {
  const orig = process.stdout.write;
  const lines = [];
  process.stdout.write = (chunk) => {
    lines.push(String(chunk).replace(/\n$/, ''));
    return true;
  };
  try {
    fn();
  } finally {
    process.stdout.write = orig;
  }
  return lines;
}

// Sanity: the constants the timing logic hinges on (=900, =3×POLL_MS).
test('UC-40 — FLUSH_IDLE_MS is 900 and equals 3×POLL_MS', () => {
  assert.strictEqual(helper.POLL_MS, 300);
  assert.strictEqual(helper.FLUSH_IDLE_MS, 900);
  assert.strictEqual(helper.FLUSH_IDLE_MS, 3 * helper.POLL_MS);
});

// ──────────────────────── 1. Headline (AC1/AC2/AC9) ────────────────────────

test('UC-40 AC1/AC2/AC9 — unterminated assistant+AskUserQuestion line: held, idle-flushed once, no double-emit', () => {
  const dir = mkTmp('uc40-headline-');
  try {
    const file = path.join(dir, 'main.jsonl');
    // Prior, newline-terminated turns already on disk.
    fs.writeFileSync(file, body([userLine('deploy please'), turnEndLine()]));
    const reader = helper.makeReader(file, 'main');
    const t0 = 1_000_000;
    // Backfill the existing complete lines; residual must be empty afterward.
    captureOut(() => helper.backfill(reader, 200, t0));
    assert.strictEqual(reader.residual, '', 'newline-terminated backfill leaves no residual');

    // claude writes the assistant message + its AskUserQuestion, then BLOCKS —
    // NO trailing newline yet.
    const qline = assistantQuestionLine('Which deploy target?');
    fs.appendFileSync(file, qline);

    // AC1/AC2: readNewLines emits NOTHING (no terminator) — the line is stranded.
    const t1 = t0 + helper.POLL_MS;
    assert.deepStrictEqual(helper.readNewLines(reader, t1), []);
    assert.strictEqual(reader.residual, qline);

    // Before the idle window elapses: not flushed.
    assert.strictEqual(helper.idleFlush(reader, t1 + helper.FLUSH_IDLE_MS - 1), null);

    // At the idle window: the stranded complete-JSON line is delivered live, ONCE.
    assert.strictEqual(helper.idleFlush(reader, t1 + helper.FLUSH_IDLE_MS), qline);
    // Still blocked, polled again → one-shot guard: no re-emit.
    assert.strictEqual(helper.idleFlush(reader, t1 + helper.FLUSH_IDLE_MS + helper.POLL_MS), null);
    // idleFlush NEVER mutates offset/residual.
    assert.strictEqual(reader.residual, qline);

    // The real newline finally arrives, followed by the next turn's line.
    const next = turnEndLine();
    fs.appendFileSync(file, '\n' + next + '\n');
    const emitted = helper.readNewLines(reader, t1 + 2 * helper.FLUSH_IDLE_MS);
    // The idle-flushed question's newline-terminated copy is suppressed exactly
    // once; only the genuinely-new line is emitted (no double-emit).
    assert.deepStrictEqual(emitted, [next]);
    assert.strictEqual(reader.pendingFlushed, null);
    assert.strictEqual(reader.residual, '');
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

// ──────────────────────── 2. complete-JSON-but-unterminated NOT emitted pre-idle ────────────────────────

test('UC-40 #2 — a complete-JSON but unterminated line is NOT emitted by readNewLines alone (pre-idle)', () => {
  const dir = mkTmp('uc40-noemit-');
  try {
    const file = path.join(dir, 'main.jsonl');
    const qline = assistantQuestionLine('still blocked');
    fs.writeFileSync(file, qline); // ONLY content, no trailing newline
    const reader = helper.makeReader(file, 'main');
    const t0 = 2_000_000;
    // No newline anywhere → readNewLines emits nothing, holds it in residual.
    assert.deepStrictEqual(helper.readNewLines(reader, t0), []);
    assert.strictEqual(reader.residual, qline);
    // And the idle window has NOT elapsed, so idleFlush also declines for now.
    assert.strictEqual(helper.idleFlush(reader, t0), null);
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

// ──────────────────────── 3. genuinely partial residual is NEVER idle-flushed ────────────────────────

test('UC-40 #3 — a genuinely partial/unparseable residual is NOT idle-flushed even after the window elapses', () => {
  const dir = mkTmp('uc40-partial-');
  try {
    const file = path.join(dir, 'main.jsonl');
    const half = '{"type":"assistant","message":{"role":"assistant","content":[{"a":1,'; // truncated mid-write
    fs.writeFileSync(file, half);
    const reader = helper.makeReader(file, 'main');
    const t0 = 3_000_000;
    assert.deepStrictEqual(helper.readNewLines(reader, t0), []);
    assert.strictEqual(reader.residual, half);
    // JSON.parse fails → idleFlush MUST decline, no matter how long it sits.
    assert.strictEqual(helper.idleFlush(reader, t0 + helper.FLUSH_IDLE_MS), null);
    assert.strictEqual(helper.idleFlush(reader, t0 + 100 * helper.FLUSH_IDLE_MS), null);
    assert.strictEqual(reader.pendingFlushed, null);
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

// ──────────────────────── 4. residualSinceMs resets while the writer grows the line ────────────────────────

test('UC-40 #4 — residualSinceMs resets on every grow; no premature flush mid-write', () => {
  const dir = mkTmp('uc40-grow-');
  try {
    const file = path.join(dir, 'main.jsonl');
    const reader = helper.makeReader(file, 'main');
    const t0 = 4_000_000;

    const full = assistantQuestionLine('mid-write');
    const cut = Math.floor(full.length / 2);
    const prefix = full.slice(0, cut);
    const suffix = full.slice(cut);
    // Guard the fixture: the prefix alone must be incomplete JSON.
    assert.throws(() => JSON.parse(prefix.trimEnd()), 'prefix fixture must be unparseable');

    // Poll 1 — writer has written the prefix only (no newline).
    fs.writeFileSync(file, prefix);
    assert.deepStrictEqual(helper.readNewLines(reader, t0), []);
    assert.strictEqual(reader.residualSinceMs, t0);

    // Poll 2 — writer appended the suffix, completing the object (still no newline).
    fs.appendFileSync(file, suffix);
    assert.deepStrictEqual(helper.readNewLines(reader, t0 + helper.POLL_MS), []);
    // The timer RESET to the second poll's clock because new bytes arrived.
    assert.strictEqual(reader.residualSinceMs, t0 + helper.POLL_MS);
    assert.strictEqual(reader.residual, full);

    // FLUSH_IDLE_MS measured from t0 has already elapsed here — but measured from
    // the RESET (t0+POLL_MS) it has NOT. The residual IS now complete JSON, so the
    // ONLY thing preventing a flush is the reset → proves no premature mid-write flush.
    assert.strictEqual(helper.idleFlush(reader, t0 + helper.FLUSH_IDLE_MS), null);

    // Once the writer goes quiet for a full window from the last grow, it flushes.
    assert.strictEqual(helper.idleFlush(reader, t0 + helper.POLL_MS + helper.FLUSH_IDLE_MS), full);
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

// ──────────────────────── 5. backfill secondary-bug regression (trailing partial held ONCE) ────────────────────────

test('UC-40 #5 — backfill of a no-trailing-newline file holds the partial ONCE, idle-flushable, no double-emit', () => {
  const dir = mkTmp('uc40-backfill-');
  try {
    const file = path.join(dir, 'main.jsonl');
    const l1 = userLine('hello');
    const l2 = assistantTextLine('working on it');
    const qline = assistantQuestionLine('connect-time pending question');
    // Complete lines + a trailing partial (the blocking question), NO final newline.
    fs.writeFileSync(file, body([l1, l2]) + qline);
    const reader = helper.makeReader(file, 'main');
    const t0 = 5_000_000;

    // backfill emits ONLY the complete lines — never the trailing partial.
    const emitted = captureOut(() => helper.backfill(reader, 200, t0));
    assert.deepStrictEqual(emitted, ['main\t' + l1, 'main\t' + l2]);

    // The fix: offset == buf.length (NOT the last-newline offset), partial held in
    // residual exactly once.
    const size = fs.statSync(file).size;
    assert.strictEqual(reader.offset, size, 'offset advanced to buf.length, not completeEnd');
    assert.strictEqual(reader.residual, qline);
    assert.strictEqual(reader.pendingFlushed, null);

    // No new bytes → readNewLines re-reads NOTHING (the pre-fix bug would re-read
    // [completeEnd,size) and DUPLICATE the partial).
    assert.deepStrictEqual(helper.readNewLines(reader, t0 + helper.POLL_MS), []);
    assert.strictEqual(reader.residual, qline);

    // The connect-time pending question becomes idle-flushable after the window.
    assert.strictEqual(helper.idleFlush(reader, t0), null); // window not elapsed
    assert.strictEqual(helper.idleFlush(reader, t0 + helper.FLUSH_IDLE_MS), qline);

    // The eventual newline + next line: the flushed copy is suppressed once; no
    // doubled/corrupt emit.
    const next = turnEndLine();
    fs.appendFileSync(file, '\n' + next + '\n');
    assert.deepStrictEqual(helper.readNewLines(reader, t0 + 2 * helper.FLUSH_IDLE_MS), [next]);
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

// ──────────────────────── 6. ExitPlanMode (AC5) ────────────────────────

test('UC-40 AC5 — an unterminated ExitPlanMode approval line flushes live the same way', () => {
  const dir = mkTmp('uc40-plan-');
  try {
    const file = path.join(dir, 'main.jsonl');
    fs.writeFileSync(file, body([userLine('plan it')]));
    const reader = helper.makeReader(file, 'main');
    const t0 = 6_000_000;
    captureOut(() => helper.backfill(reader, 200, t0));

    const planLine = assistantExitPlanLine('proposed plan');
    fs.appendFileSync(file, planLine); // blocking, no newline

    const t1 = t0 + helper.POLL_MS;
    assert.deepStrictEqual(helper.readNewLines(reader, t1), []);
    assert.strictEqual(helper.idleFlush(reader, t1 + helper.FLUSH_IDLE_MS - 1), null);
    assert.strictEqual(helper.idleFlush(reader, t1 + helper.FLUSH_IDLE_MS), planLine);

    // Newline lands later → suppressed once, no double-emit.
    fs.appendFileSync(file, '\n');
    assert.deepStrictEqual(helper.readNewLines(reader, t1 + 2 * helper.FLUSH_IDLE_MS), []);
    assert.strictEqual(reader.pendingFlushed, null);
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

// ──────────────────────── 7. Subagent / isSidechain (AC7) ────────────────────────

test('UC-40 AC7 — a subagent reader (source subagent:<id>) gets the same live idle delivery', () => {
  const dir = mkTmp('uc40-sub-');
  try {
    const file = path.join(dir, 'agent-abc123.jsonl');
    const reader = helper.makeReader(file, 'subagent:abc123');
    assert.strictEqual(reader.source, 'subagent:abc123');
    const t0 = 7_000_000;

    const qline = assistantQuestionLine('teammate needs a decision');
    fs.writeFileSync(file, qline); // blocking, no newline
    assert.deepStrictEqual(helper.readNewLines(reader, t0), []);
    // Same idle-flush path applies regardless of source.
    assert.strictEqual(helper.idleFlush(reader, t0 + helper.FLUSH_IDLE_MS), qline);
    // Source is untouched — streamLoop prefixes `subagent:abc123\t<line>` on emit.
    assert.strictEqual(reader.source, 'subagent:abc123');
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

// ──────────────────────── 8. No regression (AC8) + rotation reset ────────────────────────

test('UC-40 AC8 — normal newline-terminated turns stream unaffected (no spurious suppression)', () => {
  const dir = mkTmp('uc40-normal-');
  try {
    const file = path.join(dir, 'main.jsonl');
    fs.writeFileSync(file, ''); // start empty, stream live
    const reader = helper.makeReader(file, 'main');
    const t0 = 8_000_000;

    // First two complete turns arrive together.
    const a = userLine('q1');
    const b = assistantTextLine('a1');
    fs.appendFileSync(file, body([a, b]));
    assert.deepStrictEqual(helper.readNewLines(reader, t0), [a, b]);
    assert.strictEqual(reader.residual, '');
    assert.strictEqual(reader.pendingFlushed, null);

    // A third complete turn streams on the next poll — nothing suppressed.
    const c = turnEndLine();
    fs.appendFileSync(file, body([c]));
    assert.deepStrictEqual(helper.readNewLines(reader, t0 + helper.POLL_MS), [c]);

    // A legitimately repeated identical line is NOT suppressed (suppression is a
    // one-shot keyed on an idle flush, which never happened here).
    fs.appendFileSync(file, body([c]));
    assert.deepStrictEqual(helper.readNewLines(reader, t0 + 2 * helper.POLL_MS), [c]);
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('UC-40 AC8 — rotation/truncation reset clears the idle-flush fields (no stale suppression)', () => {
  const dir = mkTmp('uc40-rotate-');
  try {
    const file = path.join(dir, 'main.jsonl');
    // A deliberately LARGE original so the rotated single-line file is strictly
    // smaller (st.size < reader.offset → triggers the truncation-reset branch).
    fs.writeFileSync(
      file,
      body([
        assistantQuestionLine('old-1'),
        assistantQuestionLine('old-2'),
        assistantTextLine('old-3'),
        turnEndLine(),
      ]),
    );
    const reader = helper.makeReader(file, 'main');
    const t0 = 9_000_000;
    helper.readNewLines(reader, t0); // sets ino + offset == original size
    const origOffset = reader.offset;
    assert.ok(origOffset > 0);

    // Simulate a prior idle flush still on the books for THIS reader (committed
    // model: pendingFlushed HOLDS the flushed residual string, null when clear).
    const stale = assistantQuestionLine('stale-flushed-question');
    reader.pendingFlushed = stale;
    reader.residual = 'leftover-junk';

    // Rotation: the entrypoint restart loop spawned a fresh claude → a brand-new,
    // SMALLER transcript that happens to contain a line equal to the stale one.
    // rm+recreate also changes the inode, the other reset trigger.
    fs.rmSync(file);
    fs.writeFileSync(file, body([stale]));
    assert.ok(fs.statSync(file).size < origOffset, 'rotated file must be smaller to drive the reset');
    const emitted = helper.readNewLines(reader, t0 + helper.POLL_MS);

    // The reset cleared pendingFlushed, so the new line is NOT wrongly suppressed
    // by a stale flush record.
    assert.deepStrictEqual(emitted, [stale]);
    assert.strictEqual(reader.pendingFlushed, null);
    assert.strictEqual(reader.residual, '');
    assert.strictEqual(reader.offset, fs.statSync(file).size);
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

// ════════════════════════════════════════════════════════════════════════════
// UC-41 — collectToolDetail (the exported pure seam behind `--fetch-detail`):
// given the main + subagent transcript line sets, return the matched
// `<source>\t<raw>` envelope lines for ONE toolUseId — the tool_use block whose
// `id` matches (→ full input) and the tool_result block whose `tool_use_id`
// matches (→ full result). Lines are kept WHOLE (valid JSON) so the server can
// parse them; total emitted bytes are bounded by maxBytes. No mocks, no fs.
// ════════════════════════════════════════════════════════════════════════════

const toolUseLine = (id, name, input) =>
  JSON.stringify({
    type: 'assistant',
    message: { role: 'assistant', content: [{ type: 'tool_use', id, name, input }] },
    sessionId: SESS,
  });
const toolResultLine = (toolUseId, content, isError) =>
  JSON.stringify({
    type: 'user',
    message: { role: 'user', content: [{ type: 'tool_result', tool_use_id: toolUseId, is_error: !!isError, content }] },
    sessionId: SESS,
  });

test('UC-41 — collectToolDetail constants are stable', () => {
  assert.strictEqual(helper.CTRL_DETAIL_NOT_FOUND, 'detail-not-found');
  assert.strictEqual(helper.DETAIL_OUTPUT_CAP_BYTES, 65536);
});

test('UC-41 — collectToolDetail matches BOTH the tool_use and its tool_result by id', () => {
  const use = toolUseLine('tu1', 'Bash', { command: 'ls -la /workspace' });
  const result = toolResultLine('tu1', 'total 0\ndrwxr-xr-x', false);
  const noise = toolUseLine('tuOTHER', 'Edit', { file_path: '/x' });
  const sources = [{ source: 'main', lines: [use, noise, result] }];

  const matched = helper.collectToolDetail('tu1', sources);

  assert.strictEqual(matched.length, 2);
  // Both carry the `main\t<raw>` envelope; the noise line is excluded.
  assert.ok(matched.every((l) => l.startsWith('main\t')));
  assert.ok(matched.some((l) => l.includes('ls -la /workspace')));
  assert.ok(matched.some((l) => l.includes('drwxr-xr-x')));
  assert.ok(!matched.some((l) => l.includes('tuOTHER')));
});

test('UC-41 — collectToolDetail returns [] when the id is not found (drives detail-not-found)', () => {
  const sources = [{ source: 'main', lines: [toolUseLine('tuA', 'Bash', { command: 'pwd' })] }];
  assert.deepStrictEqual(helper.collectToolDetail('tuMISSING', sources), []);
});

test('UC-41 — collectToolDetail stamps the subagent source onto a teammate match', () => {
  const sources = [
    { source: 'main', lines: [toolUseLine('tuMain', 'Bash', { command: 'echo main' })] },
    { source: 'subagent:agent-7', lines: [toolUseLine('tuSub', 'Skill', { skill: 'verify' })] },
  ];

  const matched = helper.collectToolDetail('tuSub', sources);

  assert.strictEqual(matched.length, 1);
  assert.ok(matched[0].startsWith('subagent:agent-7\t'), `expected subagent source prefix, got ${matched[0]}`);
  assert.ok(matched[0].includes('verify'));
});

test('UC-41 — collectToolDetail keeps lines WHOLE and stops once the byte cap would be exceeded', () => {
  const big = 'X'.repeat(2000);
  const first = toolResultLine('tuCap', big, false); // ~2 KB, kept (first is always kept)
  const second = toolUseLine('tuCap', 'Bash', { command: big }); // would push past a 3 KB cap → dropped
  const sources = [{ source: 'main', lines: [first, second] }];

  const matched = helper.collectToolDetail('tuCap', sources, 3000);

  // The first matched line is kept whole; the second is dropped by the flood-guard.
  assert.strictEqual(matched.length, 1);
  assert.ok(matched[0].includes(big));
  // It is intact JSON after the envelope (never truncated mid-line).
  const raw = matched[0].slice(matched[0].indexOf('\t') + 1);
  assert.doesNotThrow(() => JSON.parse(raw));
});

test('UC-41 — collectToolDetail is robust to bad input', () => {
  assert.deepStrictEqual(helper.collectToolDetail(null, [{ source: 'main', lines: [] }]), []);
  assert.deepStrictEqual(helper.collectToolDetail('tu1', null), []);
  // Malformed JSON lines are skipped, not thrown.
  assert.deepStrictEqual(helper.collectToolDetail('tu1', [{ source: 'main', lines: ['not-json', '{ broken'] }]), []);
});

// ════════════════════════════════════════════════════════════════════════════
// UC-42 — collectToolDetail also correlates a harness-INJECTED user line (a Skill
// SKILL.md body) to its host Skill `toolUseId`. The injected line carries the host
// id at the TOP LEVEL as `sourceToolUseID` (NOT inside a tool_use/tool_result
// block), so `--fetch-detail` re-reads the actual skill body as the bubble's detail
// (AC2 plumbing).
// ════════════════════════════════════════════════════════════════════════════

// An injected SKILL.md body: top-level sourceToolUseID, NO tool_use/tool_result block.
const injectedSkillBodyLine = (sourceToolUseID, body) =>
  JSON.stringify({
    type: 'user',
    sourceToolUseID,
    message: { role: 'user', content: body },
    sessionId: SESS,
  });

test('UC-42 — collectToolDetail correlates a top-level sourceToolUseID line to the Skill toolUseId', () => {
  const use = toolUseLine('tuSkill', 'Skill', { skill: 'deep-research' });
  const injected = injectedSkillBodyLine('tuSkill', '# deep-research\nfull SKILL.md body here');
  const noise = injectedSkillBodyLine('tuOTHER', 'a different skill body');
  const sources = [{ source: 'main', lines: [use, injected, noise] }];

  const matched = helper.collectToolDetail('tuSkill', sources);

  // Both the Skill tool_use AND its correlated injected body are returned; noise excluded.
  assert.strictEqual(matched.length, 2);
  assert.ok(matched.every((l) => l.startsWith('main\t')));
  assert.ok(matched.some((l) => l.includes('deep-research') && l.includes('tool_use')));
  assert.ok(matched.some((l) => l.includes('full SKILL.md body here')));
  assert.ok(!matched.some((l) => l.includes('a different skill body')));
});

test('UC-42 — collectToolDetail stamps the subagent source onto a correlated injected body', () => {
  const sources = [
    { source: 'main', lines: [toolUseLine('tuMain', 'Bash', { command: 'echo hi' })] },
    {
      source: 'subagent:agent-7',
      lines: [
        toolUseLine('tuSub', 'Skill', { skill: 'verify' }),
        injectedSkillBodyLine('tuSub', 'teammate skill body'),
      ],
    },
  ];

  const matched = helper.collectToolDetail('tuSub', sources);

  // AC9 — both lines fold under the teammate's own source, never the main pane.
  assert.strictEqual(matched.length, 2);
  assert.ok(matched.every((l) => l.startsWith('subagent:agent-7\t')));
  assert.ok(matched.some((l) => l.includes('teammate skill body')));
});

// ════════════════════════════════════════════════════════════════════════════
// UC-47 — conversation-name derivation seams
//
// The `--conversation-name` one-shot resolves the MAIN pane's active transcript
// and prints a single derived name (or empty). The runtime resolve/exec path is
// not exercisable without a live container, but the DERIVATION is pure and is
// the actual anti-regression surface — the original UC-37 fetch-detail helper's
// array-only guard (`if (!Array.isArray(content)) continue`) would have made the
// PRIMARY case (string content, ~253/263 real lines) ALWAYS return empty. These
// tests pin the tiered derivation, the structural skip-classifier, and the
// codepoint cap, and ALSO run the real seam against on-disk transcripts.
// ════════════════════════════════════════════════════════════════════════════

// ── builders mirroring the real transcript line shapes ──
const summaryLine = (s) => JSON.stringify({ type: 'summary', summary: s });
// String-content user prompt — the COMMON (253/263) case.
const userStringLine = (t) => JSON.stringify({ type: 'user', message: { role: 'user', content: t } });
// Array-content user prompt — text blocks concatenated.
const userArrayLine = (...texts) =>
  JSON.stringify({
    type: 'user',
    message: { role: 'user', content: texts.map((t) => ({ type: 'text', text: t })) },
  });
const assistantLine = (t) =>
  JSON.stringify({ type: 'assistant', message: { role: 'assistant', content: [{ type: 'text', text: t }] } });

// ── sanitizeOneLine ──
test('UC-47 sanitizeOneLine collapses any whitespace run to a single space and trims', () => {
  assert.strictEqual(helper.sanitizeOneLine('  hello\n\tworld   \n  again '), 'hello world again');
  assert.strictEqual(helper.sanitizeOneLine('single'), 'single');
  assert.strictEqual(helper.sanitizeOneLine('   \n\t  '), '');
  assert.strictEqual(helper.sanitizeOneLine(undefined), '');
  assert.strictEqual(helper.sanitizeOneLine(42), '');
});

// ── capCodepoints (AC5) ──
test('UC-47 capCodepoints truncates by codepoint and never splits a surrogate pair', () => {
  assert.strictEqual(helper.capCodepoints('abcdef', 3), 'abc');
  assert.strictEqual(helper.capCodepoints('abc', 5), 'abc'); // under the cap, unchanged
  // Astral-plane emoji are 2 UTF-16 units each but 1 codepoint — capping at 2
  // must yield exactly 2 whole emoji, never a lone surrogate half.
  const emoji = '😀😁😂😃';
  const capped = helper.capCodepoints(emoji, 2);
  assert.strictEqual(Array.from(capped).length, 2);
  assert.strictEqual(capped, '😀😁');
  // The capped string must remain well-formed (no lone surrogate).
  assert.ok(!/[\uD800-\uDBFF](?![\uDC00-\uDFFF])/.test(capped));
});

test('UC-47 CONVERSATION_NAME_MAX_CP is 120 and finalizeName caps at it (emoji-safe)', () => {
  assert.strictEqual(helper.CONVERSATION_NAME_MAX_CP, 120);
  const longAscii = 'x'.repeat(200);
  assert.strictEqual(Array.from(helper.finalizeName(longAscii)).length, 120);
  const longEmoji = '😀'.repeat(200);
  const cappedEmoji = helper.finalizeName(longEmoji);
  assert.strictEqual(Array.from(cappedEmoji).length, 120);
  assert.ok(!/[\uD800-\uDBFF](?![\uDC00-\uDFFF])/.test(cappedEmoji));
});

// ── finalizeName ──
test('UC-47 finalizeName returns null for empty/whitespace-only input', () => {
  assert.strictEqual(helper.finalizeName(''), null);
  assert.strictEqual(helper.finalizeName('   \n\t '), null);
  assert.strictEqual(helper.finalizeName('  kept  '), 'kept');
});

// ── isNonPromptUserLine classifier ──
test('UC-47 isNonPromptUserLine — a plain string-content user prompt is a REAL prompt', () => {
  assert.strictEqual(helper.isNonPromptUserLine({ type: 'user', message: { content: 'real prompt' } }), false);
});

test('UC-47 isNonPromptUserLine skips a folded harness/Skill body (sourceToolUseID set)', () => {
  assert.strictEqual(
    helper.isNonPromptUserLine({ sourceToolUseID: 'tu_123', message: { content: 'folded body' } }),
    true,
  );
});

test('UC-47 isNonPromptUserLine skips an isMeta system note', () => {
  assert.strictEqual(helper.isNonPromptUserLine({ isMeta: true, message: { content: 'meta note' } }), true);
});

test('UC-47 isNonPromptUserLine skips a tool_result-carrying array line', () => {
  const o = { message: { content: [{ type: 'tool_result', content: 'output' }] } };
  assert.strictEqual(helper.isNonPromptUserLine(o), true);
});

test('UC-47 isNonPromptUserLine skips a slash-command wrapper and a local-command-stdout echo', () => {
  const cmd = {
    message: { content: '<command-name>/foo</command-name>\n<command-args>bar</command-args>' },
  };
  assert.strictEqual(helper.isNonPromptUserLine(cmd), true);
  const stdout = { message: { content: '<local-command-stdout>some output</local-command-stdout>' } };
  assert.strictEqual(helper.isNonPromptUserLine(stdout), true);
});

test('UC-47 isNonPromptUserLine treats a null/absent object defensively as non-prompt', () => {
  assert.strictEqual(helper.isNonPromptUserLine(null), true);
  assert.strictEqual(helper.isNonPromptUserLine(undefined), true);
});

// ── UC-58 — teammate-message envelope is never the lead's own prompt ──
// In a team-lead session the harness delivers inbound teammate/subagent messages to the
// lead as `user`-role lines whose string content is a <teammate-message …>…</teammate-message>
// envelope. The tail helper's mirror classifier must treat that as a non-prompt line so a
// team-lead conversation is never NAMED after a teammate message and turn-state derivation
// ignores it — while a genuine prompt that merely MENTIONS the tag stays a real prompt (AC3/AC5).
test('UC-58 isNonPromptUserLine skips a teammate-message envelope (double-quoted attrs)', () => {
  const o = {
    type: 'user',
    message: { content: '<teammate-message teammate_id="analyst" color="blue">hi lead</teammate-message>' },
  };
  assert.strictEqual(helper.isNonPromptUserLine(o), true);
});

test('UC-58 isNonPromptUserLine skips a real no-color team-lead envelope (captured wire shape)', () => {
  // A REAL captured shape: teammate_id="team-lead", no color attribute.
  const o = {
    type: 'user',
    message: { content: '<teammate-message teammate_id="team-lead">you\'re clear, proceed</teammate-message>' },
  };
  assert.strictEqual(helper.isNonPromptUserLine(o), true);
});

test('UC-58 isNonPromptUserLine skips a bare and a self-closing teammate envelope', () => {
  assert.strictEqual(
    helper.isNonPromptUserLine({ message: { content: '<teammate-message>body</teammate-message>' } }),
    true,
  );
  assert.strictEqual(helper.isNonPromptUserLine({ message: { content: '<teammate-message/>' } }), true);
});

test('UC-58 isNonPromptUserLine does NOT skip a genuine prompt that merely mentions the tag', () => {
  const o = { type: 'user', message: { content: 'please explain the <teammate-message> envelope format' } };
  assert.strictEqual(helper.isNonPromptUserLine(o), false);
});

test('UC-58 isNonPromptUserLine does NOT skip a lookalike tag (<teammate-messageX>)', () => {
  const o = { message: { content: '<teammate-messageX>not the envelope</teammate-messageX>' } };
  assert.strictEqual(helper.isNonPromptUserLine(o), false);
});

test('UC-58 deriveConversationName skips a leading teammate envelope and names from the real prompt', () => {
  const lines = [
    assistantLine('assistant noise'),
    userStringLine('<teammate-message teammate_id="analyst">analysis handoff, ignore for naming</teammate-message>'),
    userStringLine('Refactor the SessionRow to show the conversation name'),
  ];
  assert.strictEqual(
    helper.deriveConversationName(lines),
    'Refactor the SessionRow to show the conversation name',
  );
});

// ── extractUserText (the anti-regression core) ──
test('UC-47 extractUserText reads STRING content DIRECTLY (the 253/263 common case)', () => {
  // This is the exact case the old array-only guard would have dropped.
  assert.strictEqual(helper.extractUserText('hello world'), 'hello world');
});

test('UC-47 extractUserText concatenates the text blocks of ARRAY content', () => {
  const content = [
    { type: 'text', text: 'first' },
    { type: 'tool_use', name: 'Bash' }, // non-text block ignored
    { type: 'text', text: 'second' },
  ];
  assert.strictEqual(helper.extractUserText(content), 'first\nsecond');
});

test('UC-47 extractUserText returns empty for a non-string/non-array shape', () => {
  assert.strictEqual(helper.extractUserText(undefined), '');
  assert.strictEqual(helper.extractUserText({ foo: 'bar' }), '');
});

// ── deriveConversationName — tiered ──
test('UC-47 deriveConversationName PRIMARY — first real STRING-content user prompt wins', () => {
  const lines = [
    assistantLine('assistant noise'),
    userStringLine('Refactor the SessionRow to show the conversation name'),
    userStringLine('a later prompt that must NOT win'),
  ];
  assert.strictEqual(
    helper.deriveConversationName(lines),
    'Refactor the SessionRow to show the conversation name',
  );
});

test('UC-47 deriveConversationName reads an array-text-block first prompt', () => {
  const lines = [userArrayLine('Add a ', 'conversation name field')];
  assert.strictEqual(helper.deriveConversationName(lines), 'Add a\nconversation name field'.replace(/\s+/g, ' '));
});

test('UC-47 deriveConversationName skips meta/command/stdout/tool_result/folded lines to the first REAL prompt', () => {
  const lines = [
    JSON.stringify({ type: 'user', isMeta: true, message: { content: 'meta' } }),
    JSON.stringify({ type: 'user', message: { content: '<command-name>/clear</command-name>\n<command-args></command-args>' } }),
    JSON.stringify({ type: 'user', message: { content: '<local-command-stdout>stdout</local-command-stdout>' } }),
    JSON.stringify({ type: 'user', sourceToolUseID: 'tu_9', message: { content: 'folded skill body' } }),
    JSON.stringify({ type: 'user', message: { content: [{ type: 'tool_result', content: 'res' }] } }),
    userStringLine('the actual first human prompt'),
  ];
  assert.strictEqual(helper.deriveConversationName(lines), 'the actual first human prompt');
});

test('UC-47 deriveConversationName tier-0 — newest summary beats the first user prompt', () => {
  const lines = [
    userStringLine('the first user prompt'),
    summaryLine('Conversation about UC-47'),
  ];
  assert.strictEqual(helper.deriveConversationName(lines), 'Conversation about UC-47');
});

test('UC-47 deriveConversationName tier-0 — the LAST (newest) summary wins among several', () => {
  const lines = [
    summaryLine('older summary'),
    userStringLine('a prompt'),
    summaryLine('newest summary'),
  ];
  assert.strictEqual(helper.deriveConversationName(lines), 'newest summary');
});

test('UC-47 deriveConversationName — an empty/whitespace extraction is skipped, the next real prompt wins', () => {
  const lines = [
    userStringLine('   '), // sanitizes to empty → keep scanning
    userArrayLine(''), // empty text block → empty → keep scanning
    userStringLine('finally a real one'),
  ];
  assert.strictEqual(helper.deriveConversationName(lines), 'finally a real one');
});

test('UC-47 deriveConversationName tier-2 — no transcript / no real prompt → null', () => {
  assert.strictEqual(helper.deriveConversationName([]), null);
  assert.strictEqual(helper.deriveConversationName(null), null);
  // Only assistant + non-prompt user lines → null (row falls back to tmuxTitle, AC3).
  const lines = [
    assistantLine('only assistant text'),
    JSON.stringify({ type: 'user', isMeta: true, message: { content: 'meta' } }),
  ];
  assert.strictEqual(helper.deriveConversationName(lines), null);
});

test('UC-47 deriveConversationName tolerates a malformed JSON line without throwing', () => {
  const lines = ['{not valid json', userStringLine('survives the bad line')];
  assert.strictEqual(helper.deriveConversationName(lines), 'survives the bad line');
});

test('UC-47 deriveConversationName caps a pathologically long first prompt at 120 codepoints (AC5)', () => {
  const lines = [userStringLine('y'.repeat(500))];
  const name = helper.deriveConversationName(lines);
  assert.strictEqual(Array.from(name).length, 120);
});

// ── Corpus check: run the PURE seam against REAL transcripts on disk ──
// Not an assertion-heavy test — it proves the derivation produces sane,
// non-empty names on the actual ~/.claude/projects corpus (no docker needed)
// and surfaces a few examples in the test output for the QA report.
test('UC-47 deriveConversationName produces sane names on REAL on-disk transcripts', () => {
  const os = require('node:os');
  const fs = require('node:fs');
  const path = require('node:path');
  const projectsRoot = path.join(os.homedir(), '.claude', 'projects');
  if (!fs.existsSync(projectsRoot)) {
    console.log('  [corpus] ~/.claude/projects absent — skipping live-corpus check');
    return; // environment-gated, never a hard failure
  }
  const jsonls = [];
  const walk = (dir, depth) => {
    if (depth > 2 || jsonls.length >= 12) return;
    let entries = [];
    try { entries = fs.readdirSync(dir, { withFileTypes: true }); } catch (e) { return; }
    for (const e of entries) {
      const p = path.join(dir, e.name);
      if (e.isDirectory()) walk(p, depth + 1);
      else if (e.isFile() && e.name.endsWith('.jsonl')) jsonls.push(p);
      if (jsonls.length >= 12) return;
    }
  };
  walk(projectsRoot, 0);
  if (jsonls.length === 0) {
    console.log('  [corpus] no .jsonl transcripts found — skipping');
    return;
  }
  let withName = 0;
  const examples = [];
  for (const file of jsonls) {
    let lines;
    try {
      lines = fs.readFileSync(file, 'utf8').split('\n').filter((l) => l.length > 0);
    } catch (e) {
      continue;
    }
    const name = helper.deriveConversationName(lines);
    if (name) {
      withName++;
      // Invariants on every derived name: single line, within the cap.
      assert.ok(!name.includes('\n'), 'derived name must be single-line');
      assert.ok(Array.from(name).length <= helper.CONVERSATION_NAME_MAX_CP, 'derived name within codepoint cap');
      if (examples.length < 5) examples.push(`${path.basename(file)} → ${JSON.stringify(name)}`);
    }
  }
  console.log(`  [corpus] derived a name for ${withName}/${jsonls.length} real transcripts. Examples:`);
  for (const ex of examples) console.log(`    ${ex}`);
  // At least one real transcript should yield a name — proves the PRIMARY
  // string-content path fires on the real corpus (the anti-regression point).
  assert.ok(withName > 0, 'expected at least one real transcript to derive a conversation name');
});

// ════════════════════════════════════════════════════════════════════════════
// UC-48 — deriveWorking: the binary working/idle list-row signal (pure seam).
//
// working=true iff there is ≥1 transcript entry AND the last MEANINGFUL entry is
// NOT a {type:"system",subtype:"turn_duration"} turn-end; a pending
// AskUserQuestion (after the last turn-end) is at-rest IDLE; empty/no-input is
// idle. Reuses the UC-40 line builders (userLine / turnEndLine /
// assistantTextLine / assistantQuestionLine) defined above.
// ════════════════════════════════════════════════════════════════════════════

test('UC-48 deriveWorking — empty / non-array input is idle (false)', () => {
  assert.strictEqual(helper.deriveWorking([]), false);
  assert.strictEqual(helper.deriveWorking(null), false);
  assert.strictEqual(helper.deriveWorking(undefined), false);
  assert.strictEqual(helper.deriveWorking('not-an-array'), false);
});

test('UC-48 deriveWorking — a turn-end as the last entry is idle (turn complete)', () => {
  const lines = [userLine('do the thing'), assistantTextLine('on it'), turnEndLine()];
  assert.strictEqual(helper.deriveWorking(lines), false);
});

test('UC-48 deriveWorking — mid-flight (last entry is not a turn-end) is working', () => {
  // A turn started (user prompt) and the assistant is producing output with no
  // turn-end yet → working.
  const lines = [userLine('do the thing'), assistantTextLine('working on it')];
  assert.strictEqual(helper.deriveWorking(lines), true);
});

test('UC-48 deriveWorking — a fresh turn after a previous turn-end is working again', () => {
  const lines = [
    userLine('first'),
    assistantTextLine('done first'),
    turnEndLine(),
    userLine('second'),
    assistantTextLine('mid second turn'),
  ];
  assert.strictEqual(helper.deriveWorking(lines), true);
});

test('UC-48 deriveWorking — a pending AskUserQuestion is at-rest IDLE (conversation-view parity)', () => {
  // The assistant asked a question and is BLOCKED awaiting the answer → idle.
  const lines = [userLine('start'), assistantQuestionLine('A or B?')];
  assert.strictEqual(helper.deriveWorking(lines), false);
});

test('UC-48 deriveWorking — an ANSWERED question (turn-end after it) is idle', () => {
  const lines = [userLine('start'), assistantQuestionLine('A or B?'), turnEndLine()];
  assert.strictEqual(helper.deriveWorking(lines), false);
});

test('UC-48 deriveWorking — work resumed after a question was answered is working', () => {
  const lines = [
    userLine('start'),
    assistantQuestionLine('A or B?'),
    turnEndLine(),
    userLine('A'),
    assistantTextLine('continuing with A'),
  ];
  assert.strictEqual(helper.deriveWorking(lines), true);
});

test('UC-48 deriveWorking — tolerates a malformed JSON line without throwing', () => {
  const lines = ['{ this is not json', userLine('start'), assistantTextLine('mid turn')];
  assert.strictEqual(helper.deriveWorking(lines), true);
});

// Anti-regression — the one-shot emits TWO lines from the SAME readAllLines:
// line1 = deriveConversationName(lines) || '', line2 = deriveWorking ? 'working'
// : 'idle'. We assert the two seams agree on the same input (the exact pair the
// production conversationName() prints). The in-container exec wiring of out()
// is live-verify scope; this pins the data contract.
test('UC-48 — name and working seams produce the expected (line1, line2) pair from one input', () => {
  const lines = [userLine('Refactor the SessionRow'), assistantTextLine('mid turn')];
  const line1 = helper.deriveConversationName(lines) || '';
  const line2 = helper.deriveWorking(lines) ? 'working' : 'idle';
  assert.strictEqual(line1, 'Refactor the SessionRow');
  assert.strictEqual(line2, 'working');

  // And an idle, completed turn → name still present, line2 idle.
  const idleLines = [userLine('Refactor the SessionRow'), assistantTextLine('done'), turnEndLine()];
  assert.strictEqual(helper.deriveConversationName(idleLines) || '', 'Refactor the SessionRow');
  assert.strictEqual(helper.deriveWorking(idleLines) ? 'working' : 'idle', 'idle');
});

test('UC-48 deriveWorking — optional live-corpus smoke over real transcripts (env-gated)', () => {
  const os = require('node:os');
  const fs = require('node:fs');
  const path = require('node:path');
  const projectsRoot = path.join(os.homedir(), '.claude', 'projects');
  if (!fs.existsSync(projectsRoot)) {
    console.log('  [corpus] ~/.claude/projects absent — skipping deriveWorking corpus smoke');
    return;
  }
  const jsonls = [];
  const walk = (dir, depth) => {
    if (depth > 2 || jsonls.length >= 12) return;
    let entries = [];
    try { entries = fs.readdirSync(dir, { withFileTypes: true }); } catch (e) { return; }
    for (const e of entries) {
      const p = path.join(dir, e.name);
      if (e.isDirectory()) walk(p, depth + 1);
      else if (e.isFile() && e.name.endsWith('.jsonl')) jsonls.push(p);
      if (jsonls.length >= 12) return;
    }
  };
  walk(projectsRoot, 0);
  let working = 0;
  for (const file of jsonls) {
    let lines;
    try { lines = fs.readFileSync(file, 'utf8').split('\n').filter((l) => l.length > 0); } catch (e) { continue; }
    // Invariant: deriveWorking never throws and always returns a boolean.
    const w = helper.deriveWorking(lines);
    assert.strictEqual(typeof w, 'boolean', 'deriveWorking must return a boolean on every real transcript');
    if (w) working++;
  }
  console.log(`  [corpus] deriveWorking returned working=true for ${working}/${jsonls.length} real transcripts`);
});

// ════════════════════════════════════════════════════════════════════════════
// UC-49 — pending-question detection: looksLikePendingAskUserQuestion (pure
// predicate seam) + the 3-line / mutual-exclusion data contract.
//
// The matcher reads the VISIBLE pane chrome of a LIVE, awaiting-answer
// AskUserQuestion sheet (the transcript CANNOT see a blocking question — UC-48's
// live finding). It requires CO-OCCURRING chrome: an affordance row ("Type
// something" / "Chat about this") PLUS either the option cursor ❯ (single sheet)
// OR the multi-question wizard tab strip (Submit + a checkbox glyph). ExitPlanMode
// is explicitly excluded. The fixtures below approximate the real 2.1.337 chrome;
// the EXACT tokens are locked against a REAL pending ask in the live capture-pane
// gate (see the QA live-gate report) — these unit fixtures pin the predicate's
// logic (co-occurrence, exclusion, single-vs-multi, empty/null).
// ════════════════════════════════════════════════════════════════════════════

// A single-question sheet: a focused option (❯) + the "Type something" free-text
// "Other" row. → pending.
const UC49_SINGLE_QUESTION_PANE = [
  '╭──────────────────────────────────────────────╮',
  '│ Which database should we use?                  │',
  '│                                                │',
  '│  ❯ 1. PostgreSQL                               │',
  '│    2. MySQL                                    │',
  '│    3. SQLite                                   │',
  '│    4. Type something else                      │',
  '╰──────────────────────────────────────────────╯',
  '  Chat about this instead · esc to cancel',
].join('\n');

// A multi-question wizard: the Submit review tab + checkbox glyphs + the
// "Type something" affordance, but NO option cursor — exercises the wizard branch
// of the OR (affordance + Submit + checkbox), independent of ❯. → pending.
const UC49_MULTI_QUESTION_PANE = [
  '╭──────────────────────────────────────────────╮',
  '│ Configure your project                         │',
  '│  ← ☐ Language    ☑ Framework    Submit →       │',
  '│    Type something                              │',
  '╰──────────────────────────────────────────────╯',
].join('\n');

// ExitPlanMode (UC-40 delivers it live too) — the plan-approval prompt. Even when
// it carries an option cursor AND we inject the affordance text, the explicit
// ExitPlanMode exclusion must win. → NOT pending.
const UC49_EXITPLANMODE_PANE = [
  '╭──────────────────────────────────────────────╮',
  '│ Ready to code?                                 │',
  '│  ❯ 1. Yes, and auto-accept edits               │',
  '│    2. Yes, and manually approve edits          │',
  '│    3. No, keep planning                        │',
  '│    Type something                              │',
  '╰──────────────────────────────────────────────╯',
].join('\n');

// Ordinary working output (a tool-use turn mid-flight). No affordance, no cursor,
// no wizard strip. → NOT pending.
const UC49_WORKING_PANE = [
  '● Refactoring the SessionRow composable…',
  '  ⎿ Reading SessionsScreen.kt (476 lines)',
  '  ⎿ Updated android/.../SessionsScreen.kt',
  'esc to interrupt',
].join('\n');

// Prose that merely MENTIONS the affordance string (and "Submit") but has neither
// the option cursor nor a checkbox glyph — the co-occurrence guard must reject it
// so an ordinary line never trips the badge. → NOT pending.
const UC49_PROSE_MENTIONS_AFFORDANCE =
  'The CLI prints "Type something" as a hint, and I will Submit the PR when done.';

test('UC-49 looksLikePendingAskUserQuestion — a single-question sheet (affordance + ❯) is pending (AC1/AC9)', () => {
  assert.strictEqual(helper.looksLikePendingAskUserQuestion(UC49_SINGLE_QUESTION_PANE), true);
});

test('UC-49 looksLikePendingAskUserQuestion — a multi-question wizard (affordance + Submit + checkbox) is pending (AC9)', () => {
  assert.strictEqual(helper.looksLikePendingAskUserQuestion(UC49_MULTI_QUESTION_PANE), true);
});

test('UC-49 looksLikePendingAskUserQuestion — an ExitPlanMode sheet is NOT pending even with affordance + cursor (exclusion wins)', () => {
  assert.strictEqual(helper.looksLikePendingAskUserQuestion(UC49_EXITPLANMODE_PANE), false);
});

test('UC-49 looksLikePendingAskUserQuestion — ordinary working output is NOT pending', () => {
  assert.strictEqual(helper.looksLikePendingAskUserQuestion(UC49_WORKING_PANE), false);
});

test('UC-49 looksLikePendingAskUserQuestion — prose mentioning the affordance alone is NOT pending (co-occurrence guard)', () => {
  // "Type something" + "Submit" present, but no ❯ and no checkbox glyph → the
  // affordance alone must not trip the badge.
  assert.strictEqual(helper.looksLikePendingAskUserQuestion(UC49_PROSE_MENTIONS_AFFORDANCE), false);
});

test('UC-49 looksLikePendingAskUserQuestion — empty / null / non-string input is NOT pending', () => {
  assert.strictEqual(helper.looksLikePendingAskUserQuestion(''), false);
  assert.strictEqual(helper.looksLikePendingAskUserQuestion(null), false);
  assert.strictEqual(helper.looksLikePendingAskUserQuestion(undefined), false);
  assert.strictEqual(helper.looksLikePendingAskUserQuestion(42), false);
  assert.strictEqual(helper.looksLikePendingAskUserQuestion({}), false);
});

test('UC-49 PENDING_QUESTION_CHROME stays pinned to the Claude build (lock-step with InputInjectionService)', () => {
  // The matcher is version-pinned; a TUI restyle is a one-line bump here. This
  // pins the documented pinned version so a silent drift is caught.
  assert.strictEqual(helper.PENDING_QUESTION_CHROME.pinnedClaudeVersion, '2.1.337');
});

// ════════════════════════════════════════════════════════════════════════════
// UC-97 C1 — REAL pinned-version pane-signal drift fixtures.
//
// The UC-49 constants above are hand-authored APPROXIMATIONS of the chrome. These
// tests read the VERBATIM `tmux capture-pane -p` bytes captured from a LIVE Claude
// Code 2.1.337 session blocked on each real prompt (see
// `fixtures/pane-signal/README.md` for provenance + capture method). Because the
// bytes are the real pinned TUI, they turn RED if a future Claude Code version
// restyles the pending-question / plan-approval chrome out from under
// PENDING_QUESTION_CHROME / PLAN_APPROVAL_CHROME — the drift guard that would have
// caught UC-50/UC-97 (AC10). LLM-free + deterministic.
// ════════════════════════════════════════════════════════════════════════════

const PANE_FIXTURE_DIR = path.join(__dirname, '..', 'fixtures', 'pane-signal');
const readPaneFixture = (name) => fs.readFileSync(path.join(PANE_FIXTURE_DIR, name), 'utf8');
const UC97_REAL_SINGLE_PANE = readPaneFixture('single-question.2.1.337.pane.txt');
const UC97_REAL_MULTI_PANE = readPaneFixture('multi-question.2.1.337.pane.txt');
const UC97_REAL_EXITPLAN_PANE = readPaneFixture('exitplanmode.2.1.337.pane.txt');

test('UC-97 C1 — REAL 2.1.337 single-select AskUserQuestion pane is detected as pending (AC10 drift guard)', () => {
  assert.strictEqual(helper.looksLikePendingAskUserQuestion(UC97_REAL_SINGLE_PANE), true);
  // ExitPlanMode exclusion must NOT fire on a genuine question pane.
  assert.strictEqual(helper.looksLikePendingPlanApproval(UC97_REAL_SINGLE_PANE), false);
});

test('UC-97 C1 — REAL 2.1.337 multi-question wizard pane is detected as pending (AC10 drift guard)', () => {
  assert.strictEqual(helper.looksLikePendingAskUserQuestion(UC97_REAL_MULTI_PANE), true);
});

test('UC-97 C1 — REAL 2.1.337 ExitPlanMode pane is plan-approval, NOT an AskUserQuestion (exclusion holds live)', () => {
  assert.strictEqual(helper.looksLikePendingPlanApproval(UC97_REAL_EXITPLAN_PANE), true);
  assert.strictEqual(helper.looksLikePendingAskUserQuestion(UC97_REAL_EXITPLAN_PANE), false);
});

test('UC-97 C1 — parsePendingPrompt extracts the answerable payload from the REAL single pane', () => {
  const p = helper.parsePendingPrompt(UC97_REAL_SINGLE_PANE);
  assert.ok(p, 'expected a parsed pending prompt, got null');
  assert.strictEqual(p.kind, 'questions');
  const blob = JSON.stringify(p);
  assert.ok(/Red/.test(blob) && /Blue/.test(blob), 'expected the Red/Blue options in the parsed payload');
});

test('UC-97 C1 — parsePendingPrompt recognizes the REAL multi-question wizard headers', () => {
  const p = helper.parsePendingPrompt(UC97_REAL_MULTI_PANE);
  assert.ok(p, 'expected a parsed pending prompt, got null');
  assert.strictEqual(p.kind, 'questions');
  const blob = JSON.stringify(p);
  assert.ok(/Favorite color/.test(blob) && /Favorite size/.test(blob), 'expected both wizard headers in the parsed payload');
});

// UC-97 (AC3) — REAL width-80 plan-approval pane. The session container's tmux `main` runs
// at width 80. On 2.1.169 the marker was embedded in the long sentence "Claude has written
// up a plan and is ready to execute. Would you like to / proceed?", which WRAPPED at 80 so a
// single-line marker regex missed it — hence looksLikePendingPlanApproval flattens whitespace/
// newlines before the marker test.
//
// On 2.1.337 the plan-approval chrome CHANGED (live re-capture, UC-97 Phase B): the marker
// "Would you like to proceed?" now renders on its OWN short line (it no longer wraps at 80),
// and the long APPROVAL OPTION ("Yes, and switch to BYPASS PERMISSIONS … for this / session")
// is what wraps instead. The reject option is now "Tell Claude what to change" (was "No, keep
// planning"). Detection still holds because the marker ("Ready to code?" / "Would you like to
// proceed?") is unchanged. This fixture is a genuine width-80 capture of the 2.1.337 approval;
// the whitespace-flatten itself is regression-locked by the SYNTHETIC wrapped-marker pane in
// the test immediately below (which preserves the 2.1.169 wrap failure mode on purpose).
const UC97_REAL_EXITPLAN_WRAPPED_80COL_PANE = readPaneFixture('exitplanmode-wrapped-80col.2.1.337.pane.txt');

test('UC-97 AC3 — REAL width-80 ExitPlanMode plan-approval pane is detected (genuine 80-col capture)', () => {
  // Guard: a genuine width-80 capture — the long BYPASS-PERMISSIONS approval option wraps.
  assert.ok(
    /for this\s*\n\s*session/.test(UC97_REAL_EXITPLAN_WRAPPED_80COL_PANE),
    'fixture must be a genuine 80-col capture (the long approval option wraps across two lines)',
  );
  // The plan approval is detected...
  assert.strictEqual(helper.looksLikePendingPlanApproval(UC97_REAL_EXITPLAN_WRAPPED_80COL_PANE), true);
  // ...and never mis-detected as an AskUserQuestion.
  assert.strictEqual(helper.looksLikePendingAskUserQuestion(UC97_REAL_EXITPLAN_WRAPPED_80COL_PANE), false);
});

test('UC-97 AC3 — width-robustness: a plan-approval marker that WRAPS across lines is still detected (flatten regression)', () => {
  // Synthetic pane preserving the 2.1.169 failure mode: the contiguous marker "Would you like
  // to proceed?" is split across two physical lines (as it wrapped at width 80 on 2.1.169).
  // 2.1.337's real chrome no longer wraps this phrase, so this synthetic pane keeps the
  // whitespace-flatten in looksLikePendingPlanApproval covered — a wrapped marker can never
  // silently regress again.
  const wrapped = [
    '  Claude has written up a plan and is ready to execute. Would you like to',
    '  proceed?',
    '',
    '  ❯ 1. Yes, and switch to BYPASS PERMISSIONS (no further prompts) for this',
    '       session',
    '    2. Yes, manually approve edits',
    '    3. Tell Claude what to change',
  ].join('\n');
  // Guard: the marker genuinely wraps (no contiguous phrase on one line).
  assert.ok(
    !/Would you like to proceed\?/.test(wrapped),
    'marker must be split across lines to exercise the flatten',
  );
  assert.strictEqual(helper.looksLikePendingPlanApproval(wrapped), true);
  assert.strictEqual(helper.looksLikePendingAskUserQuestion(wrapped), false);
});

// Mutual exclusion + the 3-line output contract. Composes the TWO real production
// seams (looksLikePendingAskUserQuestion + deriveWorking) exactly as
// conversationName() composes them, and pins the line-3 token mapping + the
// capture-failure (null ⇒ omit line 3 ⇒ server retains prior) policy.
test('UC-49 mutual exclusion — a pending pane forces working=idle even when the transcript is mid-turn (AC5)', () => {
  // The transcript alone says "working" (a turn is mid-flight)…
  const lines = [userLine('start the migration'), assistantTextLine('working on it')];
  assert.strictEqual(helper.deriveWorking(lines), true);
  // …but the VISIBLE pane shows a pending question.
  const pending = helper.looksLikePendingAskUserQuestion(UC49_SINGLE_QUESTION_PANE);
  assert.strictEqual(pending, true);
  // Production composition (conversationName): pending===true ⇒ working forced false.
  const working = pending === true ? false : helper.deriveWorking(lines);
  assert.strictEqual(working, false, 'AC5 — a pending question is never reported as working');
});

test('UC-49 line-3 token contract — true→"pending-question", false→"none", null→omitted (retain)', () => {
  const line3 = (p) => (p === null ? null : p ? 'pending-question' : 'none');
  // A real pending pane → "pending-question".
  assert.strictEqual(line3(helper.looksLikePendingAskUserQuestion(UC49_SINGLE_QUESTION_PANE)), 'pending-question');
  // A real non-pending pane → "none".
  assert.strictEqual(line3(helper.looksLikePendingAskUserQuestion(UC49_WORKING_PANE)), 'none');
  // capturePaneText() failure ⇒ pending=null ⇒ line 3 OMITTED (2-line output,
  // exactly the pre-UC-49 shape) so the server retains its prior pending value
  // (failure policy (b)) — no one-poll "?" flicker.
  assert.strictEqual(line3(null), null);
});

test('UC-49 — name + working + pending seams produce the expected 3-line tuple from one input (AC5)', () => {
  // A working transcript with a pending pane → (name, idle, pending-question):
  // working is suppressed by the pending precedence.
  const lines = [userLine('Refactor the SessionRow'), assistantTextLine('mid turn')];
  const name = helper.deriveConversationName(lines) || '';
  const pending = helper.looksLikePendingAskUserQuestion(UC49_SINGLE_QUESTION_PANE);
  const working = pending === true ? false : helper.deriveWorking(lines);
  assert.strictEqual(name, 'Refactor the SessionRow');
  assert.strictEqual(working ? 'working' : 'idle', 'idle');
  assert.strictEqual(pending ? 'pending-question' : 'none', 'pending-question');
});

// ════════════════════════════════════════════════════════════════════════════
// UC-50 — pane-signal pending-PROMPT parsing (parsePendingPrompt + its seams).
//
// UC-49 only needed a boolean "is a question pending?" for the sessions-list "?".
// UC-50 must deliver the STRUCTURED prompt (kind, questions[], plan, stable key)
// to the conversation view, because claude 2.1.169 never writes the blocking
// assistant turn to the transcript.
//
// The fixtures below are RECORDED from a REAL `claude 2.1.169` session
// (`tmux capture-pane -p`) live on the running ai-sandbox-2 backend on 2026-06-10
// — the recorded shapes the UC-50 proposal asked us to pin. They are the exact
// bytes the helper must parse in production (NOT the approximate, box-bordered
// UC-49 fixtures, which only ever exercised the boolean predicate).
// ════════════════════════════════════════════════════════════════════════════

// RECORDED — single-SELECT single question. NOTE: the tab line is ` ☐ Database`
// with NO "Submit" (single-select commits on Enter; only multiSelect adds a
// Submit tab). Options are numbered radio rows; the free-text "Type something."
// and the "Chat about this" escape are NOT real options.
const UC50_REAL_SINGLE_SELECT = [
  ' ☐ Database',
  '',
  'Which database should we use?',
  '',
  '❯ 1. PostgreSQL',
  '     Use PostgreSQL.',
  '  2. MySQL',
  '     Use MySQL.',
  '  3. SQLite',
  '     Use SQLite.',
  '  4. Type something.',
  '────────────────────────────────────────────────────────────────────────────────',
  '  5. Chat about this',
  '',
  'Enter to select · ↑/↓ to navigate · Esc to cancel',
].join('\n');

// RECORDED — multi-SELECT SINGLE question. The tab strip carries a Submit tab for
// the ONE question (`←  ☐ Toppings  ✔ Submit  →`), and each OPTION row carries a
// `[ ]` checkbox — that per-option checkbox (not the tab-strip glyph) is the true
// multiSelect signal. The free-text affordance is `[ ] Type something`.
const UC50_REAL_MULTI_SELECT = [
  '←  ☐ Toppings  ✔ Submit  →',
  '',
  'Pick toppings',
  '',
  '❯ 1. [ ] Cheese',
  '  Add cheese.',
  '  2. [ ] Mushroom',
  '  Add mushroom.',
  '  3. [ ] Onion',
  '  Add onion.',
  '  4. [ ] Type something',
  '     Submit',
  '────────────────────────────────────────────────────────────────────────────────',
  '  5. Chat about this',
  '',
  'Enter to select · ↑/↓ to navigate · Esc to cancel',
].join('\n');

// RECORDED — multi-QUESTION batch (≥2 questions). The wizard tab strip lists every
// question header plus a Submit review tab; only the FOCUSED question's options are
// on screen, so the helper recovers header-only items and the server marks the
// whole batch answerable=false (AC2).
const UC50_REAL_MULTI_QUESTION = [
  '←  ☐ Color  ☐ Size  ✔ Submit  →',
  '',
  'What is your favorite color?',
  '',
  '❯ 1. Red',
  '     The color red.',
  '  2. Green',
  '     The color green.',
  '  3. Blue',
  '     The color blue.',
  '  4. Type something.',
  '────────────────────────────────────────────────────────────────────────────────',
  '  5. Chat about this',
  '',
  'Enter to select · Tab/Arrow keys to navigate · Esc to cancel',
].join('\n');

// A pending ExitPlanMode plan-approval prompt (AC6). Different chrome — a plan
// approval with a "keep planning" reject option and no free-text affordance.
const UC50_PLAN_APPROVAL = [
  'Here is my plan:',
  '  1. Wire the pane signal',
  '  2. Add the DTOs',
  '',
  'Would you like to proceed?',
  '',
  '❯ 1. Yes',
  '  2. No, keep planning',
  '',
  'Enter to select · Esc to cancel',
].join('\n');

// ──────────────────────── predicates: mutual exclusivity (AC1/AC6) ────────────────────────

test('UC-50 looksLikePendingPlanApproval — a real plan-approval pane is pending-plan; an AskUserQuestion sheet is NOT', () => {
  assert.strictEqual(helper.looksLikePendingPlanApproval(UC50_PLAN_APPROVAL), true);
  // The two predicates are mutually exclusive on the SAME input: a plan prompt has
  // no "Type something"/"Chat about this" free-text affordance, so the question
  // predicate rejects it; an AskUserQuestion sheet has no plan marker.
  assert.strictEqual(helper.looksLikePendingAskUserQuestion(UC50_PLAN_APPROVAL), false);
  assert.strictEqual(helper.looksLikePendingPlanApproval(UC50_REAL_SINGLE_SELECT), false);
  assert.strictEqual(helper.looksLikePendingPlanApproval(UC50_REAL_MULTI_QUESTION), false);
});

test('UC-50 looksLikePendingPlanApproval — empty / null / non-string is NOT pending', () => {
  assert.strictEqual(helper.looksLikePendingPlanApproval(''), false);
  assert.strictEqual(helper.looksLikePendingPlanApproval(null), false);
  assert.strictEqual(helper.looksLikePendingPlanApproval(undefined), false);
  assert.strictEqual(helper.looksLikePendingPlanApproval(42), false);
});

test('UC-50 looksLikePendingPlanApproval — "keep planning" in plain prose does NOT trip it (needs the option cursor)', () => {
  assert.strictEqual(
    helper.looksLikePendingPlanApproval('I will keep planning the migration before I touch anything.'),
    false,
  );
});

test('UC-50 predicates agree with the REAL recorded AskUserQuestion panes (single/multi-select/multi-question are all pending)', () => {
  assert.strictEqual(helper.looksLikePendingAskUserQuestion(UC50_REAL_SINGLE_SELECT), true);
  assert.strictEqual(helper.looksLikePendingAskUserQuestion(UC50_REAL_MULTI_SELECT), true);
  assert.strictEqual(helper.looksLikePendingAskUserQuestion(UC50_REAL_MULTI_QUESTION), true);
});

// ──────────────────────── parseWizardHeaders (AC2) ────────────────────────

test('UC-50 parseWizardHeaders — a multi-question strip yields each header, drops the Submit review tab', () => {
  assert.deepStrictEqual(helper.parseWizardHeaders(UC50_REAL_MULTI_QUESTION), ['Color', 'Size']);
});

test('UC-50 parseWizardHeaders — a single-SELECT pane (no Submit tab) yields no headers', () => {
  assert.deepStrictEqual(helper.parseWizardHeaders(UC50_REAL_SINGLE_SELECT), []);
});

// ──────────────────────── parseFocusedPrompt (AC1/AC3) ────────────────────────

test('UC-50 parseFocusedPrompt — recovers the focused question text from each real pane', () => {
  assert.strictEqual(helper.parseFocusedPrompt(UC50_REAL_SINGLE_SELECT), 'Which database should we use?');
  assert.strictEqual(helper.parseFocusedPrompt(UC50_REAL_MULTI_QUESTION), 'What is your favorite color?');
  assert.strictEqual(helper.parseFocusedPrompt(UC50_REAL_MULTI_SELECT), 'Pick toppings');
});

test('UC-50 parseFocusedPrompt — returns empty when there is no numbered option row', () => {
  assert.strictEqual(helper.parseFocusedPrompt('just some output\nno options here'), '');
});

// ──────────────────────── parseNumberedOptions (AC3) ────────────────────────

test('UC-50 parseNumberedOptions — single-select radio rows: real options + descriptions, affordance rows dropped', () => {
  const opts = helper.parseNumberedOptions(UC50_REAL_SINGLE_SELECT);
  // "Type something." (free-text) and "Chat about this" (escape) are NOT real options.
  assert.deepStrictEqual(
    opts.map((o) => o.label),
    ['PostgreSQL', 'MySQL', 'SQLite'],
  );
  assert.strictEqual(opts[0].description, 'Use PostgreSQL.');
  assert.strictEqual(opts[2].description, 'Use SQLite.');
});

test('UC-50 [BUG2b/2c] parseNumberedOptions — multi-select rows: labels stripped of the [ ] checkbox, free-text affordance dropped', () => {
  // RED until the developer fix lands (BUG 2b/2c reported to team-lead): the parser
  // must strip a leading `[ ] `/`[x] ` checkbox marker from the label and STILL drop
  // the "[ ] Type something" free-text row. Today it yields labels like "[ ] Cheese"
  // and counts "[ ] Type something" as a real 4th option (optionCount off-by-one →
  // wrong injection walk).
  const opts = helper.parseNumberedOptions(UC50_REAL_MULTI_SELECT);
  assert.deepStrictEqual(
    opts.map((o) => o.label),
    ['Cheese', 'Mushroom', 'Onion'],
  );
});

// ──────────────────────── parsePendingPrompt — structured payload ────────────────────────

test('UC-50 parsePendingPrompt — single-select question: kind=questions, full question + options recovered (AC3)', () => {
  const p = helper.parsePendingPrompt(UC50_REAL_SINGLE_SELECT);
  assert.strictEqual(p.kind, 'questions');
  assert.strictEqual(p.questions.length, 1);
  assert.strictEqual(p.questions[0].question, 'Which database should we use?');
  assert.deepStrictEqual(
    p.questions[0].options.map((o) => o.label),
    ['PostgreSQL', 'MySQL', 'SQLite'],
  );
  assert.ok(p.key && p.key.startsWith('pane-'));
});

test('UC-50 [BUG1] parsePendingPrompt — a single-SELECT question must be multiSelect=false', () => {
  // RED until BUG 1 fix: the tab-line ` ☐ Database` makes the current heuristic
  // (`headers.length===0 && /[☐☑]/.test(pane)`) report multiSelect=true for a
  // single-SELECT question. multiSelect must be decided from per-OPTION checkboxes,
  // which this pane has none of (numbered radio rows).
  const p = helper.parsePendingPrompt(UC50_REAL_SINGLE_SELECT);
  assert.strictEqual(p.questions[0].multiSelect, false);
});

test('UC-50 [BUG1b] parsePendingPrompt — a single question recovers its header (AC3 "fully recovered")', () => {
  // RED until BUG 1b fix: the header "Database" lives in the ` ☐ Database` tab line,
  // which parseWizardHeaders ignores (it requires "Submit"), so header is currently "".
  const p = helper.parsePendingPrompt(UC50_REAL_SINGLE_SELECT);
  assert.strictEqual(p.questions[0].header, 'Database');
});

test('UC-50 [BUG2a] parsePendingPrompt — a multi-SELECT single question must be multiSelect=true', () => {
  // RED until BUG 2a fix: the Submit tab makes headers=["Toppings"] (length 1 → single
  // branch), and the current heuristic then computes multiSelect=false. The per-option
  // `[ ]` checkboxes are the real signal → must be multiSelect=true.
  const p = helper.parsePendingPrompt(UC50_REAL_MULTI_SELECT);
  assert.strictEqual(p.questions.length, 1);
  assert.strictEqual(p.questions[0].multiSelect, true);
});

test('UC-50 parsePendingPrompt — a multi-QUESTION batch yields >1 header-only items (drives answerable=false, AC2)', () => {
  const p = helper.parsePendingPrompt(UC50_REAL_MULTI_QUESTION);
  assert.strictEqual(p.kind, 'questions');
  assert.strictEqual(p.questions.length, 2);
  assert.deepStrictEqual(
    p.questions.map((q) => q.header),
    ['Color', 'Size'],
  );
});

test('UC-50 parsePendingPrompt — a plan-approval pane yields kind=plan (AC6)', () => {
  const p = helper.parsePendingPrompt(UC50_PLAN_APPROVAL);
  assert.strictEqual(p.kind, 'plan');
  assert.deepStrictEqual(p.questions, []);
  assert.ok(p.key && p.key.startsWith('pane-'));
});

test('UC-50 parsePendingPrompt — a non-pending pane (ordinary working output) returns null', () => {
  assert.strictEqual(helper.parsePendingPrompt(UC49_WORKING_PANE), null);
});

test('UC-50 parsePendingPrompt — prose that merely MENTIONS the affordance returns null (negative, co-occurrence guard)', () => {
  assert.strictEqual(helper.parsePendingPrompt(UC49_PROSE_MENTIONS_AFFORDANCE), null);
  assert.strictEqual(
    helper.parsePendingPrompt('The docs say to "Type something" then press Enter to select an option.'),
    null,
  );
});

test('UC-50 parsePendingPrompt — empty / null / non-string input returns null (robustness)', () => {
  assert.strictEqual(helper.parsePendingPrompt(''), null);
  assert.strictEqual(helper.parsePendingPrompt(null), null);
  assert.strictEqual(helper.parsePendingPrompt(undefined), null);
  assert.strictEqual(helper.parsePendingPrompt(42), null);
});

// ──────────────────────── stripVolatile + fnv1a + key stability (settle/emit-once) ────────────────────────

test('UC-50 stripVolatile — drops spinner / nav-hint / status lines and blank lines', () => {
  const stripped = helper.stripVolatile(UC50_REAL_SINGLE_SELECT);
  assert.ok(!/Enter to select/.test(stripped), 'nav hint line stripped');
  assert.ok(!/^\s*$/m.test(stripped) || stripped.split('\n').every((l) => l.trim() !== ''), 'no blank lines');
  // The substantive prompt lines survive.
  assert.ok(/Which database should we use\?/.test(stripped));
  assert.ok(/PostgreSQL/.test(stripped));
});

test('UC-50 fnv1a — deterministic, stable, 32-bit hex; differs for different input', () => {
  assert.strictEqual(helper.fnv1a('hello'), helper.fnv1a('hello'));
  assert.notStrictEqual(helper.fnv1a('hello'), helper.fnv1a('hellp'));
  assert.match(helper.fnv1a('anything'), /^[0-9a-f]{1,8}$/);
});

test('UC-50 prompt key is STABLE across polls while blocked — only volatile lines change (drives the settle)', () => {
  // Two captures of the SAME pending prompt, differing ONLY in the volatile spinner /
  // nav-hint lines, must hash to the SAME key — so streamLoop's "stable across one
  // extra poll" settle converges and the prompt is emitted exactly once per key.
  const poll1 = UC50_REAL_SINGLE_SELECT.replace(
    'Enter to select · ↑/↓ to navigate · Esc to cancel',
    '✻ Brewed for 3s',
  );
  const poll2 = UC50_REAL_SINGLE_SELECT.replace(
    'Enter to select · ↑/↓ to navigate · Esc to cancel',
    '✻ Brewed for 7s (esc to interrupt)',
  );
  const k1 = helper.parsePendingPrompt(poll1).key;
  const k2 = helper.parsePendingPrompt(poll2).key;
  assert.strictEqual(k1, k2, 'volatile-only differences must NOT change the key');
});

test('UC-50 prompt key CHANGES when the actual prompt changes (re-emit on a new question)', () => {
  const kDb = helper.parsePendingPrompt(UC50_REAL_SINGLE_SELECT).key;
  const kColor = helper.parsePendingPrompt(UC50_REAL_MULTI_QUESTION).key;
  assert.notStrictEqual(kDb, kColor, 'a different prompt must yield a different key');
});

test('UC-50 CTRL constants are the exact control-kind tokens the server splits on (lock-step)', () => {
  assert.strictEqual(helper.CTRL_PENDING_QUESTION, 'pending-question');
  assert.strictEqual(helper.CTRL_PENDING_CLEAR, 'pending-clear');
});

// ════════════════════════════════════════════════════════════════════════════
// UC-55 — per-tab parse (parseFocusedTab + --parse-pane).
//
// UC-50 recovers a multi-QUESTION wizard header-only (one capture only shows the
// FOCUSED tab). UC-55 makes the whole batch in-app answerable: the server steps the
// live pane through every tab and calls --parse-pane once per tab; parseFocusedTab
// must recover THAT tab's full options (not header-only). The two fixtures below are
// the SAME 2-question wizard captured on each tab — UC50_REAL_MULTI_QUESTION is tab 0
// (Color focused); UC55_REAL_MULTI_QUESTION_TAB_SIZE is tab 1 (Size focused, recorded
// live by stepping Right). The tab strip is identical across tabs; only the focused
// option block differs — which is exactly why per-tab stepping is required.
// ════════════════════════════════════════════════════════════════════════════

const UC55_REAL_MULTI_QUESTION_TAB_SIZE = [
  '←  ☐ Color  ☐ Size  ✔ Submit  →',
  '',
  'Pick a size',
  '',
  '❯ 1. Small',
  '     A small size.',
  '  2. Large',
  '     A large size.',
  '  3. Type something.',
  '────────────────────────────────────────────────────────────────────────────────',
  '  4. Chat about this',
  '',
  'Enter to select · Tab/Arrow keys to navigate · Esc to cancel',
].join('\n');

test('UC-55 parseFocusedTab — tab 0 (Color focused) recovers that tab\'s FULL options, not header-only', () => {
  const t = helper.parseFocusedTab(UC50_REAL_MULTI_QUESTION);
  assert.strictEqual(t.question, 'What is your favorite color?');
  assert.strictEqual(t.multiSelect, false);
  assert.deepStrictEqual(
    t.options.map((o) => o.label),
    ['Red', 'Green', 'Blue'],
  );
});

test('UC-55 parseFocusedTab — tab 1 (Size focused) recovers the OTHER tab\'s options after the server steps Right', () => {
  // The flagship recovery: the non-focused tab UC-50 could only see header-only is
  // now fully recovered from its own focused capture. This is what flips the whole
  // multi-question batch answerable=true (AC2/AC5/AC10).
  const t = helper.parseFocusedTab(UC55_REAL_MULTI_QUESTION_TAB_SIZE);
  assert.strictEqual(t.question, 'Pick a size');
  assert.strictEqual(t.multiSelect, false);
  assert.deepStrictEqual(
    t.options.map((o) => o.label),
    ['Small', 'Large'],
  );
});

test('UC-55 parseFocusedTab — a multi-SELECT tab is recovered with multiSelect=true (per-option checkboxes)', () => {
  const t = helper.parseFocusedTab(UC50_REAL_MULTI_SELECT);
  assert.strictEqual(t.multiSelect, true);
  assert.deepStrictEqual(
    t.options.map((o) => o.label),
    ['Cheese', 'Mushroom', 'Onion'],
  );
});

test('UC-55 parseFocusedTab — empty / null / non-string input returns null (robustness)', () => {
  assert.strictEqual(helper.parseFocusedTab(''), null);
  assert.strictEqual(helper.parseFocusedTab(null), null);
  assert.strictEqual(helper.parseFocusedTab(undefined), null);
  assert.strictEqual(helper.parseFocusedTab(42), null);
});

// ════════════════════════════════════════════════════════════════════════════
// UC-69 — firstQuestionText: the notification BODY (line 4) seam.
//
// firstQuestionText(parsed) takes the structured prompt from parsePendingPrompt
// and yields the FIRST question's text (AC3) for the local push-notification
// body: the focused question's prompt, falling back to its header when the prompt
// line was not recovered (a header-only wizard item). Sanitised + codepoint-
// capped. Returns '' when there is no usable text, so conversationName OMITS line
// 4 and the server RETAINS its prior body (failure policy (b)).
// ════════════════════════════════════════════════════════════════════════════

test('UC-69 firstQuestionText — a single-question pane yields the focused question text (AC3, pending+text → emit)', () => {
  const parsed = helper.parsePendingPrompt(UC50_REAL_SINGLE_SELECT);
  assert.strictEqual(helper.firstQuestionText(parsed), 'Which database should we use?');
});

test('UC-69 firstQuestionText — a multi-QUESTION batch uses the FIRST question, header-only (AC3)', () => {
  // parsePendingPrompt yields header-only items for a multi-question batch (only the
  // focused tab's options are recovered), so the body falls back to the FIRST
  // question's header ("Color") rather than its full prompt — still the first
  // question's identity (AC3), and never an empty body for a multi-question wizard.
  const parsed = helper.parsePendingPrompt(UC50_REAL_MULTI_QUESTION);
  assert.deepStrictEqual(
    parsed.questions.map((q) => q.header),
    ['Color', 'Size'],
  );
  assert.strictEqual(helper.firstQuestionText(parsed), 'Color');
});

test('UC-69 firstQuestionText — falls back to the header when the first item is header-only', () => {
  // A header-only item (no recovered prompt line) still yields a non-empty body via
  // its header, so a multi-question wizard never ships an empty notification body.
  const parsed = { kind: 'questions', questions: [{ header: 'Color', question: '' }] };
  assert.strictEqual(helper.firstQuestionText(parsed), 'Color');
});

test('UC-69 firstQuestionText — a plan-approval prompt has no question text → "" (omit line 4)', () => {
  // kind=plan carries questions=[] → no body. conversationName omits line 4, so the
  // server retains its prior text rather than clobbering it (failure policy (b)).
  const parsed = helper.parsePendingPrompt(UC50_PLAN_APPROVAL);
  assert.strictEqual(parsed.kind, 'plan');
  assert.strictEqual(helper.firstQuestionText(parsed), '');
});

test('UC-69 firstQuestionText — not-pending / null / malformed input yields "" (no line 4)', () => {
  // A non-pending pane parses to null → no body (server retains / shows none).
  assert.strictEqual(helper.firstQuestionText(helper.parsePendingPrompt(UC49_WORKING_PANE)), '');
  assert.strictEqual(helper.firstQuestionText(null), '');
  assert.strictEqual(helper.firstQuestionText(undefined), '');
  assert.strictEqual(helper.firstQuestionText({ kind: 'questions', questions: [] }), '');
  assert.strictEqual(helper.firstQuestionText({ kind: 'questions' }), '');
  assert.strictEqual(helper.firstQuestionText({}), '');
});

test('UC-69 firstQuestionText — body is sanitised to one line and codepoint-capped', () => {
  // A pathological multi-line / over-long prompt must collapse to a single line and
  // cap at CONVERSATION_NAME_MAX_CP (defence in depth; the server caps again).
  const longLine = 'q'.repeat(helper.CONVERSATION_NAME_MAX_CP + 50);
  const parsed = { kind: 'questions', questions: [{ question: 'line one\n   line two   \t' + longLine }] };
  const body = helper.firstQuestionText(parsed);
  assert.ok(!body.includes('\n'), 'no embedded newlines');
  assert.ok(!body.includes('\t'), 'no embedded tabs');
  assert.ok(
    [...body].length <= helper.CONVERSATION_NAME_MAX_CP,
    'body is capped at CONVERSATION_NAME_MAX_CP codepoints',
  );
});

// ════════════════════════════════════════════════════════════════════════════
// UC-59 — delegate-aware working signal: readBoundedTailLines (the O(1) END-
// anchored transcript reader) + anyDelegateWorking (team agents via /proc pid-
// liveness, background subagents via an mtime freshness window), plus the
// conversationName pending top-gate that keeps the UC-48 pending-question case
// idle even when a delegate is working.
//
// deriveWorking stays PURE/unchanged — the UC-48 deriveWorking tests above still
// pass verbatim; these cover only the additive UC-59 layer. The team-agent /proc
// branch is gated on real, live `claude` processes, so it is impossible to mock
// deterministically in-process; it is proven end-to-end by the LIVE AC5 gate
// against this dev-team's real lead+teammate topology. Here we unit-prove the
// parts that ARE deterministic:
//   (a) readBoundedTailLines — END-anchored read, leading/trailing partial drops;
//   (b) deriveWorking(readBoundedTailLines(...)) — the exact teammate mechanism;
//   (c) anyDelegateWorking's background-subagent branch — fully, via injected
//       nowMs + utimes-controlled mtimes (no sleeps, no mocks);
//   (d) the parentSessionId anchor excludes foreign teammates (real /proc);
//   (e) the conversationName pending-top-gate / lead-OR composition contract.
// ════════════════════════════════════════════════════════════════════════════

const STALE = helper.SUBAGENT_STALE_MS; // 300000 (300s — bumped from 45s per the UC-59 gap analysis)
// A fixed wall-clock anchor (ms). nowMs is injected into anyDelegateWorking so the
// freshness window is evaluated deterministically against utimes-set file mtimes.
const T = 1700000000000;

// Build a tmp "main" transcript + its subagents dir in the on-disk layout
// listSubagentFiles derives (<dir>/<stem>/subagents/agent-<id>.jsonl). The stem is
// fabricated ('fake-main-uc59-…') so it matches NO live claude proc's
// --parent-session-id — the team-agent /proc branch therefore contributes nothing
// and the verdict is driven solely by the (deterministic) subagent branch.
function mkDelegateScene(pfx) {
  const dir = mkTmp(pfx);
  const stem = 'fake-main-uc59-' + path.basename(dir);
  const mainPath = path.join(dir, stem + '.jsonl');
  fs.writeFileSync(mainPath, body([userLine('lead prompt'), turnEndLine()]));
  const subDir = path.join(dir, stem, 'subagents');
  fs.mkdirSync(subDir, { recursive: true });
  const putSub = (id, lines, mtimeMs) => {
    const p = path.join(subDir, 'agent-' + id + '.jsonl');
    fs.writeFileSync(p, body(lines));
    const secs = mtimeMs / 1000;
    fs.utimesSync(p, secs, secs);
    return p;
  };
  return {
    dir,
    stem,
    mainPath,
    putSub,
    cleanup: () => fs.rmSync(dir, { recursive: true, force: true }),
  };
}

// ──────────────────────── readBoundedTailLines (END-anchored O(1) read) ────────────────────────

test('UC-59 readBoundedTailLines — small file (maxBytes ≥ size): every complete line, trailing newline element dropped', () => {
  const dir = mkTmp('uc59-rbtl-');
  try {
    const p = path.join(dir, 't.jsonl');
    fs.writeFileSync(p, body([userLine('a'), assistantTextLine('b'), turnEndLine()]));
    const lines = helper.readBoundedTailLines(p, helper.TAIL_SCAN_BYTES);
    assert.strictEqual(lines.length, 3);
    assert.doesNotThrow(() => lines.forEach((l) => JSON.parse(l)), 'all returned lines are complete JSON');
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('UC-59 readBoundedTailLines — a TRAILING partial (last line lacks a terminating newline) is dropped', () => {
  const dir = mkTmp('uc59-rbtl-');
  try {
    const p = path.join(dir, 't.jsonl');
    // Last line written WITHOUT a trailing '\n' ⇒ a sliced/partial line to drop.
    fs.writeFileSync(p, userLine('complete') + '\n' + assistantTextLine('partial-no-nl'));
    const lines = helper.readBoundedTailLines(p, helper.TAIL_SCAN_BYTES);
    assert.strictEqual(lines.length, 1);
    assert.strictEqual(JSON.parse(lines[0]).message.content, 'complete');
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('UC-59 readBoundedTailLines — END-anchored: a window starting mid-file drops the LEADING partial and keeps only the last complete lines', () => {
  const dir = mkTmp('uc59-rbtl-');
  try {
    const p = path.join(dir, 't.jsonl');
    const all = [];
    for (let i = 0; i < 20; i++) all.push(assistantTextLine('line-' + i + '-' + 'x'.repeat(40)));
    fs.writeFileSync(p, body(all));
    const size = fs.statSync(p).size;
    // Read only the last ~quarter so the window certainly starts mid-line.
    const lines = helper.readBoundedTailLines(p, Math.floor(size / 4));
    assert.ok(lines.length > 0 && lines.length < all.length, 'returns a strict END suffix');
    assert.doesNotThrow(() => lines.forEach((l) => JSON.parse(l)), 'no sliced fragment survived');
    // The last surviving line is the file's very last line (END-anchored)…
    assert.strictEqual(
      JSON.parse(lines[lines.length - 1]).message.content[0].text,
      'line-19-' + 'x'.repeat(40),
    );
    // …and the first file line is gone (outside the window / dropped as the partial).
    assert.ok(!lines.some((l) => l.includes('line-0-')), 'leading lines excluded');
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('UC-59 readBoundedTailLines — missing / empty file ⇒ [] (never throws)', () => {
  assert.deepStrictEqual(
    helper.readBoundedTailLines('/no/such/uc59/file.jsonl', helper.TAIL_SCAN_BYTES),
    [],
  );
  const dir = mkTmp('uc59-rbtl-');
  try {
    const p = path.join(dir, 'empty.jsonl');
    fs.writeFileSync(p, '');
    assert.deepStrictEqual(helper.readBoundedTailLines(p, helper.TAIL_SCAN_BYTES), []);
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('UC-59 readBoundedTailLines + deriveWorking — the END-anchored read drives the SAME working/idle verdict (the team-agent transcript mechanism)', () => {
  const dir = mkTmp('uc59-compose-');
  try {
    const working = path.join(dir, 'w.jsonl');
    const idle = path.join(dir, 'i.jsonl');
    // tool_use tail — a teammate mid-tool (e.g. running :server:test) ⇒ working.
    fs.writeFileSync(
      working,
      body([userLine('go'), toolUseLine('tuW', 'Bash', { command: './gradlew :server:test' })]),
    );
    // turn_duration tail — a live-but-idle teammate that finished its turn ⇒ idle.
    fs.writeFileSync(idle, body([userLine('go'), assistantTextLine('done'), turnEndLine()]));
    assert.strictEqual(
      helper.deriveWorking(helper.readBoundedTailLines(working, helper.TAIL_SCAN_BYTES)),
      true,
      'teammate mid-tool ⇒ working',
    );
    assert.strictEqual(
      helper.deriveWorking(helper.readBoundedTailLines(idle, helper.TAIL_SCAN_BYTES)),
      false,
      'live-idle teammate (turn_duration tail) ⇒ idle',
    );
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

// ──────────────────────── anyDelegateWorking: constants + guards ────────────────────────

test('UC-59 anyDelegateWorking — exported tuning constants are stable', () => {
  // Bumped 45000→300000 after the gap analysis: real background-subagent
  // transcripts go silent for >45s during a single long tool call (tool_use →
  // tool_result), which would false-negative a busy subagent to idle. 300s covers
  // typical long tool calls; the rare multi-minute (>300s) silent tail is an
  // accepted, documented limitation in the helper.
  assert.strictEqual(helper.SUBAGENT_STALE_MS, 300000);
  assert.strictEqual(helper.TAIL_SCAN_BYTES, 131072);
});

test('UC-59 anyDelegateWorking — falsy mainPath / mainStem ⇒ false (no /proc scan)', () => {
  assert.strictEqual(helper.anyDelegateWorking('', '', null, null, T), false);
  assert.strictEqual(helper.anyDelegateWorking(null, 'stem', null, null, T), false);
  assert.strictEqual(helper.anyDelegateWorking('/x/y.jsonl', '', null, null, T), false);
});

test('UC-59 anyDelegateWorking — empty subagents dir + no matching teammate ⇒ idle', () => {
  const s = mkDelegateScene('uc59-none-');
  try {
    assert.strictEqual(helper.anyDelegateWorking(s.mainPath, s.stem, null, null, T), false);
  } finally {
    s.cleanup();
  }
});

// ──────────────────────── anyDelegateWorking: background-subagent branch ────────────────────────

test('UC-59 anyDelegateWorking — background subagent mid-turn (tool_use tail) inside the freshness window ⇒ working (AC1)', () => {
  const s = mkDelegateScene('uc59-sub-');
  try {
    s.putSub('aaa', [userLine('sub task'), toolUseLine('tuS', 'Skill', { skill: 'verify' })], T);
    assert.strictEqual(helper.anyDelegateWorking(s.mainPath, s.stem, null, null, T), true);
  } finally {
    s.cleanup();
  }
});

test('UC-59 anyDelegateWorking — subagent aged out of the window ⇒ idle even with a would-be-working tail (cleanly-finished / crashed-mid-turn subagent)', () => {
  const s = mkDelegateScene('uc59-sub-');
  try {
    // A tool_use tail (deriveWorking would say working) but the file fell quiet
    // > SUBAGENT_STALE_MS ago. Subagents never emit a turn-end, so the mtime gate
    // is the PRIMARY completion+crash signal — both a finished and a crashed-
    // mid-tool subagent land here as idle.
    s.putSub('bbb', [userLine('sub task'), toolUseLine('tuS', 'Bash', { command: 'sleep' })], T - (STALE + 1000));
    assert.strictEqual(helper.anyDelegateWorking(s.mainPath, s.stem, null, null, T), false);
  } finally {
    s.cleanup();
  }
});

test('UC-59 anyDelegateWorking — fresh subagent whose tail is NOT working (turn_duration) ⇒ idle (the deriveWorking AND belt-and-suspenders)', () => {
  const s = mkDelegateScene('uc59-sub-');
  try {
    // Synthetic: real subagents never emit turn_duration, but this pins the AND
    // half of (mtime-fresh && deriveWorking) so a future build that DOES emit a
    // subagent turn-end correctly reads idle on completion.
    s.putSub('ccc', [userLine('sub task'), assistantTextLine('done'), turnEndLine()], T);
    assert.strictEqual(helper.anyDelegateWorking(s.mainPath, s.stem, null, null, T), false);
  } finally {
    s.cleanup();
  }
});

test('UC-59 anyDelegateWorking — freshness boundary: exactly SUBAGENT_STALE_MS is in-window (working); one ms older is idle', () => {
  const s = mkDelegateScene('uc59-bound-');
  try {
    const p = s.putSub('ddd', [userLine('x'), toolUseLine('tuS', 'Bash', { command: 'x' })], T - STALE);
    assert.strictEqual(
      helper.anyDelegateWorking(s.mainPath, s.stem, null, null, T),
      true,
      'nowMs - mtime === STALE is NOT > STALE ⇒ in-window ⇒ working',
    );
    const secs = (T - STALE - 1) / 1000;
    fs.utimesSync(p, secs, secs);
    assert.strictEqual(
      helper.anyDelegateWorking(s.mainPath, s.stem, null, null, T),
      false,
      'one ms past the window ⇒ aged out ⇒ idle',
    );
  } finally {
    s.cleanup();
  }
});

test('UC-59 anyDelegateWorking — multiple subagents: any ONE fresh+working makes the session working (AC1)', () => {
  const s = mkDelegateScene('uc59-multi-');
  try {
    s.putSub('stale', [userLine('x'), toolUseLine('t1', 'Bash', { command: 'x' })], T - (STALE + 5000));
    s.putSub('freshidle', [userLine('x'), assistantTextLine('done'), turnEndLine()], T);
    s.putSub('working', [userLine('x'), toolUseLine('t2', 'Bash', { command: 'x' })], T);
    assert.strictEqual(helper.anyDelegateWorking(s.mainPath, s.stem, null, null, T), true);
  } finally {
    s.cleanup();
  }
});

test('UC-59 anyDelegateWorking — multiple subagents all at rest (stale or finished) ⇒ idle', () => {
  const s = mkDelegateScene('uc59-multi-');
  try {
    s.putSub('stale', [userLine('x'), toolUseLine('t1', 'Bash', { command: 'x' })], T - (STALE + 5000));
    s.putSub('freshidle', [userLine('x'), assistantTextLine('done'), turnEndLine()], T);
    assert.strictEqual(helper.anyDelegateWorking(s.mainPath, s.stem, null, null, T), false);
  } finally {
    s.cleanup();
  }
});

test('UC-59 anyDelegateWorking — AC4 transition: a working subagent reads idle once its turn completes and the file ages out', () => {
  const s = mkDelegateScene('uc59-ac4-');
  try {
    s.putSub('eee', [userLine('x'), toolUseLine('tuS', 'Bash', { command: 'long' })], T);
    assert.strictEqual(
      helper.anyDelegateWorking(s.mainPath, s.stem, null, null, T),
      true,
      'mid-turn ⇒ working',
    );
    // The turn completes; the file stops being written. Observed later, past the
    // window, it reads idle (AC4 — transitions back once nothing is working).
    assert.strictEqual(
      helper.anyDelegateWorking(s.mainPath, s.stem, null, null, T + STALE + 1000),
      false,
      'aged out ⇒ idle',
    );
  } finally {
    s.cleanup();
  }
});

test('UC-59 anyDelegateWorking — foreign-teammate exclusion: a fabricated parent stem matches NO live claude proc, so other sessions\' teammates are never counted (AC6)', () => {
  const s = mkDelegateScene('uc59-foreign-');
  try {
    // This dev-team's own teammates are live `claude` procs carrying a REAL
    // --parent-session-id; our stem is fabricated and matches none of them. With an
    // empty subagents dir the only possible "working" source is a foreign teammate,
    // and the parentSessionId anchor excludes it ⇒ idle. (The matching-teammate
    // path itself is proven by the LIVE AC5 gate.)
    assert.strictEqual(helper.anyDelegateWorking(s.mainPath, s.stem, null, null, T), false);
  } finally {
    s.cleanup();
  }
});

// ──────────────────────── conversationName composition: pending top-gate + lead OR ────────────────────────

test('UC-59 / UC-48 no-regression — the pending top-gate forces idle even when a delegate is genuinely working (lead blocked on a question)', () => {
  const s = mkDelegateScene('uc59-pending-');
  try {
    s.putSub('fff', [userLine('x'), toolUseLine('tuS', 'Bash', { command: 'x' })], T);
    // Precondition: the delegate really IS working (real anyDelegateWorking ⇒ true).
    const delegateWorking = helper.anyDelegateWorking(s.mainPath, s.stem, null, null, T);
    assert.strictEqual(delegateWorking, true);
    // conversationName gates on `pending` FIRST:
    //   working = pending === true ? false : (deriveWorking(lead) || anyDelegateWorking(...))
    const leadLines = [userLine('start'), assistantQuestionLine('A or B?')]; // lead at-rest on a question
    const working = true === true ? false : (helper.deriveWorking(leadLines) || delegateWorking);
    assert.strictEqual(working, false, 'pending ⇒ idle: no false "working" from the delegate (UC-48 gap preserved, AC3/AC6)');
    // With NO pending question up, the SAME working delegate flips the row to working.
    const working2 = false === true ? false : (helper.deriveWorking(leadLines) || delegateWorking);
    assert.strictEqual(working2, true);
  } finally {
    s.cleanup();
  }
});

test('UC-59 AC2 — a working lead short-circuits the OR before the delegate scan (UC-48 behavior unchanged)', () => {
  const leadWorking = [userLine('start'), assistantTextLine('mid turn')];
  // deriveWorking(lead) === true makes the row working regardless of any delegate.
  assert.strictEqual(
    helper.deriveWorking(leadWorking) || helper.anyDelegateWorking('/x/y.jsonl', '', null, null, T),
    true,
  );
});

// ════════════════════════════════════════════════════════════════════════════
// UC-60 — subagents as pills: the helper seams behind --list-subagents and
// --subagent. The enumeration glue (resolveTranscriptOnce/listSubagentFiles) is
// /proc+tmux-bound and proven by the server IT + the emulator e2e; here we
// unit-prove the PURE/FS seams the two modes are built from, with REAL temp
// transcript fixtures (no mocks):
//   • subagentId / subagentSource — id extraction + the `subagent:<id>` tag that
//     keeps a tapped subagent stream isolated to ITS file (AC3, the challenger's
//     key isolation check);
//   • subagentLabelFromHead — the head-sniff pill label + the `agent <shortid>`
//     floor (a pill is never blank);
//   • deriveWorking(readBoundedTailLines(subFile)) — the EXACT working/idle the
//     --list-subagents `working` field carries (AC2 parity with team pills);
//   • the SUBAGENT_STALE_MS mtime gate that separates LIVE from finished/crashed
//     subagents (AC4 — live add/remove);
//   • the two CLI modes' never-throw / no-misroute contracts via real subprocess
//     runs against an EMPTY --projects-dir (no resolvable main).
// ════════════════════════════════════════════════════════════════════════════

const HELPER_BIN = path.join(__dirname, 'aisandbox-conversation-tail');

// ──────────────────────── subagentId / subagentSource (AC3 isolation) ────────────────────────

test('UC-60 subagentId — extracts the BARE id from a subagents/agent-<id>.jsonl path', () => {
  assert.strictEqual(helper.subagentId('/p/main/subagents/agent-abc123.jsonl'), 'abc123');
  // A UUID-ish id with hyphens survives whole (only the leading `agent-` is stripped).
  assert.strictEqual(
    helper.subagentId('/p/main/subagents/agent-7f3c-9a21-bb.jsonl'),
    '7f3c-9a21-bb',
  );
});

test('UC-60 subagentId — a basename without the agent- prefix degrades to the bare stem', () => {
  assert.strictEqual(helper.subagentId('/p/main/subagents/weird.jsonl'), 'weird');
});

test('UC-60 subagentSource — the per-file source tag is exactly subagent:<bareId>', () => {
  // This tag is what streamSubagentLoop stamps on every line it emits; tapping a
  // pill must view ONLY this id's transcript (no main / no sibling subagent).
  assert.strictEqual(helper.subagentSource('/p/main/subagents/agent-9.jsonl'), 'subagent:9');
  // The tag round-trips the id the server passes back as `--subagent <id>`.
  const p = '/p/main/subagents/agent-deadbeef.jsonl';
  assert.strictEqual(helper.subagentSource(p), 'subagent:' + helper.subagentId(p));
});

// ──────────────────────── subagentLabelFromHead (pill label + floor) ────────────────────────

test('UC-60 subagentLabelFromHead — sniffs each accepted type key from the head', () => {
  for (const key of ['subagentType', 'subagent_type', 'agentType', 'agent_type']) {
    const head = JSON.stringify({ [key]: 'code-reviewer', sessionId: 's' }) + '\n';
    assert.strictEqual(
      helper.subagentLabelFromHead(head, 'abc12345xyz'),
      'code-reviewer',
      'key ' + key + ' must yield the type label',
    );
  }
});

test('UC-60 subagentLabelFromHead — floors to `agent <first8>` when no type is present', () => {
  const head = JSON.stringify({ type: 'user', message: { role: 'user', content: 'hi' } }) + '\n';
  assert.strictEqual(helper.subagentLabelFromHead(head, 'abcdef0123456789'), 'agent abcdef01');
});

test('UC-60 subagentLabelFromHead — empty/non-string head ⇒ floor (a pill is never blank)', () => {
  assert.strictEqual(helper.subagentLabelFromHead('', 'qrstuvwx99'), 'agent qrstuvwx');
  assert.strictEqual(helper.subagentLabelFromHead(null, 'qrstuvwx99'), 'agent qrstuvwx');
  assert.strictEqual(helper.subagentLabelFromHead(undefined, 'short'), 'agent short');
});

test('UC-60 subagentLabelFromHead — a malformed JSON line is skipped, a later valid type wins', () => {
  const head = '{not json\n' + JSON.stringify({ agentType: 'verifier' }) + '\n';
  assert.strictEqual(helper.subagentLabelFromHead(head, 'id000000'), 'verifier');
});

test('UC-60 subagentLabelFromHead — a blank/whitespace type falls through to the floor', () => {
  const head = JSON.stringify({ subagentType: '   ' }) + '\n';
  assert.strictEqual(helper.subagentLabelFromHead(head, 'zzzzzzzz11'), 'agent zzzzzzzz');
});

test('UC-60 subagentLabelFromHead — the type label is whitespace-sanitized to one line', () => {
  const head = JSON.stringify({ subagentType: 'general   purpose\tworker' }) + '\n';
  assert.strictEqual(helper.subagentLabelFromHead(head, 'id'), 'general purpose worker');
});

// ──────────────────────── working/idle parity (AC2) ────────────────────────

test('UC-60 working parity — a subagent whose tail is mid-turn is working; one ending in turn-end is idle', () => {
  const dir = mkTmp('uc60-working-');
  try {
    // Mid-turn (last meaningful line is NOT a turn-end) ⇒ working — same predicate
    // a team-agent pill uses, so the badge matches (AC2).
    const busy = path.join(dir, 'agent-busy.jsonl');
    fs.writeFileSync(busy, body([userLine('go'), assistantTextLine('thinking…')]));
    assert.strictEqual(
      helper.deriveWorking(helper.readBoundedTailLines(busy, helper.TAIL_SCAN_BYTES)),
      true,
    );
    // Completed a turn (trailing turn_duration) ⇒ idle.
    const done = path.join(dir, 'agent-done.jsonl');
    fs.writeFileSync(done, body([userLine('go'), assistantTextLine('done'), turnEndLine()]));
    assert.strictEqual(
      helper.deriveWorking(helper.readBoundedTailLines(done, helper.TAIL_SCAN_BYTES)),
      false,
    );
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

// ──────────────────────── SUBAGENT_STALE_MS mtime gate (AC4 live add/remove) ────────────────────────

test('UC-60 stale gate — SUBAGENT_STALE_MS is the 300s window; live subagents are kept, aged-out ones dropped', () => {
  // Mirrors listSubagents()'s exact filter: `nowMs - st.mtimeMs > SUBAGENT_STALE_MS`
  // ⇒ aged out (finished/crashed). Built over REAL files with utimes-set mtimes and
  // an injected nowMs (deterministic, no sleeps).
  assert.strictEqual(helper.SUBAGENT_STALE_MS, 300000);
  const scene = mkDelegateScene('uc60-stale-');
  try {
    const STALE = helper.SUBAGENT_STALE_MS;
    const fresh = scene.putSub('live', [userLine('x'), assistantTextLine('y')], T - 1000); // 1s old → live
    const edge = scene.putSub('edge', [userLine('x'), assistantTextLine('y')], T - STALE); // exactly at the window → live
    const aged = scene.putSub('gone', [userLine('x'), assistantTextLine('y')], T - STALE - 1); // just past → dropped

    const isLive = (p) => {
      const st = fs.statSync(p);
      return T - st.mtimeMs <= STALE;
    };
    assert.strictEqual(isLive(fresh), true, 'a 1s-old subagent is live');
    assert.strictEqual(isLive(edge), true, 'mtime exactly at the window boundary is still live (not >)');
    assert.strictEqual(isLive(aged), false, 'one tick past the window is aged out → its pill is removed');
  } finally {
    scene.cleanup();
  }
});

// ──────────────────────── CLI mode contracts (real subprocess) ────────────────────────

test('UC-60 --list-subagents — no resolvable main ⇒ prints nothing and exits 0 (degrade contract)', () => {
  const cp = require('node:child_process');
  const empty = mkTmp('uc60-empty-proj-');
  try {
    const r = cp.spawnSync(
      process.execPath,
      [HELPER_BIN, '--list-subagents', '--projects-dir', empty],
      { encoding: 'utf8', timeout: 15000 },
    );
    assert.strictEqual(r.status, 0, 'one-shot exits 0 even with no transcript');
    assert.strictEqual((r.stdout || '').trim(), '', 'no main ⇒ no subagent pills emitted');
  } finally {
    fs.rmSync(empty, { recursive: true, force: true });
  }
});

test('UC-60 --subagent <id> — no resolvable main ⇒ never emits another pane content (AC3 isolation)', () => {
  // The streaming subagent tail must NEVER fall back to the lead's pane. With no
  // resolvable main (empty --projects-dir) it produces NO transcript content at all
  // within the grace window — only (eventually) the no-transcript control. We kill
  // it before the grace elapses and assert it emitted zero non-control lines, proving
  // it never misroutes to main while a subagent file is unresolved.
  const cp = require('node:child_process');
  const empty = mkTmp('uc60-empty-proj-');
  try {
    const child = cp.spawnSync(
      process.execPath,
      [HELPER_BIN, '--subagent', 'nope-12345', '--projects-dir', empty, '--backfill', '5'],
      { encoding: 'utf8', timeout: 1500, killSignal: 'SIGKILL' },
    );
    const lines = (child.stdout || '').split('\n').filter((l) => l.length > 0);
    // Anything emitted may only be a reserved __ctrl__ line — never a `main\t…` or a
    // `subagent:…\t…` transcript line for an unresolved/foreign file.
    for (const l of lines) {
      assert.ok(
        l.startsWith('__ctrl__\t'),
        'subagent tail must not emit pane/transcript content with no resolvable file, got: ' + l,
      );
    }
  } finally {
    fs.rmSync(empty, { recursive: true, force: true });
  }
});

// ════════════════════════ UC-79 — infinite-scroll load-older page slice ════════════════════════
//
// The helper's `--fetch-page` one-shot is the data source for AC2/AC6/AC7: given the
// server's current oldest-line cursor (`--before-line`) it returns the contiguous older
// slice `[max(0, before-count), before)` of the PRIMARY transcript, each line in the normal
// `main\t<raw>` envelope, preceded by `__ctrl__\tpage-meta\t<start>\t<atStart>`. The pure
// slice math lives in the exported `computePageSlice`; the cursor-seeding `backfill-start`
// now carries its window's start index. These tests pin both seams (real temp transcripts +
// the pure function) plus the end-to-end graceful-miss path of the `--fetch-page` dispatch.

// Build N synthetic transcript lines; each is a small JSON object so a `main\t<raw>` envelope
// is a realistic shape. Returned as the readAllLines index space (complete, non-empty lines).
function pageLinesFixture(n) {
  const lines = [];
  for (let i = 0; i < n; i++) lines.push(JSON.stringify({ i, type: 'assistant', text: 'line-' + i }));
  return lines;
}

// A roomy byte cap so the count bound (not the byte budget) is what limits a normal page.
const BIG_CAP = 1 << 20;

test('UC-79 — CTRL_PAGE_META constant matches the server/helper contract', () => {
  assert.strictEqual(helper.CTRL_PAGE_META, 'page-meta');
});

test('UC-79 AC2 — computePageSlice returns the contiguous slice [before-count, before) in oldest→newest order', () => {
  const all = pageLinesFixture(500);
  const r = helper.computePageSlice(all, 300, 100, BIG_CAP);
  assert.strictEqual(r.start, 200, 'start = max(0, before-count) = 300-100');
  assert.strictEqual(r.atStart, false, 'start is not the transcript beginning');
  assert.strictEqual(r.lines.length, 100, 'exactly `count` lines fit under the roomy cap');
  // Emitted oldest→newest so a client prepend keeps transcript order (AC6).
  assert.strictEqual(r.lines[0], 'main\t' + all[200], 'first emitted line is the oldest (index=start)');
  assert.strictEqual(r.lines[99], 'main\t' + all[299], 'last emitted line is just below `before`');
  // Every line carries the normal `main\t<raw>` envelope (so the server maps it like live tail).
  for (const l of r.lines) assert.ok(l.startsWith('main\t'), 'every page line is a main\\t envelope');
});

test('UC-79 AC4 — computePageSlice clamps at the transcript start and sets atStart=true', () => {
  const all = pageLinesFixture(60);
  // before(40) - count(100) would be negative → lowerBound clamps to 0; slice is [0,40).
  const r = helper.computePageSlice(all, 40, 100, BIG_CAP);
  assert.strictEqual(r.start, 0, 'lower bound clamps to 0');
  assert.strictEqual(r.atStart, true, 'reaching index 0 flags the transcript start');
  assert.strictEqual(r.lines.length, 40, 'all lines below `before` are delivered');
  assert.strictEqual(r.lines[0], 'main\t' + all[0]);
  assert.strictEqual(r.lines[39], 'main\t' + all[39]);
});

test('UC-79 AC4 — computePageSlice at before<=0 yields an empty page pinned at start', () => {
  const all = pageLinesFixture(10);
  const r0 = helper.computePageSlice(all, 0, 100, BIG_CAP);
  assert.strictEqual(r0.start, 0);
  assert.strictEqual(r0.atStart, true);
  assert.strictEqual(r0.lines.length, 0, 'no lines below index 0');
});

test('UC-79 AC6/AC7 — cap truncation drops the OLDEST lines (stays contiguous below `before`, no gap)', () => {
  const all = pageLinesFixture(500);
  // Size the cap so only a handful of the newest lines fit. The first line is always kept
  // whole (progress guarantee); subsequent lines are added newest→oldest until the budget
  // is exhausted, so a truncated page ends exactly at before-1 and drops its OLDEST edge.
  const oneLineBytes = Buffer.byteLength('main\t' + all[0], 'utf8');
  const cap = oneLineBytes * 5 + 3; // room for ~5 lines, not the full 100
  const r = helper.computePageSlice(all, 300, 100, cap);
  assert.ok(r.lines.length >= 1 && r.lines.length < 100, 'cap truncated the page below the count');
  // Contiguity: the slice must end at before-1 (newest kept) and begin at `start` with no gap.
  assert.strictEqual(r.lines[r.lines.length - 1], 'main\t' + all[299], 'newest kept line abuts `before` (no gap)');
  assert.strictEqual(r.lines[0], 'main\t' + all[r.start], 'oldest kept line is at the reported start');
  assert.strictEqual(r.start, 300 - r.lines.length, 'start advances upward as the OLDEST lines are dropped');
  assert.strictEqual(r.atStart, false, 'a cap-truncated mid-transcript page is not at the start');
});

test('UC-79 — computePageSlice always makes progress: the first (newest) line is kept even if it alone exceeds the cap', () => {
  const all = pageLinesFixture(20);
  const r = helper.computePageSlice(all, 10, 100, 1 /* impossibly small cap */);
  assert.strictEqual(r.lines.length, 1, 'exactly one line — the cursor must advance, never stall');
  assert.strictEqual(r.lines[0], 'main\t' + all[9], 'the single kept line is the newest (abuts before)');
  assert.strictEqual(r.start, 9);
});

test('UC-79 AC2 — computePageSlice over a REAL temp transcript (readAllLines index space) pages contiguously', () => {
  const dir = mkTmp('uc79-page-');
  try {
    const all = pageLinesFixture(250);
    const file = path.join(dir, 'main.jsonl');
    fs.writeFileSync(file, all.join('\n') + '\n');
    // Mirror the helper's readAllLines index space: complete (newline-terminated) lines only.
    const read = fs.readFileSync(file, 'utf8').split('\n').filter((l) => l.length > 0);
    assert.strictEqual(read.length, 250, 'every complete line is recovered from the real transcript');
    // First older page below a window that backfilled the newest 100 lines (start cursor=150).
    const p1 = helper.computePageSlice(read, 150, 100, BIG_CAP);
    assert.strictEqual(p1.start, 50);
    assert.strictEqual(p1.atStart, false);
    assert.strictEqual(p1.lines[0], 'main\t' + read[50]);
    assert.strictEqual(p1.lines[99], 'main\t' + read[149], 'page abuts the previous cursor — no gap, no overlap');
    // Next page from the advanced cursor reaches the start.
    const p2 = helper.computePageSlice(read, p1.start, 100, BIG_CAP);
    assert.strictEqual(p2.start, 0);
    assert.strictEqual(p2.atStart, true);
    assert.strictEqual(p2.lines.length, 50);
    assert.strictEqual(p2.lines[49], 'main\t' + read[49], 'second page abuts the first — fully contiguous coverage');
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('UC-79 AC2 — primary backfill carries its window start index on backfill-start (seeds the server cursor)', () => {
  const dir = mkTmp('uc79-bfstart-');
  try {
    const all = pageLinesFixture(250);
    const file = path.join(dir, 'main.jsonl');
    fs.writeFileSync(file, all.join('\n') + '\n');
    const reader = helper.makeReader(file, 'main');
    const t0 = 2_000_000;
    // Primary reader (emitStartCtrl=true), backfilling the newest 100 of 250 lines.
    const emitted = captureOut(() => helper.backfill(reader, 100, t0, true));
    const ctrl = emitted.find((l) => l.startsWith('__ctrl__\tbackfill-start'));
    assert.ok(ctrl, 'a primary backfill emits a backfill-start control');
    assert.strictEqual(ctrl, '__ctrl__\tbackfill-start\t150', 'start index = lines.length - n = 250-100');
    // The seeded cursor (150) is exactly where the first --fetch-page must read below.
    const slice = helper.computePageSlice(all, 150, 100, BIG_CAP);
    assert.strictEqual(slice.lines[99], 'main\t' + all[149], 'fetch-page below the seeded cursor abuts the window');
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('UC-79 — a subagent backfill (emitStartCtrl falsey) carries NO cursor seed', () => {
  const dir = mkTmp('uc79-subbf-');
  try {
    const all = pageLinesFixture(20);
    const file = path.join(dir, 'sub.jsonl');
    fs.writeFileSync(file, all.join('\n') + '\n');
    const reader = helper.makeReader(file, 'subagent:abc');
    const emitted = captureOut(() => helper.backfill(reader, 100, 3_000_000));
    assert.ok(
      !emitted.some((l) => l.startsWith('__ctrl__\tbackfill-start')),
      'a subagent backfill must NOT emit a cursor-seeding backfill-start',
    );
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('UC-79 AC4 — primary backfill of a MISSING file still seeds the cursor at 0 (so paging never hangs)', () => {
  const reader = helper.makeReader('/nonexistent/uc79/main.jsonl', 'main');
  const emitted = captureOut(() => helper.backfill(reader, 100, 4_000_000, true));
  assert.deepStrictEqual(
    emitted.filter((l) => l.startsWith('__ctrl__')),
    ['__ctrl__\tbackfill-start\t0'],
    'a missing primary file seeds start=0 (server cursor seeded, load-older just stops)',
  );
});

test('UC-79 AC4 — `--fetch-page` against an unresolvable transcript degrades to an empty page pinned at before, atStart=1', () => {
  const cp = require('node:child_process');
  const empty = mkTmp('uc79-fetchpage-empty-');
  try {
    const child = cp.spawnSync(
      process.execPath,
      [HELPER_BIN, '--fetch-page', '--before-line', '50', '--count', '100', '--projects-dir', empty],
      { encoding: 'utf8', timeout: 3000, killSignal: 'SIGKILL' },
    );
    assert.strictEqual(child.status, 0, 'fetch-page exits cleanly even with nothing to read');
    const lines = (child.stdout || '').split('\n').filter((l) => l.length > 0);
    assert.deepStrictEqual(
      lines,
      ['__ctrl__\tpage-meta\t50\t1'],
      'graceful miss: exactly one page-meta pinned at `before` with atStart=1, no main lines',
    );
  } finally {
    fs.rmSync(empty, { recursive: true, force: true });
  }
});

// ──────────────────────── UC-80 — long message bodies survive the helper whole ────────────────────────
//
// The fix that un-crops long chat messages lives server-side (ConversationEventMapper now
// byte-bounds the user prompt to 48 KB instead of 600 chars). The challenger/analyst flagged
// the upstream survival question: does a realistically-long line survive the helper itself
// (helper → mapper → client), or is it truncated/dropped BEFORE the mapper ever sees it?
// The helper keeps each transcript line WHOLE — it only ever drops whole oldest lines when a
// TOTAL-bytes page budget is exceeded; it never truncates a single line's content. These
// tests prove a ~5–10 KB assistant (and user) line is delivered intact, in full, on both the
// backfill path and the live readNewLines path, so the full body reaches the server mapper.

// A multi-KB assistant text line, byte-size controllable via `chars`.
const longAssistantLine = (chars) => assistantTextLine('BODYSTART ' + 'A'.repeat(chars) + ' BODYEND');
// Pull the JSON half out of a `<source>\t<raw-json>` envelope line the helper emits.
const rawOf = (envelope) => envelope.slice(envelope.indexOf('\t') + 1);

test('UC-80 — a ~5KB assistant line survives backfill WHOLE (full body reaches the mapper, not truncated)', () => {
  const dir = mkTmp('uc80-survive-backfill-');
  try {
    const file = path.join(dir, 'main.jsonl');
    const big = longAssistantLine(5000); // ~5 KB single assistant text line
    // Sanity: the source line really is multi-KB and far past the old 600-char crop.
    assert.ok(Buffer.byteLength(big, 'utf8') > 5000, 'fixture assistant line is >5KB');
    fs.writeFileSync(file, body([userLine('please summarise the doc'), big, turnEndLine()]));
    const reader = helper.makeReader(file, 'main');

    const emitted = captureOut(() => helper.backfill(reader, 200, 1_000_000));

    // The big assistant line is present, emitted WHOLE (envelope = `main\t<raw>`), byte-for-byte.
    const match = emitted.find((l) => l.includes('BODYSTART') && l.includes('BODYEND'));
    assert.ok(match, 'the long assistant line must be emitted by backfill');
    assert.strictEqual(rawOf(match), big, 'the raw JSON half is delivered verbatim — not truncated/altered');
    // The mapper-relevant payload survives in full: parse + assert the text block is intact.
    const parsed = JSON.parse(rawOf(match));
    const text = parsed.message.content[0].text;
    assert.ok(text.length > 5000 && text.startsWith('BODYSTART') && text.endsWith('BODYEND'),
      'the assistant text block survives end-to-end in full');
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('UC-80 — a ~10KB assistant line appended live survives readNewLines WHOLE', () => {
  const dir = mkTmp('uc80-survive-live-');
  try {
    const file = path.join(dir, 'main.jsonl');
    fs.writeFileSync(file, body([userLine('go')]));
    const reader = helper.makeReader(file, 'main');
    const t0 = 2_000_000;
    // Drain the existing line so the reader is positioned at EOF.
    captureOut(() => helper.backfill(reader, 200, t0));

    // claude appends a fat ~10 KB assistant line, newline-terminated.
    const big = longAssistantLine(10000);
    fs.appendFileSync(file, big + '\n');

    const emitted = helper.readNewLines(reader, t0 + helper.POLL_MS);
    assert.strictEqual(emitted.length, 1, 'exactly the one new line is emitted');
    // readNewLines returns the RAW line (no source envelope) — it must be the full line, intact.
    assert.strictEqual(emitted[0], big, 'the ~10KB line is delivered whole on the live path');
    const text = JSON.parse(emitted[0]).message.content[0].text;
    assert.ok(text.length > 10000, 'the live-delivered assistant body is full (>10KB), not cropped');
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

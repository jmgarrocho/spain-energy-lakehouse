# AI-LOG

How AI was used to build this project, and what it saved. The estimate without AI is how long a senior data
engineer would need without AI: a task breakdown by the `estimator` subagent, written **before** any code
exists, kept in the issue and approved by me. Real time is measured by hooks (`.ai/sessions.log`, `story-time.sh`) from the first
prompt to the PR. How the workflow works: [docs/AI-WORKFLOW.md](docs/AI-WORKFLOW.md).

| Issue | Story | Estimate without AI | Real with AI | What AI did | What I corrected |
|---|---|---|---|---|---|
| #1 | Setup: Maven multi-module, CLAUDE.md, CI | 3 h | ~30 min ¹ | Checked current versions on Maven Central, generated poms, CLAUDE.md, CI. Found Deequ only ships for Spark 3.5, so `domain` and `spark-jobs` target Java 17 (ADR-001) | _to fill_ |
| #2 | AI-assisted workflow: hooks, permissions, subagents, skills | 4 h ² | ~15 min ¹ | Hooks, permissions, 3 subagents, 3 skills, templates, 16 issues + board, workflow doc. Testing the hooks showed the guards allowed commands when their input was unreadable; changed them to fail closed | _to fill at PR review_ |
| #18 | AI estimates the no-AI baseline (`estimator` subagent) | 1 h | ~10 min ¹ | Estimator subagent (read-only, never sees measured times), checkpoint 1 shows its breakdown, docs updated | _to fill at PR review_ |

¹ Wall-clock from timestamps: the hooks were not active while these stories were built (Claude Code was not started in the repo).
² Estimate proposed by the AI and accepted by me, before the `estimator` subagent existed.
³ Estimate adjusted by me at checkpoint 1.

## Lessons learned
_To be filled at each release._

## Totals
| Release | Estimate without AI | Real with AI |
|---|---|---|
| v1.0 | 35 h | — |
| v1.1 | 15 h | — |

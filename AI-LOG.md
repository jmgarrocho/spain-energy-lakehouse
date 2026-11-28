# AI-LOG

How AI was used to build this project, and what it saved. The estimate without AI is written **before**
each story starts; real time is measured by hooks (`.ai/sessions.log`, `story-time.sh`) from the first
prompt to the PR. How the workflow works: [docs/AI-WORKFLOW.md](docs/AI-WORKFLOW.md).

| Issue | Story | Estimate without AI | Real with AI | What AI did | What I corrected |
|---|---|---|---|---|---|
| #1 | Setup: Maven multi-module, CLAUDE.md, CI | 3 h | ~30 min ¹ | Checked current versions on Maven Central, generated poms, CLAUDE.md, CI. Found Deequ only ships for Spark 3.5, so `domain` and `spark-jobs` target Java 17 (ADR-001) | _to fill_ |
| #2 | AI-assisted workflow: hooks, permissions, subagents, skills | 4 h ² | ~15 min ¹ | Hooks, permissions, 3 subagents, 3 skills, templates, 16 issues + board, workflow doc. Testing the hooks showed the guards allowed commands when their input was unreadable; changed them to fail closed | _to fill at PR review_ |

¹ Wall-clock from timestamps: the hooks did not exist yet while these two stories were built.
² Estimate proposed by the AI and accepted by me, not my own number; from #3 on, the estimate is mine.

## Lessons learned
_To be filled at each release._

## Totals
| Release | Estimate without AI | Real with AI |
|---|---|---|
| v1.0 | 35 h | — |
| v1.1 | 15 h | — |

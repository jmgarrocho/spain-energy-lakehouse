# AI-LOG

How AI was used to build this project, and what it saved. The estimate without AI is written **before**
each story starts; the real time is measured from the first prompt to a green `mvn verify`.

| # | Story | Estimate without AI | Real with AI | What AI did | What I corrected |
|---|---|---|---|---|---|
| 1 | Setup: Maven multi-module, CLAUDE.md, CI | 3 h | _in progress_ | Checked current versions on Maven Central, generated poms, CLAUDE.md, CI. Found that Deequ only ships for Spark 3.5, so `domain` and `spark-jobs` target Java 17 (ADR-001) | _pending review_ |

## Lessons learned
_To be filled at each release._

## Totals
| Release | Estimate without AI | Real with AI |
|---|---|---|
| v1.0 | 31 h | — |
| v1.1 | 15 h | — |

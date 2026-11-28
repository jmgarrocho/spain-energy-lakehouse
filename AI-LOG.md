# AI-LOG

How AI was used to build this project, and what it saved. The estimate without AI is how long a senior data
engineer would need without AI: a task breakdown by the `estimator` subagent, written **before** any code
exists, kept in the issue and approved by me. Real time is measured by hooks (`.ai/sessions.log`, `story-time.sh`) from the first
prompt to the PR. How the workflow works: [docs/AI-WORKFLOW.md](docs/AI-WORKFLOW.md).

| Issue | Story | Estimate without AI | Real with AI | What AI did | Human decisions |
|---|---|---|---|---|---|
| #1 | Setup: Maven multi-module, CLAUDE.md, CI | 3 h | ~30 min ¹ | Checked current versions on Maven Central, generated poms, CLAUDE.md, CI. Found Deequ only ships for Spark 3.5, so `domain` and `spark-jobs` target Java 17 (ADR-001) | Required everything free and light docs; chose the project name; accepted Spark 3.5 + Java 17 (ADR-001) |
| #2 | AI-assisted workflow: hooks, permissions, subagents, skills | 4 h ² | ~15 min ¹ | Hooks, permissions, 3 subagents, 3 skills, templates, 16 issues + board, workflow doc. Testing the hooks showed the guards allowed commands when their input was unreadable; changed them to fail closed | Squash merge only, no AI attribution in commits; cut checkpoints to two; asked the AI to draft issues and acceptance criteria; asked for a simple workflow doc |
| #18 | AI estimates the no-AI baseline (`estimator` subagent) | 1 h | ~10 min ¹ | Estimator subagent (read-only, told not to read measured times), checkpoint 1 shows its breakdown; "Human decisions" column filled by the AI from the session | Renamed the "What I corrected" column to "Human decisions" instead of removing it, filled by the AI from our prompts and conversation during the task |
| #3 | REE ingestion Lambda (hexagonal + tests) | 8.5 h | ~31 min ⁴ | Checked a real REE response first (5-minute values even with `time_trunc=hour`, 25-hour DST day, errors as HTTP 400). `SpanishDay` value object, hexagonal Lambda, 89 tests; the test-writer caught a blank `date` silently treated as "yesterday". Reviewer found Apache HttpClient 5 still in the jar and shade dropping the SDK service file; fixed (jar 11.2 → 8.9 MB). Verified two "unverified" review points by experiment: `HttpRequest.timeout` does not cover the body (trickle server, JDK 21), and REE history for this dataset starts around 2019 | Approved story and estimate as drafted (8.5 h). Decided the 6 review points one by one: (1) accept partial days in bronze, silver must refuse incomplete days (#6); (2) hard deadline on the whole HTTP exchange + Lambda timeout note for #5; (3) move `ReeDataset` to `ports`, rename port to `ReeDataSource`, ArchUnit no-cycles rule; (4) strict `YYYY-MM-DD` parsing, no business lower bound (implemented it myself, 881d444); (5) single validated entry point in the use case; (6) no unit test for `BUCKET_NAME` (chose this over the AI-recommended env-map refactor), covered end to end in #15 |
| #6 | Spark Java bronze → silver on Iceberg + Glue (local spike first) | 14 h | ~46 min ⁴ | Used real REE responses for a normal day and both DST days as fixtures (288/300/276 values). Spike showed Spark 3.5 + Iceberg 1.12 tests run on JDK 21 with `--add-opens`, so no JDK 17 toolchain was needed (ADR-001 updated). Job with an all-or-nothing check before a `MERGE` on one partition, 38 tests; the build caught Spark's undeclared checked `SparkException` escaping a `RuntimeException` catch. Reviewer and data-modeler found: unknown series accepted silently, no 5-minute grid check, unparseable `last-update` stored as null, cache not released on failure, failure tests accepting any exception; all fixed. At checkpoint 2 verified by test that Iceberg 1.12 supports `WHEN NOT MATCHED BY SOURCE`, and by experiment that the local Hadoop catalog needs no namespace; proposed the `load_audit` table after the human rejected per-row lineage columns | Approved story and estimate as drafted (14 h, reference 5 h). Decided the 8 review points one by one: (1) `MERGE` deletes rows of the day that vanished from bronze (`WHEN NOT MATCHED BY SOURCE`); (2) rename `source_last_update` → `source_last_update_utc`; (3) lineage in a separate append-only `silver.load_audit` table (bronze SHA-256, rows, snapshot id) instead of per-row columns: rejected the AI's options of repeating `loaded_at_utc`/`bronze_path` in every row and asked for an alternative; (4) fail the job if any of the 4 series is missing (interval counts stay with Deequ, #8); (5) the Glue database belongs to CDK (#5), the job never creates it (chose this over the AI-recommended `IF NOT EXISTS` fallback); (6) Iceberg in the fat jar vs EMR's own decided in #10, noted there; (7) keep `cache()` and document that bronze must not change during a run (chose this over the AI-recommended `localCheckpoint()`); (8) gold hourly key must be UTC-based, noted in `silver.md` and on #7 |

¹ Wall-clock from timestamps: the hooks were not active while these stories were built (Claude Code was not started in the repo).
² Estimate proposed by the AI and accepted by me, before the `estimator` subagent existed.
³ Estimate adjusted by me at checkpoint 1.
⁴ From `.ai/sessions.log`, first prompt to the last review decision (gaps over 30 min ignored). `story-time.sh` reports 24 min because it only counts events on the story branch, which is created after checkpoint 1.

## Lessons learned
_To be filled at each release._

## Totals
| Release | Estimate without AI | Real with AI |
|---|---|---|
| v1.0 | 35 h | — |
| v1.1 | 15 h | — |

# Backlog

Source of context for `/new-story`. Each row is a GitHub issue; criteria are written just in time with
`/new-story <issue>`. Reference estimates (hours without AI) come from the project plan; the estimate
logged in `AI-LOG.md` is the `estimator` subagent's breakdown, approved by the human before each story starts.

| Issue | Story | Module | Release | Ref. estimate | Depends on |
|---|---|---|---|---|---|
| #1 | Project setup: Maven multi-module, CLAUDE.md, CI | all | v1.0 | 3 h | — |
| #2 | AI-assisted workflow: hooks, permissions, subagents, skills | `.claude/` | v1.0 | 4 h | #1 |
| #3 | REE ingestion Lambda (hexagonal + tests) | `ingestion` | v1.0 | 4 h | #2 |
| #4 | AEMET ingestion | `ingestion` | v1.1 | 2 h | #3 |
| #5 | CDK stack: S3, Lambdas, IAM, Scheduler, Glue, SNS/SQS, budget alert | `infra` | v1.0 | 5 h | #3 |
| #6 | Spark Java bronze → silver on Iceberg + Glue (local spike first) | `spark-jobs` | v1.0 | 5 h | #3 |
| #7 | Gold star schema with MERGE | `spark-jobs` | v1.0 | 4 h | #6 |
| #8 | Data quality with Deequ | `spark-jobs` | v1.1 | 2 h | #7 |
| #9 | Step Functions orchestration with error handling | `infra` | v1.0 | 3 h | #5, #7 |
| #10 | EMR Serverless run | `infra` | v1.0 | 3 h | #9 |
| #11 | Demand forecast with Tribuo | `insights` | v1.1 | 3 h | #7 |
| #12 | Daily LLM summary (LangChain4j) | `insights` | v1.0 | 2 h | #7 |
| #13 | Glue + Athena example queries | `infra` | v1.0 | 1 h | #7 |
| #14 | Observability: CloudWatch alarms, X-Ray | `infra` | v1.1 | 2 h | #9 |
| #15 | Integration tests: ArchUnit, Testcontainers + LocalStack | all | v1.1 | 3 h | #3 |
| #35 | Wire AEMET ingestion into CDK and the daily pipeline | `infra` | v1.1 | 2 h | #4 |
| #31 | Glue table over insights daily summaries + `unverified_numbers` query | `infra` | v1.1 | 1 h | #13, #26 |
| #38 | Spike: run the pipeline locally on the Floci AWS emulator | all | v1.1 | 4 h | #15 |
| #40 | Local demo with Docker Compose: Floci + Trino | `scripts`, `docs` | v1.1 | 3 h | #38 |
| #42 | Insights in the local demo: Ollama instead of Bedrock, gold through Trino | `insights`, `scripts` | v1.1 | 4 h | #40, #12 |
| #26 | Wire the insights Lambda into CDK and the daily pipeline | `infra` | v1.0 | 2 h | #10, #12 |
| #33 | First deploy and demo run of the pipeline in AWS | `infra` | v1.0 | 2 h | #10, #13, #26 |
| #16 | Light docs: README, C4, data model, ADRs, AI-LOG summary | `docs` | v1.0 | 4 h | all v1.0 |

**v1.0** = #1–#3, #5–#7, #9, #10, #12, #13, #26, #33, #16 · **v1.1** = #4, #8, #11, #14, #15, #31, #35, #38, #40, #42.
#10 and #26 moved to v1.0 after #12: without them gold never exists in AWS (the transform step is a placeholder), so
#13 has no data to query and the daily summary never runs.
Next: #10 → #26 → #13 → #33 → #16. #33 (demo run) goes before #16 so the final docs report measured results
instead of "(unverified)" points.
Riskiest first: #6 (Spark + Iceberg + Glue versions) right after #3.

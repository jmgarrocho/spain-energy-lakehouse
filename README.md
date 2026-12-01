# Spain Energy Lakehouse

Serverless data lakehouse on AWS for Spain's electricity data: Java, Spark, Apache Iceberg,
Step Functions and LLM-generated daily insights. Built with AI-assisted development, measured in [AI-LOG.md](AI-LOG.md).

> Resumen: plataforma de datos sobre AWS que ingiere datos del sistema eléctrico español (REE) y de AEMET,
> los modela en un lakehouse y genera un resumen diario con un LLM.

**Status:** v1.0 in progress.

## Architecture
```mermaid
flowchart LR
    REE[REE REData API] --> ING
    AEMET[AEMET OpenData] --> ING
    SCH[EventBridge Scheduler] --> SF[Step Functions]
    SF --> ING[Ingestion Lambda<br/>Java 21]
    ING --> BR[(S3 bronze<br/>raw JSON)]
    SF --> SP[Spark jobs<br/>Java 17]
    BR --> SP
    SP --> GD[(S3 silver/gold<br/>Iceberg)]
    GD --- GC[Glue Data Catalog]
    GC --> ATH[Athena]
    SF --> INS[Insights Lambda<br/>forecast + LLM]
    GD --> INS
```

## Modules
| Module | Purpose |
|---|---|
| `domain` | Pure domain model (value objects, rules) |
| `ingestion` | Lambda that pulls REE/AEMET into S3 bronze |
| `spark-jobs` | Spark Java jobs: bronze → silver → gold |
| `insights` | Forecast and LLM daily summary |
| `infra` | AWS CDK app (Java) |

## Build
Requires JDK 21+ and Maven 3.9+.
```bash
mvn -B verify
```

## Deploy
Requires Node.js and the AWS CDK CLI, plus an AWS profile. The budget stack (1 USD alert) goes first: it needs
no bootstrap, so it exists before anything else.
```bash
mvn -B package
cd infra
cdk deploy LakehouseBudget -c alertEmail=<your email>
cdk bootstrap                                 # once per account and region
aws ssm put-parameter --name /spain-energy-lakehouse/aemet-api-key \
  --type SecureString --value <AEMET key>     # once; CloudFormation cannot create a SecureString
                                              # keep the key out of shell history: see infra/CLAUDE.md
cdk deploy Lakehouse -c alertEmail=<your email>
```
Then confirm the SNS subscription email. Details: [infra/CLAUDE.md](infra/CLAUDE.md).

## Run locally
The whole lakehouse on your machine, with no AWS account. Requires Docker (with Compose), Java (JDK 21+), Maven 3.9+,
the AWS CLI v2, the AWS CDK CLI (Node.js) and `jq`. The demo calls the public REE API.
```bash
scripts/local/demo.sh      # ~2 min once the images are pulled (the first run downloads a few GB); run it
                           # again to check that a re-run duplicates nothing
scripts/local/down.sh      # removes every container, network and volume of the demo
```
`demo.sh` starts [Floci](https://github.com/floci-io/floci) (an AWS emulator) and [Trino](https://trino.io) with
`docker compose`, deploys the `Lakehouse` stack to Floci (`-c emr=false`), ingests 2026-10-25 (the 25-hour DST day)
with the real ingestion Lambda, runs the Spark jobs bronze → silver → gold in a local JVM, and runs every saved
Athena query on Trino, the engine behind Athena. Then the insights Lambda writes the daily summary with a local
LLM ([Ollama](https://ollama.com), `qwen2.5:1.5b`, CPU only) instead of Bedrock, reading gold through Trino; the
report shows the summary and recomputes two of its facts in SQL from gold. The result is in `target/local-demo/report.md`; the demo fails if
silver, gold or the DST hours are wrong, if any saved query fails on Trino, or if the summary fails or its facts
disagree with gold. With `AEMET_API_KEY` set, the key goes to the emulated SSM and the whole
Step Functions pipeline runs, AEMET included; without it, AEMET is skipped.

Every AWS call goes to Floci with dummy keys and the AWS config files replaced, so nothing can reach a real account;
every port (Floci 4566, Trino 8080, Ollama 11434) listens on 127.0.0.1 only. Emulated: S3, Lambda, Step Functions, SQS, SNS, SSM, Glue, CloudFormation.
Still needs AWS (demo run, #33): EMR Serverless (the Spark jobs run locally instead), Bedrock (Ollama locally), IAM enforcement (policies are stored, not checked), the budget, and real Athena (Trino and Athena can
differ). Details: [docs/local-emulation.md](docs/local-emulation.md).

## How it is built
AI-assisted, with three human checkpoints per story and deterministic guardrails:
[docs/AI-WORKFLOW.md](docs/AI-WORKFLOW.md). Backlog: [docs/BACKLOG.md](docs/BACKLOG.md) ·
board: [GitHub Project](https://github.com/users/jmgarrocho/projects/7).

## Decisions
See [docs/adr](docs/adr).

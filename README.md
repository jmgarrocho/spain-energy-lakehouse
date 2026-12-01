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
Requires Node.js and the AWS CDK CLI, plus an AWS profile. The budget stack (1 USD alert) goes right after
`cdk bootstrap`, before any lakehouse resource (its custom resource has a Lambda asset, ADR-005).
```bash
mvn -B package
cd infra
cdk bootstrap                                 # once per account and region
cdk deploy LakehouseBudget -c alertEmail=<your email>
aws ssm put-parameter --name /spain-energy-lakehouse/aemet-api-key \
  --type SecureString --value <AEMET key>     # once; CloudFormation cannot create a SecureString
                                              # keep the key out of shell history: see infra/CLAUDE.md
cdk deploy Lakehouse -c alertEmail=<your email>
```
Then confirm the SNS subscription email. Details: [infra/CLAUDE.md](infra/CLAUDE.md).

## How it is built
AI-assisted, with three human checkpoints per story and deterministic guardrails:
[docs/AI-WORKFLOW.md](docs/AI-WORKFLOW.md). Backlog: [docs/BACKLOG.md](docs/BACKLOG.md) ·
board: [GitHub Project](https://github.com/users/jmgarrocho/projects/7).

## Decisions
See [docs/adr](docs/adr).

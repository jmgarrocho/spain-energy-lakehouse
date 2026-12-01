# ADR-006: EMR Serverless can be left out of the stack (`-c emr=false`)

- Status: Accepted
- Date: 2026-11-30

## Context
The first `cdk deploy Lakehouse` (#33) rolled back: EMR Serverless refused to create the application because the
account quota "Max concurrent vCPUs per account" (`L-D05C8A75`) is 0, like the flex quota. The account is an AWS
Free plan project; the quota is adjustable, but an increase takes an AWS review of unknown length. Everything else in
the stack (ingestion, pipeline, alerts, Athena, insights) does not need EMR, and the smoke tests only ingest.

## Options
1. Request the increase and wait: no code change, but the whole deploy and the smoke tests are blocked meanwhile.
2. Request the increase and make the EMR application optional with a context flag: deploy and smoke-test now,
   redeploy with EMR once the quota is approved.
3. Run the Spark jobs elsewhere (EMR on EC2, Glue): more cost and more code, against CLAUDE.md (no Glue jobs).

## Decision
Option 2 (human decision in #33). `-c emr=false` leaves out the EMR Serverless application; the default stays
`true`, so the stack that is meant to run is the one tested and documented. Without EMR a `transform: true` request
fails as `TransformUnavailable` (and sends the alert) instead of being skipped silently, and the state machine role
gets no EMR permissions. The Spark job role and the Spark jar asset stay: they cost nothing and keep the two
variants close.

## Consequences
- Until the quota is raised, deploy with `-c emr=false`; then deploy again without it, which adds the application
  and the Spark states.
- Two shapes of the state machine exist; tests cover both (`EmrOptionalTest`).
- Revisit (remove the flag) if the quota is granted and no other account needs it.

---
name: adr
description: Write an Architecture Decision Record in docs/adr from the template, when a story makes a decision with real trade-offs (engine, format, service, model grain). Usage: /adr <title>
argument-hint: <decision title>
---

# /adr $ARGUMENTS

1. Next number = highest `docs/adr/NNNN-*.md` + 1. File: `docs/adr/NNNN-<kebab-title>.md`.
2. Fill `docs/adr/0000-template.md`: Context (a few lines), 2–3 real Options, Decision with the one or two
   reasons that matter, Consequences (what gets harder, when to revisit). Half a page at most.
3. Cite official documentation for any factual claim (docs.aws.amazon.com, spark.apache.org,
   iceberg.apache.org); mark anything not verified as "(unverified)".
4. Status `Proposed`. Show it to the human; set `Accepted` only after they agree.
5. Link it from the story's PR description.

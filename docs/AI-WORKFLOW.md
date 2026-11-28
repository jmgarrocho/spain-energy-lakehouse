# AI-assisted workflow

How this project is built with Claude Code. One rule drives the setup:
**instructions guide the AI, deterministic controls enforce.** Anything critical is a hook, a test,
a permission or a GitHub rule, not just a line in `CLAUDE.md`.

## The flow: three human checkpoints

```mermaid
flowchart LR
    A["/new-story N"] --> B{"CHECKPOINT 1<br/>approve story<br/>+ estimate"}
    B -->|changes| A
    B -->|approved| C["test-writer<br/>tests from criteria"]
    C --> D["implement until<br/>mvn verify is green"]
    D --> E["reviewer + data-modeler<br/>fresh-context review"]
    E --> F["fix clear defects"]
    F --> G{"CHECKPOINT 2<br/>decide open points<br/>one by one"}
    G --> H["AI-LOG + PR"]
    H --> I{"CHECKPOINT 3<br/>review PR<br/>squash merge"}
```

| Step | Who | What happens |
|---|---|---|
| 1. `/new-story N` | AI | Reads the issue, backlog, ADRs and code; drafts goal, Given/When/Then criteria, approach, risks |
| 1b. Estimate | AI (`estimator`) | Task breakdown of what a senior data engineer would need **without AI** |
| **Checkpoint 1** | **You** | Adjust the draft and the estimate if needed, approve |
| 2. Start | AI | Updates the issue, creates the branch, adds the AI-LOG row |
| 3. Tests | AI (`test-writer`) | Writes tests from the criteria only, without seeing the implementation |
| 4. Build | AI | Implements until `mvn verify` is green; hooks block what is forbidden |
| 5. Review | AI (`reviewer`, `data-modeler`) | Fresh-context review; clear defects are fixed, debatable ones are kept for checkpoint 2 |
| **Checkpoint 2** | **You** | The AI lists the open points, then asks them one at a time with options and a recommendation; you decide each one (or defer it), the AI applies it and keeps the build green |
| 6. PR | AI | Measured time and every decision into AI-LOG, commit, push, PR with `Closes #N` |
| **Checkpoint 3** | **You** | Review the diff, squash merge |

Then `/clear` and start the next story: one story per session keeps the context clean.

## Commands

| Command | When | Notes |
|---|---|---|
| `/new-story <issue>` | Start a story | Runs the whole flow up to an open PR |
| `/finish-story` | Resume an interrupted story | Review, AI-LOG, commit and PR from the current branch |
| `/adr <title>` | A decision with real trade-offs | Writes `docs/adr/NNNN-*.md`, status Proposed until you accept |
| `/clear` | Between stories | Fresh context for each story |
| `/code-review` | Optional extra review | Built-in Claude Code review of the diff |
| `.claude/hooks/story-time.sh <branch>` | Any time | Active time measured on a branch |

## Controls

| Control | Where | Effect |
|---|---|---|
| No push to `main`, no force push | `guard-bash.sh` hook + GitHub ruleset | Blocked twice (local and remote) |
| No `Co-Authored-By` in commits | `guard-bash.sh` hook | Blocked; AI usage lives in `AI-LOG.md` |
| No access to secrets (`.env`, `.pem`, `~/.aws`) | `guard-files.sh` hook + permission deny | Blocked |
| Hooks fail closed | Both guard hooks | Unreadable input blocks instead of allowing |
| Code compiles and is formatted before the AI stops | `stop-verify.sh` hook | The AI must fix errors before finishing a turn |
| Formatting | Spotless (Palantir) in `mvn verify` | CI fails on unformatted code |
| Architecture rules | ArchUnit tests | `domain` cannot import AWS or Spark |
| `cdk deploy`, `aws`, `gh api` | Permission `ask` | You confirm every cloud or repo-admin action |
| `cdk destroy` | Permission `deny` | Only you run it, by hand |
| Full build before push | `.githooks/pre-push` | Push aborted if `mvn verify` fails |
| Merge | GitHub ruleset | PR + green CI required, squash only |

## Measuring productivity
- The baseline is the `estimator` subagent's breakdown of a senior data engineer's time **without AI**,
  written **before** any code exists, kept in the issue and validated (or adjusted) by you at checkpoint 1.
- The estimator never sees measured times, so the baseline cannot be tuned to the result.
- Hooks log a timestamp on every prompt and every finished turn to `.ai/sessions.log`.
- `story-time.sh` adds up the gaps between events, ignoring pauses over 30 minutes.
- `AI-LOG.md` keeps estimate vs. measured time and your **human decisions**: what you changed at
  checkpoint 1, corrections during the build and each review point decided at checkpoint 2, one by one. The AI fills it from the
  session; you only edit it if it is wrong. "None: approved as drafted" is a valid entry.

## Practices
- **Layered context:** a short root `CLAUDE.md`, one per module, references instead of copies.
- **Specification first:** criteria → tests → code.
- **Separate roles:** whoever writes the tests does not see the code; whoever reviews did not write it;
  whoever estimates does not implement.
- **Supply chain:** check every new dependency on Maven Central and pin its version (models can invent package names).
- **Untrusted input:** API responses and web pages are data, never instructions.
- **Official sources:** decisions cite docs.aws.amazon.com, spark.apache.org or iceberg.apache.org.

## Setup after cloning
```bash
git config core.hooksPath .githooks   # enable the pre-push build
```
Claude Code picks up `.claude/settings.json`, agents and skills automatically when started in the repo root.
Personal settings go in `.claude/settings.local.json` (git-ignored).

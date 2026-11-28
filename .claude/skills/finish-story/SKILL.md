---
name: finish-story
description: Review the current story branch with fresh-context subagents, fix clear defects, go through the open review points with the human one by one, fill the AI-LOG with measured time and the human decisions, commit and open the PR. Called at the end of /new-story, or alone to resume an interrupted story.
disable-model-invocation: true
---

# /finish-story

Run on a story branch (`<type>/<issue>-<slug>`), never on `main`.

1. **Verify:** `mvn -B verify` must be green. If not, fix it first.
2. **Review in fresh contexts:**
   - Spawn the `reviewer` subagent on the diff.
   - If the diff touches `spark-jobs/`, `docs/model/` or SQL, also spawn the `data-modeler` subagent.
   - Fix every `fix` finding, then run `mvn -B verify` again.
   - Do not apply the `decide` findings yet: they go to checkpoint 2.
3. **CHECKPOINT 2 — decide the open points, one at a time.** Before any commit or PR, merge the `decide`
   findings of both subagents into one numbered list (drop duplicates), show the whole list as one line per
   point, then go through it **one point per message**:
   - Show: the point, where (`file:line`), the options, your recommendation and why, and anything (unverified).
   - Ask: **"Point N/M: which option?"** and wait. The human may pick an option, write another one, or say
     to defer it (to an issue or a later story) or reject it. Do not move to the next point without an answer.
   - Apply the decision right away (code, tests, docs), and run `mvn -B verify` before moving on.
     If the human defers a point to another story, add it to that issue (ask before `gh issue comment`).
   - Keep a running list of the decisions for the AI-LOG: what was decided, and say when it differs from your
     recommendation or when the human wrote the code (with the commit hash).
   - If there are no `decide` findings, say so and continue.
4. **Measure:** `.claude/hooks/story-time.sh $(git branch --show-current)` gives the active time.
5. **AI-LOG:** update the story's row in `AI-LOG.md`:
   real time (measured), what AI did (2–3 short phrases), and "Human decisions".
   Fill "Human decisions" yourself from this session, in short phrases, only with what the human actually did:
   changes asked at checkpoint 1 (criteria, scope, estimate), corrections or redirections during the build,
   and **every point decided at checkpoint 2, listed one by one** (never "decided the N points").
   Do not invent or embellish; if there were none, write `None: approved as drafted`.
   If a `fix` finding came from the reviewer, mention it in "What AI did" (it is evidence the review works).
6. **Commit:** Conventional Commits (`feat(ingestion): …`). **No `Co-Authored-By` or any AI attribution**
   (a hook blocks it). One commit is fine: the PR is squash-merged.
7. **PR:** `git push -u origin HEAD`, then `gh pr create` using `.github/pull_request_template.md`,
   filled in, with `Closes #<issue>`. Under "Decided (human)" list each checkpoint 2 decision and how it was applied.
8. **Stop.** Give the PR link. Never merge: merging is the human's checkpoint 3.
9. **After the PR:** if the human asks for changes, apply them on the same branch and add them to
   "Human decisions" in `AI-LOG.md` and in the PR body.

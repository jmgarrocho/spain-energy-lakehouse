---
name: finish-story
description: Review the current story branch with fresh-context subagents, fix clear defects, fill the AI-LOG with measured time, commit and open the PR. Called at the end of /new-story, or alone to resume an interrupted story.
disable-model-invocation: true
---

# /finish-story

Run on a story branch (`<type>/<issue>-<slug>`), never on `main`.

1. **Verify:** `mvn -B verify` must be green. If not, fix it first.
2. **Review in fresh contexts:**
   - Spawn the `reviewer` subagent on the diff.
   - If the diff touches `spark-jobs/`, `docs/model/` or SQL, also spawn the `data-modeler` subagent.
   - Fix every `fix` finding, then run `mvn -B verify` again.
   - Keep the `decide` findings for the PR; do not apply them.
3. **Measure:** `.claude/hooks/story-time.sh $(git branch --show-current)` gives the active time.
4. **AI-LOG:** update the story's row in `AI-LOG.md`:
   real time (measured), what AI did (2–3 short phrases), and `_to fill at PR review_` in "What I corrected".
   If a `fix` finding came from the reviewer, mention it in "What AI did" (it is evidence the review works).
5. **Commit:** Conventional Commits (`feat(ingestion): …`). **No `Co-Authored-By` or any AI attribution**
   (a hook blocks it). One commit is fine: the PR is squash-merged.
6. **PR:** `git push -u origin HEAD`, then `gh pr create` using `.github/pull_request_template.md`,
   filled in, with `Closes #<issue>`.
7. **Stop.** Give the PR link and list the `decide` findings. Never merge: merging is the human's checkpoint.

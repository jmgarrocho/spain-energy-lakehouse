# ADR-003: LLM summary on Bedrock via LangChain4j, facts computed in code

- Status: Proposed (to be accepted after the first real run with #13 confirms Bedrock model access and price;
  decided in #12)
- Date: 2026-11-28

## Context
#12 publishes a short daily summary of Spain's demand written by an LLM. It must cost ~0 EUR, run in a Java 21
Lambda outside a VPC, be testable without network, and never publish a number the data does not support.

## Options
1. **Amazon Bedrock through LangChain4j** (`langchain4j-bedrock`, Converse API), Claude Haiku. IAM auth, no API key
   to store, billed per token on the same AWS bill and budget.
2. A model provider's public API through LangChain4j (e.g. Anthropic or OpenAI): same code shape, but an API key in
   Secrets Manager (0.40 USD/month per secret, https://aws.amazon.com/secrets-manager/pricing/) and a second bill.
3. Give the LLM the raw hourly rows and let it compute and describe the day.

## Decision
Option 1, and the numbers are computed in Java (`DailyFacts`): the prompt holds only the facts, the LLM only
writes prose, and the stored facts are never parsed from its text.
- Bedrock keeps everything in one account with IAM and the 1 USD budget; one Haiku call a day is far below a cent a
  month (unverified, check https://aws.amazon.com/bedrock/pricing/ before the first deploy).
- Facts in code are deterministic and unit-tested (DST days included); the LLM step is reduced to a port that a
  fake `ChatModel` replaces in tests. LLMs are unreliable at arithmetic over long tables (option 3).
- LangChain4j's `ChatModel` interface keeps the provider swappable (option 2) with a change in the handler only.
Docs: https://docs.langchain4j.dev/integrations/language-models/amazon-bedrock,
https://docs.aws.amazon.com/bedrock/latest/userguide/conversation-inference.html

## Consequences
- The model id (or EU cross-region inference profile) is an env var; model access must be enabled once in the
  account, which may ask for a use-case form for Anthropic models (unverified).
- The LLM can still write a number that is not in the facts; temperature 0 and the system prompt reduce it, they
  do not prevent it. `NumberCheck` records such numbers in `unverified_numbers` and logs a warning, without
  failing the run (decided in #12), so the rate can be measured before deciding whether to make it a hard check.
- `langchain4j-bedrock` brings its own AWS SDK version; the parent BOM overrides it, so a LangChain4j upgrade must
  be built and tested against the pinned SDK.
- The summary reads the long gold fact for one day and pivots `real`/`forecasted` in Java (`DailyFacts`), not
  through the wide Athena view that ADR-002 plans for #13; that view is for ad-hoc queries, not on this path
  (decided in #12).
- Revisit if the summary needs more than facts (e.g. weather from #4 or the forecast from #11): extend `DailyFacts`,
  not the prompt with raw data.

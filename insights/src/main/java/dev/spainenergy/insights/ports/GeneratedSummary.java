package dev.spainenergy.insights.ports;

/**
 * What the LLM returned. {@code text} may be null or blank (a model can answer with nothing); the use case
 * rejects that, so the check lives in one place for every model.
 */
public record GeneratedSummary(String text, String modelId) {}

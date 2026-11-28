package dev.spainenergy.insights.ports;

/**
 * The LLM: turns the day's facts into prose. {@code system} holds the fixed instructions and {@code user} the facts;
 * they are sent as separate messages. Failures are thrown, never returned.
 */
public interface SummaryWriter {

    GeneratedSummary write(String system, String user);
}

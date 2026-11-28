package dev.spainenergy.insights.ports;

/** Stores one summary object. Writing the same key again replaces it. */
public interface SummaryStore {

    void put(String key, byte[] json);
}

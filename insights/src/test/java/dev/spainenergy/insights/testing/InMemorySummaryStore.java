package dev.spainenergy.insights.testing;

import dev.spainenergy.insights.ports.SummaryStore;
import java.util.LinkedHashMap;
import java.util.Map;

/** Hand-written fake for the summary store; behaves like S3 (same key overwrites). */
public final class InMemorySummaryStore implements SummaryStore {

    private final Map<String, byte[]> objects = new LinkedHashMap<>();
    private int putCount;

    @Override
    public void put(String key, byte[] json) {
        putCount++;
        objects.put(key, json.clone());
    }

    public Map<String, byte[]> objects() {
        return Map.copyOf(objects);
    }

    public int putCount() {
        return putCount;
    }
}

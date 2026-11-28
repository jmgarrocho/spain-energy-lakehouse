package dev.spainenergy.ingestion.testing;

import dev.spainenergy.ingestion.ports.RawStore;
import java.util.LinkedHashMap;
import java.util.Map;

/** Hand-written fake for the bronze store; behaves like S3 (same key overwrites). */
public final class InMemoryRawStore implements RawStore {

    private final Map<String, byte[]> objects = new LinkedHashMap<>();
    private int putCount;

    @Override
    public void put(String key, byte[] body) {
        putCount++;
        objects.put(key, body.clone());
    }

    public Map<String, byte[]> objects() {
        return Map.copyOf(objects);
    }

    public int putCount() {
        return putCount;
    }
}

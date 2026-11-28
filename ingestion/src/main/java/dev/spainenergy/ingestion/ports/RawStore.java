package dev.spainenergy.ingestion.ports;

/** Stores raw bytes under a key. Writing an existing key replaces it (idempotent re-runs). */
public interface RawStore {

    void put(String key, byte[] body);
}

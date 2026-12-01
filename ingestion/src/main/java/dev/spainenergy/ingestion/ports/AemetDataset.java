package dev.spainenergy.ingestion.ports;

/** AEMET OpenData datasets ingested into bronze. Docs: https://opendata.aemet.es/dist/index.html */
public enum AemetDataset {
    /**
     * Daily climatological values of all stations (temperature, precipitation, wind, sun, pressure). Published
     * about 4 days late (AEMET OpenData FAQ v1.4, question 4.2).
     */
    DAILY_CLIMATOLOGY("valores/climatologicos/diarios/datos", "daily-climatology");

    private final String path;
    private final String slug;

    AemetDataset(String path, String slug) {
        this.path = path;
        this.slug = slug;
    }

    /** Path under {@code /opendata/api/} in the AEMET API. */
    public String path() {
        return path;
    }

    /** Name used in the bronze key. */
    public String slug() {
        return slug;
    }
}

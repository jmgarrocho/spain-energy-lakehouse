package dev.spainenergy.ingestion.testing;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

public final class Fixtures {

    /** 2026-11-28T00:30+01:00 in Madrid, still 2026-11-27 in UTC. Clock zone is UTC on purpose. */
    public static final Clock JUST_AFTER_MADRID_MIDNIGHT =
            Clock.fixed(Instant.parse("2026-11-27T23:30:00Z"), ZoneOffset.UTC);

    public static final String DEMAND_KEY_2026_11_27 =
            "bronze/ree/demand-real-time/date=2026-11-27/demand-real-time.json";

    /** Raw REE-like body with non-ASCII characters, odd spacing and no trailing newline: must survive byte-for-byte. */
    public static byte[] reeBody(String marker) {
        return ("{\"data\":{\"type\":\"Demanda\",\"attributes\":{\"title\":\"Demanda en tiempo real\"}},"
                        + "  \"included\":[{\"type\":\"Demanda programada\",\"marker\":\"" + marker + "\","
                        + "\"values\":[{\"value\":25123.4,\"datetime\":\"2026-11-27T00:00:00.000+01:00\"}]}],"
                        + "\"nota\":\"peninsula · energía\"}")
                .getBytes(StandardCharsets.UTF_8);
    }

    private Fixtures() {}
}

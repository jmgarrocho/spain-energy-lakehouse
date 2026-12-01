package dev.spainenergy.insights.adapters.out;

import dev.spainenergy.domain.Megawatts;
import dev.spainenergy.domain.SpanishDay;
import dev.spainenergy.insights.ports.DemandSeries;
import dev.spainenergy.insights.ports.HourlyDemand;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Turns the text cells of {@link GoldQuery} rows into a {@link DemandSeries}, the same way for every engine. A NULL,
 * a missing cell or an unreadable value fails with the row number, its series and hour (as far as they are readable)
 * and the column name (decided in #12); an unknown series fails the same way (decided in #42 review). Nothing is filtered out.
 */
public final class GoldRows {

    private final String engine;
    private final List<HourlyDemand> real = new ArrayList<>();
    private final List<HourlyDemand> forecasted = new ArrayList<>();
    private int rowNumber;

    /** @param engine name used in error messages, e.g. {@code Athena} */
    public GoldRows(String engine) {
        this.engine = Objects.requireNonNull(engine, "engine");
    }

    /** Adds one data row: its cells in {@link GoldQuery} column order, a null element for a SQL NULL. */
    public void add(List<String> row) {
        rowNumber++;
        Cells cells = new Cells(row, rowNumber, engine);
        HourlyDemand hour = new HourlyDemand(
                cells.instant(0, "hour_start_utc"),
                cells.megawatts(2, "avg_demand_mw"),
                cells.megawatts(3, "min_demand_mw"),
                cells.megawatts(4, "max_demand_mw"),
                cells.integer(5, "interval_count"));
        String series = cells.text(1, "series_code");
        switch (series) {
            case "real" -> real.add(hour);
            case "forecasted" -> forecasted.add(hour);
            default -> throw cells.bad("series_code", "is not 'real' or 'forecasted': '" + series + "'");
        }
    }

    public DemandSeries series(SpanishDay day) {
        return new DemandSeries(day, real, forecasted);
    }

    private record Cells(List<String> data, int rowNumber, String engine) {

        String text(int index, String column) {
            String value = raw(index);
            if (value == null) {
                throw bad(column, "is NULL or missing");
            }
            return value;
        }

        Megawatts megawatts(int index, String column) {
            String value = text(index, column);
            try {
                return Megawatts.of(Double.parseDouble(value));
            } catch (IllegalArgumentException e) {
                throw bad(column, "is not a valid megawatt value: '" + value + "'", e);
            }
        }

        int integer(int index, String column) {
            String value = text(index, column);
            try {
                return Integer.parseInt(value);
            } catch (NumberFormatException e) {
                throw bad(column, "is not an integer: '" + value + "'", e);
            }
        }

        /**
         * {@code to_iso8601} of a UTC timestamp, e.g. {@code 2025-01-15T00:00:00.000Z}: seen on Trino 483 (#42); the
         * exact format on Athena is unverified (checked before the first real run, see {@code insights/CLAUDE.md}).
         */
        Instant instant(int index, String column) {
            String value = text(index, column);
            try {
                return ZonedDateTime.parse(value, DateTimeFormatter.ISO_DATE_TIME)
                        .toInstant();
            } catch (DateTimeParseException e) {
                throw bad(column, "is not an ISO-8601 timestamp with offset: '" + value + "'", e);
            }
        }

        IllegalStateException bad(String column, String problem) {
            return bad(column, problem, null);
        }

        private IllegalStateException bad(String column, String problem, Exception cause) {
            return new IllegalStateException(
                    "Gold row " + rowNumber + " (series=" + raw(1) + ", hour=" + raw(0) + ") from " + engine + ": "
                            + column + " " + problem,
                    cause);
        }

        private String raw(int index) {
            return index < data.size() ? data.get(index) : null;
        }
    }
}

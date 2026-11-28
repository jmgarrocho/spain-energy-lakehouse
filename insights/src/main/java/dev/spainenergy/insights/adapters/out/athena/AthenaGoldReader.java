package dev.spainenergy.insights.adapters.out.athena;

import dev.spainenergy.domain.Megawatts;
import dev.spainenergy.domain.SpanishDay;
import dev.spainenergy.insights.ports.DemandSeries;
import dev.spainenergy.insights.ports.GoldDemandReader;
import dev.spainenergy.insights.ports.HourlyDemand;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import software.amazon.awssdk.services.athena.AthenaClient;
import software.amazon.awssdk.services.athena.model.Datum;
import software.amazon.awssdk.services.athena.model.GetQueryExecutionRequest;
import software.amazon.awssdk.services.athena.model.GetQueryResultsRequest;
import software.amazon.awssdk.services.athena.model.GetQueryResultsResponse;
import software.amazon.awssdk.services.athena.model.QueryExecutionState;
import software.amazon.awssdk.services.athena.model.QueryExecutionStatus;
import software.amazon.awssdk.services.athena.model.ResultConfiguration;
import software.amazon.awssdk.services.athena.model.Row;
import software.amazon.awssdk.services.athena.model.StartQueryExecutionRequest;
import software.amazon.awssdk.services.athena.model.StopQueryExecutionRequest;

/**
 * Reads a day of gold through Athena: start the query, poll until it ends, read every result page.
 * The query filters on {@code date_key}, the fact's partition column, so Athena scans one partition
 * (see {@code docs/model/gold.md}). Polling is bounded by {@code maxPolls}: past it the query is stopped and the
 * read fails with the query id (decided in #12), so a stuck query neither runs on nor ends in a bare Lambda timeout.
 */
public final class AthenaGoldReader implements GoldDemandReader {

    private static final String QUERY = """
            SELECT to_iso8601(f.hour_start_utc) AS hour_start_utc, s.series_code, f.avg_demand_mw, f.min_demand_mw, f.max_demand_mw,
                   f.interval_count
            FROM gold.fact_demand_hourly f
            JOIN gold.dim_series s ON s.series_key = f.series_key
            WHERE f.date_key = %d AND s.series_code IN ('real', 'forecasted')
            ORDER BY f.hour_start_utc, s.series_code""";

    private final AthenaClient athena;
    private final String workgroup;
    private final String outputLocation;
    private final Duration pollInterval;
    private final int maxPolls;

    /**
     * @param outputLocation {@code s3://…/} for query results, or null to use the workgroup's own location
     * @param pollInterval pause between status checks
     * @param maxPolls status checks before giving up; the longest wait is about {@code maxPolls × pollInterval}
     */
    public AthenaGoldReader(
            AthenaClient athena, String workgroup, String outputLocation, Duration pollInterval, int maxPolls) {
        this.athena = Objects.requireNonNull(athena, "athena");
        this.workgroup = Objects.requireNonNull(workgroup, "workgroup");
        this.outputLocation = outputLocation;
        this.pollInterval = Objects.requireNonNull(pollInterval, "pollInterval");
        if (maxPolls < 1) {
            throw new IllegalArgumentException("maxPolls must be at least 1, was " + maxPolls);
        }
        this.maxPolls = maxPolls;
    }

    @Override
    public DemandSeries read(SpanishDay day) {
        String queryId = start(day);
        awaitSuccess(queryId);
        List<HourlyDemand> real = new ArrayList<>();
        List<HourlyDemand> forecasted = new ArrayList<>();
        String nextToken = null;
        boolean header = true;
        int rowNumber = 0;
        do {
            GetQueryResultsResponse page = athena.getQueryResults(GetQueryResultsRequest.builder()
                    .queryExecutionId(queryId)
                    .nextToken(nextToken)
                    .build());
            for (Row row : page.resultSet().rows()) {
                if (header) {
                    header = false; // Athena returns the column names as the first row of the first page.
                    continue;
                }
                rowNumber++;
                Cells cells = new Cells(row.data(), rowNumber);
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
                    default -> throw new IllegalStateException("Unexpected series '" + series + "' from Athena");
                }
            }
            nextToken = page.nextToken();
        } while (nextToken != null);
        return new DemandSeries(day, real, forecasted);
    }

    private String start(SpanishDay day) {
        // date_key is built from a validated date (digits only), so formatting it into the SQL is safe.
        int dateKey = Integer.parseInt(day.date().format(DateTimeFormatter.BASIC_ISO_DATE));
        StartQueryExecutionRequest.Builder request = StartQueryExecutionRequest.builder()
                .queryString(QUERY.formatted(dateKey))
                .workGroup(workgroup);
        if (outputLocation != null) {
            request.resultConfiguration(
                    ResultConfiguration.builder().outputLocation(outputLocation).build());
        }
        return athena.startQueryExecution(request.build()).queryExecutionId();
    }

    private void awaitSuccess(String queryId) {
        QueryExecutionState last = null;
        for (int poll = 1; poll <= maxPolls; poll++) {
            QueryExecutionStatus status = athena.getQueryExecution(GetQueryExecutionRequest.builder()
                            .queryExecutionId(queryId)
                            .build())
                    .queryExecution()
                    .status();
            last = status.state();
            switch (last) {
                case SUCCEEDED -> {
                    return;
                }
                case FAILED, CANCELLED ->
                    throw new IllegalStateException(
                            "Athena query " + queryId + " " + status.state() + ": " + status.stateChangeReason());
                default -> {
                    if (poll < maxPolls) {
                        sleep();
                    }
                }
            }
        }
        // Stop it so a stuck query does not keep running (and scanning) after this invocation has failed.
        athena.stopQueryExecution(
                StopQueryExecutionRequest.builder().queryExecutionId(queryId).build());
        throw new IllegalStateException(
                "Athena query " + queryId + " still " + last + " after " + maxPolls + " status checks; stopped it");
    }

    private void sleep() {
        if (pollInterval.isZero()) {
            return;
        }
        try {
            Thread.sleep(pollInterval);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for Athena", e);
        }
    }

    /**
     * The cells of one data row. A NULL, a missing cell or an unreadable value fails with the row number, its series
     * and hour (as far as they are readable) and the column name (decided in #12).
     */
    private record Cells(List<Datum> data, int rowNumber) {

        String text(int index, String column) {
            String value = index < data.size() ? data.get(index).varCharValue() : null;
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

        /** {@code to_iso8601} of a UTC timestamp, e.g. {@code 2025-01-15T00:00:00.000Z} (exact format unverified). */
        Instant instant(int index, String column) {
            String value = text(index, column);
            try {
                return ZonedDateTime.parse(value, DateTimeFormatter.ISO_DATE_TIME)
                        .toInstant();
            } catch (DateTimeParseException e) {
                throw bad(column, "is not an ISO-8601 timestamp with offset: '" + value + "'", e);
            }
        }

        private IllegalStateException bad(String column, String problem) {
            return bad(column, problem, null);
        }

        private IllegalStateException bad(String column, String problem, Exception cause) {
            return new IllegalStateException(
                    "Gold row " + rowNumber + " (series=" + raw(1) + ", hour=" + raw(0) + ") from Athena: " + column
                            + " " + problem,
                    cause);
        }

        private String raw(int index) {
            return index < data.size() ? data.get(index).varCharValue() : null;
        }
    }
}

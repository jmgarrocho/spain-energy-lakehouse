package dev.spainenergy.insights.adapters.out.athena;

import dev.spainenergy.domain.SpanishDay;
import dev.spainenergy.insights.adapters.out.GoldQuery;
import dev.spainenergy.insights.adapters.out.GoldRows;
import dev.spainenergy.insights.ports.DemandSeries;
import dev.spainenergy.insights.ports.GoldDemandReader;
import java.time.Duration;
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
 * Reads a day of gold through Athena: start {@link GoldQuery} (one {@code date_key} partition), poll until it ends,
 * read every result page and parse the cells with {@link GoldRows}. Polling is bounded by {@code maxPolls}: past it the query is stopped and the
 * read fails with the query id (decided in #12), so a stuck query neither runs on nor ends in a bare Lambda timeout.
 */
public final class AthenaGoldReader implements GoldDemandReader {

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
        GoldRows rows = new GoldRows("Athena");
        String nextToken = null;
        boolean header = true;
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
                rows.add(row.data().stream().map(Datum::varCharValue).toList());
            }
            nextToken = page.nextToken();
        } while (nextToken != null);
        return rows.series(day);
    }

    private String start(SpanishDay day) {
        StartQueryExecutionRequest.Builder request = StartQueryExecutionRequest.builder()
                .queryString(GoldQuery.sql(day))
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
}

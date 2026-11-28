package dev.spainenergy.insights.adapters.out.athena;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import software.amazon.awssdk.services.athena.AthenaClient;
import software.amazon.awssdk.services.athena.model.Datum;
import software.amazon.awssdk.services.athena.model.GetQueryExecutionRequest;
import software.amazon.awssdk.services.athena.model.GetQueryExecutionResponse;
import software.amazon.awssdk.services.athena.model.GetQueryResultsRequest;
import software.amazon.awssdk.services.athena.model.GetQueryResultsResponse;
import software.amazon.awssdk.services.athena.model.QueryExecution;
import software.amazon.awssdk.services.athena.model.QueryExecutionState;
import software.amazon.awssdk.services.athena.model.QueryExecutionStatus;
import software.amazon.awssdk.services.athena.model.ResultSet;
import software.amazon.awssdk.services.athena.model.Row;
import software.amazon.awssdk.services.athena.model.StartQueryExecutionRequest;
import software.amazon.awssdk.services.athena.model.StartQueryExecutionResponse;
import software.amazon.awssdk.services.athena.model.StopQueryExecutionRequest;
import software.amazon.awssdk.services.athena.model.StopQueryExecutionResponse;

/**
 * Hand-written Athena fake. Start returns a fixed id; GetQueryExecution walks through the configured states (last one
 * repeats); GetQueryResults serves the configured pages, chained with {@code nextToken} "page-1", "page-2", ...
 * Athena puts the column header in the first row of the first page. StopQueryExecution is recorded. Any other Athena call fails.
 */
public final class FakeAthenaClient implements AthenaClient {

    public static final String QUERY_ID = "query-123";

    private final List<StartQueryExecutionRequest> starts = new ArrayList<>();
    private final List<GetQueryResultsRequest> resultRequests = new ArrayList<>();
    private final List<StopQueryExecutionRequest> stops = new ArrayList<>();
    private int statusChecks;
    private final Deque<QueryExecutionState> states = new ArrayDeque<>(List.of(QueryExecutionState.SUCCEEDED));
    private String failureReason = "";
    private List<List<Row>> pages = List.of(List.of(header()));

    public FakeAthenaClient withStates(QueryExecutionState... sequence) {
        states.clear();
        states.addAll(List.of(sequence));
        return this;
    }

    public FakeAthenaClient failingWith(QueryExecutionState state, String reason) {
        states.clear();
        states.add(state);
        failureReason = reason;
        return this;
    }

    /** Pages of data rows; the header row is added to the first page. */
    @SafeVarargs
    public final FakeAthenaClient withPages(List<Row>... dataPages) {
        List<List<Row>> all = new ArrayList<>();
        for (int i = 0; i < dataPages.length; i++) {
            List<Row> page = new ArrayList<>();
            if (i == 0) {
                page.add(header());
            }
            page.addAll(dataPages[i]);
            all.add(page);
        }
        if (all.isEmpty()) {
            all.add(List.of(header()));
        }
        pages = all;
        return this;
    }

    public static Row header() {
        return row(
                "hour_start_utc", "series_code", "avg_demand_mw", "min_demand_mw", "max_demand_mw", "interval_count");
    }

    public static Row row(String... values) {
        List<Datum> data = new ArrayList<>();
        for (String v : values) {
            data.add(Datum.builder().varCharValue(v).build());
        }
        return Row.builder().data(data).build();
    }

    @Override
    public StartQueryExecutionResponse startQueryExecution(StartQueryExecutionRequest request) {
        starts.add(request);
        return StartQueryExecutionResponse.builder().queryExecutionId(QUERY_ID).build();
    }

    @Override
    public GetQueryExecutionResponse getQueryExecution(GetQueryExecutionRequest request) {
        if (!QUERY_ID.equals(request.queryExecutionId())) {
            throw new IllegalArgumentException("Unknown query id " + request.queryExecutionId());
        }
        statusChecks++;
        QueryExecutionState state = states.size() > 1 ? states.poll() : states.peek();
        return GetQueryExecutionResponse.builder()
                .queryExecution(QueryExecution.builder()
                        .queryExecutionId(QUERY_ID)
                        .status(QueryExecutionStatus.builder()
                                .state(state)
                                .stateChangeReason(failureReason)
                                .build())
                        .build())
                .build();
    }

    @Override
    public GetQueryResultsResponse getQueryResults(GetQueryResultsRequest request) {
        resultRequests.add(request);
        if (!QUERY_ID.equals(request.queryExecutionId())) {
            throw new IllegalArgumentException("Unknown query id " + request.queryExecutionId());
        }
        int index = request.nextToken() == null
                ? 0
                : Integer.parseInt(request.nextToken().substring("page-".length()));
        GetQueryResultsResponse.Builder response = GetQueryResultsResponse.builder()
                .resultSet(ResultSet.builder().rows(pages.get(index)).build());
        if (index + 1 < pages.size()) {
            response.nextToken("page-" + (index + 1));
        }
        return response.build();
    }

    @Override
    public StopQueryExecutionResponse stopQueryExecution(StopQueryExecutionRequest request) {
        stops.add(request);
        return StopQueryExecutionResponse.builder().build();
    }

    public List<StopQueryExecutionRequest> stops() {
        return List.copyOf(stops);
    }

    public int statusChecks() {
        return statusChecks;
    }

    public List<StartQueryExecutionRequest> starts() {
        return List.copyOf(starts);
    }

    public List<GetQueryResultsRequest> resultRequests() {
        return List.copyOf(resultRequests);
    }

    @Override
    public String serviceName() {
        return "athena";
    }

    @Override
    public void close() {}
}

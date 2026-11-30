package dev.spainenergy.ingestion.adapters.in;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Entry point for the child JVM in {@link IngestionHandlerLocalStackIT}: wires the Lambda exactly as AWS does
 * ({@code new IngestionHandler()}, configuration from environment variables) and invokes it once.
 *
 * <p>Arguments: optional date (an empty string means no date), then optional {@code source} (#4).
 *
 * <p>Output protocol on stdout, one line each: {@code RESULT_SOURCE=}, {@code RESULT_DATE=}, {@code RESULT_KEY=}
 * (per key) on success;
 * {@code ERROR_PHASE=init|invoke}, {@code ERROR_CLASS=}, {@code ERROR_MESSAGE=} on failure. Exit codes: 0 ok,
 * 2 failed in the constructor, 3 failed in handleRequest.
 */
public final class HandlerProcessMain {

    public static void main(String[] args) {
        IngestionHandler handler;
        try {
            handler = new IngestionHandler();
        } catch (Throwable t) {
            report("init", t);
            System.exit(2);
            return;
        }
        Map<String, Object> event = new HashMap<>();
        if (args.length > 0 && !args[0].isEmpty()) {
            event.put("date", args[0]);
        }
        if (args.length > 1) {
            event.put("source", args[1]);
        }
        try {
            Map<String, Object> result = handler.handleRequest(event, null);
            System.out.println("RESULT_SOURCE=" + result.get("source"));
            System.out.println("RESULT_DATE=" + result.get("date"));
            Object keys = result.get("keys");
            if (keys instanceof List<?> list) {
                for (Object key : list) {
                    System.out.println("RESULT_KEY=" + key);
                }
            }
            System.out.flush();
            System.exit(0);
        } catch (Throwable t) {
            report("invoke", t);
            System.exit(3);
        }
    }

    private static void report(String phase, Throwable t) {
        System.out.println("ERROR_PHASE=" + phase);
        System.out.println("ERROR_CLASS=" + t.getClass().getName());
        System.out.println("ERROR_MESSAGE=" + String.valueOf(t.getMessage()).replace('\n', ' '));
        System.out.flush();
        t.printStackTrace();
    }

    private HandlerProcessMain() {}
}

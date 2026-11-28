package dev.spainenergy.infra;

import static dev.spainenergy.infra.InfraFixtures.ingestionFunctionId;
import static dev.spainenergy.infra.InfraFixtures.onlyLogicalId;
import static dev.spainenergy.infra.InfraFixtures.props;
import static dev.spainenergy.infra.InfraFixtures.render;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import software.amazon.awscdk.assertions.Template;

/** Criterion 4: daily schedule, DST-safe. */
class DailyScheduleTest {

    @TempDir
    static Path tempDir;

    private static Template template;
    private static Map<String, Object> schedule;
    private static Map<?, ?> target;

    @BeforeAll
    static void synth() throws IOException {
        template = Template.fromStack(InfraFixtures.synth(tempDir).lakehouse());
        schedule = props(template.findResources("AWS::Scheduler::Schedule")
                .get(onlyLogicalId(template, "AWS::Scheduler::Schedule")));
        target = (Map<?, ?>) schedule.get("Target");
    }

    @Test
    void runsEveryDayAt0600() {
        assertEquals("cron(0 6 * * ? *)", schedule.get("ScheduleExpression"));
    }

    @Test
    void usesMadridTimeZoneSoDstDaysKeep0600Local() {
        // A UTC cron would drift to 07:00/08:00 local across the 23/25-hour DST days; the time zone fixes that.
        assertEquals("Europe/Madrid", schedule.get("ScheduleExpressionTimezone"));
    }

    @Test
    void targetsTheIngestionLambda() {
        String fnId = ingestionFunctionId(template);

        assertEquals("${" + fnId + ".Arn}", render(target.get("Arn")));
    }

    @Test
    void sendsAnEmptyPayload() {
        Object input = target.get("Input");
        assertTrue(input == null || "{}".equals(input), "payload must be empty, was " + input);
    }

    @Test
    void hasABoundedRetryPolicy() {
        Map<?, ?> retry = (Map<?, ?>) target.get("RetryPolicy");
        assertNotNull(retry, "RetryPolicy must be explicit (the default retries 185 times over 24 h)");
        int attempts = ((Number) retry.get("MaximumRetryAttempts")).intValue();
        assertTrue(attempts >= 0 && attempts < 185, "retries must be bounded, was " + attempts);
    }

    @Test
    void hasADeadLetterQueue() {
        String queueId = onlyLogicalId(template, "AWS::SQS::Queue");
        Map<?, ?> dlq = (Map<?, ?>) target.get("DeadLetterConfig");

        assertNotNull(dlq, "schedule target must have a DeadLetterConfig");
        assertEquals("${" + queueId + ".Arn}", render(dlq.get("Arn")));
    }
}

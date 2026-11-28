package dev.spainenergy.infra;

import static dev.spainenergy.infra.InfraFixtures.ALERT_EMAIL;
import static dev.spainenergy.infra.InfraFixtures.ingestionFunctionId;
import static dev.spainenergy.infra.InfraFixtures.onlyLogicalId;
import static dev.spainenergy.infra.InfraFixtures.props;
import static dev.spainenergy.infra.InfraFixtures.render;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import software.amazon.awscdk.assertions.Match;
import software.amazon.awscdk.assertions.Template;

/** Criterion 5: failures reach a human. */
class FailureAlertingTest {

    @TempDir
    static Path tempDir;

    private static Template template;
    private static String queueId;

    @BeforeAll
    static void synth() throws IOException {
        template = Template.fromStack(InfraFixtures.synth(tempDir).lakehouse());
        queueId = onlyLogicalId(template, "AWS::SQS::Queue");
    }

    @Test
    void hasExactlyOneDeadLetterQueue() {
        template.resourceCountIs("AWS::SQS::Queue", 1);
    }

    @Test
    void failedAsyncLambdaInvocationsGoToTheDeadLetterQueue() {
        String fnId = ingestionFunctionId(template);
        String queueArn = "${" + queueId + ".Arn}";

        // Either the function's DeadLetterConfig or an EventInvokeConfig on-failure destination is fine.
        Object dlq =
                props(template.findResources("AWS::Lambda::Function").get(fnId)).get("DeadLetterConfig");
        boolean viaDeadLetterConfig = dlq instanceof Map<?, ?> d && queueArn.equals(render(d.get("TargetArn")));

        boolean viaOnFailureDestination = template.findResources("AWS::Lambda::EventInvokeConfig").values().stream()
                .map(InfraFixtures::props)
                .filter(p -> ("${" + fnId + "}").equals(render(p.get("FunctionName"))))
                .map(p -> (Map<?, ?>) p.get("DestinationConfig"))
                .filter(dc -> dc != null && dc.get("OnFailure") instanceof Map<?, ?>)
                .anyMatch(dc -> queueArn.equals(render(((Map<?, ?>) dc.get("OnFailure")).get("Destination"))));

        assertTrue(
                viaDeadLetterConfig || viaOnFailureDestination,
                "failed async invocations of the ingestion Lambda must go to " + queueArn);
    }

    @Test
    void undeliverableScheduleEventsGoToTheSameQueue() {
        Map<?, ?> target = (Map<?, ?>) props(template.findResources("AWS::Scheduler::Schedule")
                        .get(onlyLogicalId(template, "AWS::Scheduler::Schedule")))
                .get("Target");

        assertEquals("${" + queueId + ".Arn}", render(((Map<?, ?>) target.get("DeadLetterConfig")).get("Arn")));
    }

    @Test
    void alarmFiresOnEveryNewMessageAndNotifiesTheTopic() {
        // Messages sent, not visible: a message left in the queue must not silence later failures (decided in #5).
        String topicId = onlyLogicalId(template, "AWS::SNS::Topic");

        template.hasResourceProperties(
                "AWS::CloudWatch::Alarm",
                Match.objectLike(Map.of(
                        "Namespace",
                        "AWS/SQS",
                        "MetricName",
                        "NumberOfMessagesSent",
                        "Statistic",
                        "Sum",
                        "Dimensions",
                        Match.arrayWith(List.of(Map.of(
                                "Name", "QueueName", "Value", Map.of("Fn::GetAtt", List.of(queueId, "QueueName"))))),
                        "ComparisonOperator",
                        "GreaterThanOrEqualToThreshold",
                        "Threshold",
                        1,
                        "AlarmActions",
                        Match.arrayWith(List.of(Map.of("Ref", topicId))))));
    }

    @Test
    void topicEmailsTheAlertEmail() {
        String topicId = onlyLogicalId(template, "AWS::SNS::Topic");

        template.hasResourceProperties(
                "AWS::SNS::Subscription",
                Match.objectLike(
                        Map.of("Protocol", "email", "Endpoint", ALERT_EMAIL, "TopicArn", Map.of("Ref", topicId))));
    }
}

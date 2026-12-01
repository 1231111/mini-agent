package com.miniagent.agent.todo;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class AcceptanceFeedbackProtocolDiagnosticsTest {
    private static final String CRITERION = "结果为负数";
    private static final String SECRET = "private-provider-or-user-value";

    @Test void missingSchemaVersionIsReportedPreciselyWithoutFillingItIn() {
        String missingVersion = valid().replace("\"schemaVersion\":1,", "");
        var parsed = AcceptanceFeedback.parseWithDiagnostic(missingVersion, CRITERION);

        assertThat(parsed.errorCode()).isEqualTo("MISSING_FIELDS");
        assertThat(parsed.fields()).containsExactly("schemaVersion");
        assertThat(parsed.feedback().passed()).isFalse();
        assertThat(parsed.feedback().kind()).isEqualTo(AcceptanceFeedback.FailureKind.INVALID_RESPONSE);
        assertThat(parsed.feedback().reason()).contains("MISSING_FIELDS", "schemaVersion");
    }

    @Test void malformedUnknownAndInvalidEnumValuesNeverAppearInDiagnostics() {
        for (String response : List.of("{\"" + SECRET + "\":", valid().replace("\"verdict\":\"PASS\"",
                "\"verdict\":\"" + SECRET + "\""), valid().replace("}", ",\"" + SECRET + "\":1}"))) {
            var parsed = AcceptanceFeedback.parseWithDiagnostic(response, CRITERION);
            assertThat(parsed.feedback().passed()).isFalse();
            assertThat(parsed.toString()).doesNotContain(SECRET);
        }
        assertThat(AcceptanceFeedback.parseWithDiagnostic(valid().replace("\"verdict\":\"PASS\"",
                "\"verdict\":\"" + SECRET + "\""), CRITERION).fields()).containsExactly("verdict");
    }

    @Test void duplicateTrailingDataWrongVersionAndWrongIdentityNeverBecomeAValidVerdict() {
        for (String response : List.of(valid().replace("\"schemaVersion\":1,", "\"schemaVersion\":1,\"schemaVersion\":1,"),
                valid() + "{}", valid().replace("\"schemaVersion\":1", "\"schemaVersion\":4294967297"),
                valid().replace("\"schemaVersion\":1", "\"schemaVersion\":1.0"),
                valid().replace(AcceptanceFeedback.criterionId(CRITERION), SECRET))) {
            var parsed = AcceptanceFeedback.parseWithDiagnostic(response, CRITERION);
            assertThat(parsed.feedback().kind()).isEqualTo(AcceptanceFeedback.FailureKind.INVALID_RESPONSE);
            assertThat(parsed.feedback().reason()).doesNotContain(SECRET);
        }
        assertThat(AcceptanceFeedback.parseWithDiagnostic(valid() + "{}", CRITERION).errorCode()).isEqualTo("INVALID_JSON");
        assertThat(AcceptanceFeedback.parseWithDiagnostic(valid().replace(AcceptanceFeedback.criterionId(CRITERION), SECRET),
                CRITERION).errorCode()).isEqualTo("CRITERION_ID_MISMATCH");
    }

    @Test void conflictingPassAndMissingEvidenceCombinationIsRejectedWithFixedFields() {
        var parsed = AcceptanceFeedback.parseWithDiagnostic(valid().replace("\"kind\":\"NONE\"",
                "\"kind\":\"MISSING_EVIDENCE\""), CRITERION);
        assertThat(parsed.errorCode()).isEqualTo("CONFLICTING_VERDICT");
        assertThat(parsed.fields()).containsExactly("verdict", "kind", "missingEvidence", "nextAction");
        assertThat(parsed.feedback().passed()).isFalse();
        assertThat(AcceptanceFeedback.parseWithDiagnostic(valid(), CRITERION).errorCode()).isEqualTo("OK");
    }

    private static String valid() {
        return "{\"schemaVersion\":1,\"criterionId\":\"" + AcceptanceFeedback.criterionId(CRITERION)
                + "\",\"verdict\":\"PASS\",\"kind\":\"NONE\",\"reason\":\"证据符合条件\","
                + "\"missingEvidence\":[],\"nextAction\":\"NONE\"}";
    }
}

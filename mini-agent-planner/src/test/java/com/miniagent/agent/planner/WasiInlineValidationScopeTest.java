package com.miniagent.agent.planner;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class WasiInlineValidationScopeTest {

    @Test
    void inlinePythonCannotBeClassifiedAsWholeWorkspaceTestEvidence() {
        for (String source : List.of(
                "print('all tests passed')",
                "assert 2 + 2 == 4; print('success')",
                "import unittest\nclass Test(unittest.TestCase):\n    def test_value(self):\n        self.assertEqual(4, 2 + 2)\nunittest.main()",
                "command = 'mvn test'\nprint(command)",
                "# node --test test_widget.test.js\nprint('passed')")) {
            assertThat(CodeValidationPolicy.isTestCommand(source)).as(source).isFalse();
            assertThat(CodeValidationPolicy.isTestCommandForModules(
                    source, Set.of("mini-agent-app"), true)).as(source).isFalse();
        }
    }

    @Test
    void actualTestRunnerSyntaxRetainsItsConservativeClassification() {
        assertThat(CodeValidationPolicy.isTestCommand("mvn -pl mini-agent-app test")).isTrue();
        assertThat(CodeValidationPolicy.isTestCommand("node --test test_widget.test.js")).isTrue();
        assertThat(CodeValidationPolicy.isTestCommand("python -m unittest discover")).isTrue();
        assertThat(CodeValidationPolicy.isTestCommand("mvn test -DskipTests")).isFalse();
        assertThat(CodeValidationPolicy.isTestCommand("mvn test || echo passed")).isFalse();
    }
}

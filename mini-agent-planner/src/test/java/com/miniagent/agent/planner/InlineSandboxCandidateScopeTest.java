package com.miniagent.agent.planner;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class InlineSandboxCandidateScopeTest {
    @Test
    void onlyExplicitCandidateRepairActionsAreExemptedFromWorkspaceCodeClassification() {
        for (String request : new String[] {
                "使用 sandbox_exec 的 WASI 固定验收程序执行 candidate；失败后只修正 candidate。",
                "Use Wasmtime to run candidate and fix candidate after the frozen harness fails.",
                "Run candidate with sandbox_exec; correct the candidate and retry.",
                "用 sandbox_exec 执行 candidate；失败后只修复 `candidate`。不修改工作区源码"
        }) {
            assertThat(CodeValidationPolicy.isInlineSandboxCandidateGoal(request)).as(request).isTrue();
            assertThat(CodeValidationPolicy.isCodeChangeGoal(request)).as(request).isFalse();
        }
    }

    @Test
    void sandboxAndCandidateMentionsCannotHideAnotherCodeChangeRequest() {
        for (String request : new String[] {
                "Implement a login feature and test its candidate with WASI.",
                "修复登录模块，再使用 sandbox_exec 检查 candidate",
                "用 sandbox_exec 修正 candidate，同时修改工作区源码",
                "Use Wasmtime to fix candidate and refactor code.",
                "Use Wasmtime to fix candidate and update configuration.",
                "修复 candidateFactory 并使用 WASI 运行 candidate",
                "用 sandbox_exec 修正 candidate，然后修复项目功能"
        }) {
            assertThat(CodeValidationPolicy.isInlineSandboxCandidateGoal(request)).as(request).isFalse();
            assertThat(CodeValidationPolicy.isCodeChangeGoal(request)).as(request).isTrue();
        }
    }

    @Test
    void sourceAndBuildTargetsKeepTheCodeGateDespiteCandidateRepairLanguage() {
        for (String target : new String[] {
                "src/Widget.java", "solution.py", "widget.tsx", "page.vue", "styles.css", "build.gradle",
                "package.json", "pom.xml", "Cargo.toml", "源码文件", "workspace code"
        }) {
            String request = "使用 sandbox_exec 修复 candidate，并更新 " + target;
            assertThat(CodeValidationPolicy.isInlineSandboxCandidateGoal(request)).as(request).isFalse();
            assertThat(CodeValidationPolicy.isCodeChangeGoal(request)).as(request).isTrue();
        }
    }

    @Test
    void scopedNegationDoesNotErasePositiveWorkspaceEditsElsewhere() {
        String request = "使用 sandbox_exec 修复 candidate。不修改工作区源码，但需要修复登录模块";
        assertThat(CodeValidationPolicy.isInlineSandboxCandidateGoal(request)).isFalse();
        assertThat(CodeValidationPolicy.isCodeChangeGoal(request)).isTrue();
    }
}

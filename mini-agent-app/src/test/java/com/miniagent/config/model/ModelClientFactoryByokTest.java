package com.miniagent.config.model;

import com.miniagent.config.cloud.ModelBillingPolicy;
import com.miniagent.config.service.UserModelConfigService;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ModelClientFactoryByokTest {
    private static final Long USER = 42L;

    @Test
    void byokMultimodalUsesTheSameUserModelInsteadOfTheVisionPreset() {
        UserModelConfigService settings = mock(UserModelConfigService.class);
        EffectiveModelSettings own = new EffectiveModelSettings("default", "User model",
                "https://provider.example.test/v1", "user-model", "synthetic-user-key", 32768);
        when(settings.getEffective(USER)).thenReturn(own);
        ModelClientFactory factory = factory(settings, "byok");

        var multimodal = factory.resolveForMultimodal(USER);
        var ordinary = factory.resolve(USER);

        assertThat(multimodal.settings()).isSameAs(own);
        assertThat(multimodal.chat()).isSameAs(ordinary.chat());
        assertThat(multimodal.streaming()).isSameAs(ordinary.streaming());
        verify(settings, never()).getEffectivePreset(any());
    }

    @Test
    void byokMultimodalPropagatesMissingUserKeyRatherThanUsingVisionCredentials() {
        UserModelConfigService settings = mock(UserModelConfigService.class);
        when(settings.getEffective(USER)).thenThrow(new IllegalStateException("BYOK 请填写自己的 API Key"));
        ModelClientFactory factory = factory(settings, "byok");

        assertThatThrownBy(() -> factory.resolveForMultimodal(USER))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("自己的 API Key");
        verify(settings, never()).getEffectivePreset(any());
    }

    @Test
    void accountModeRetainsTheConfiguredVisionPreset() {
        UserModelConfigService settings = mock(UserModelConfigService.class);
        EffectiveModelSettings vision = new EffectiveModelSettings("vision", "Vision model",
                "https://vision.example.test/v1", "vision-model", "synthetic-vision-key", 16384);
        when(settings.getEffectivePreset("vision")).thenReturn(vision);
        ModelClientFactory factory = factory(settings, null);

        assertThat(factory.resolveForMultimodal(USER).settings()).isSameAs(vision);
        verify(settings, never()).getEffective(any());
    }

    private static ModelClientFactory factory(UserModelConfigService settings, String billingMode) {
        ModelClientFactory factory = new ModelClientFactory();
        ReflectionTestUtils.setField(factory, "userModelConfigService", settings);
        ReflectionTestUtils.setField(factory, "timeout", Duration.ofSeconds(5));
        ReflectionTestUtils.setField(factory, "visionPreset", "vision");
        if (billingMode != null)
            ReflectionTestUtils.setField(factory, "billingPolicy", new ModelBillingPolicy(billingMode));
        return factory;
    }
}

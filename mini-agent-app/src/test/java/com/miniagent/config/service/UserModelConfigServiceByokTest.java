package com.miniagent.config.service;

import com.miniagent.config.cloud.ModelBillingPolicy;
import com.miniagent.config.entity.UserModelConfig;
import com.miniagent.config.model.AgentModelsProperties;
import com.miniagent.config.repository.UserModelConfigRepository;
import com.miniagent.config.security.SecretCryptoService;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class UserModelConfigServiceByokTest {
    private static final Long USER = 42L;
    private static final String GLOBAL_ENDPOINT = "https://platform.example.test/v1";
    private static final String OWN_ENDPOINT = "https://provider.example.test/v1";

    @Test
    void byokRejectsGlobalAndPresetKeysWithoutAUserCredential() {
        Fixture fixture = new Fixture("byok");

        assertThatThrownBy(() -> fixture.service.getEffective(USER))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("自己的 API Key");
        UserModelConfig saved = fixture.ownedRow();
        saved.setCustomApiKey(" ");
        saved.setCustomBaseUrl(null);
        fixture.row.set(saved);
        fixture.preset.setApiKey("synthetic-preset-key");

        assertThatThrownBy(() -> fixture.service.getEffective(USER))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("BYOK");
        verify(fixture.crypto, never()).decrypt(anyString());
    }

    @Test
    void byokUsesOnlyTheDecryptedUserCredentialAndItsBoundEndpoint() {
        Fixture fixture = new Fixture("byok");
        fixture.row.set(fixture.ownedRow());

        var settings = fixture.service.getEffective(USER);

        assertThat(settings.apiKey()).isEqualTo("synthetic-user-key");
        assertThat(settings.baseUrl()).isEqualTo(OWN_ENDPOINT);
        assertThat(settings.modelName()).isEqualTo("user-model");
        verify(fixture.crypto).decrypt("encrypted(synthetic-user-key)");
    }

    @Test
    void byokStillRejectsAUserCredentialBoundToAnotherEndpoint() {
        Fixture fixture = new Fixture("byok");
        UserModelConfig saved = fixture.ownedRow();
        saved.setCustomApiKeyBaseUrl(GLOBAL_ENDPOINT);
        fixture.row.set(saved);

        assertThatThrownBy(() -> fixture.service.getEffective(USER))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("未绑定当前端点");
        verify(fixture.crypto, never()).decrypt(anyString());
    }

    @Test
    void unreadableUserCredentialNeverFallsBackToGlobalKey() {
        Fixture fixture = new Fixture("byok");
        fixture.row.set(fixture.ownedRow());
        when(fixture.crypto.decrypt("encrypted(synthetic-user-key)"))
                .thenThrow(new IllegalStateException("synthetic decrypt failure"));

        assertThatThrownBy(() -> fixture.service.getEffective(USER))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("已保存的模型密钥无法解密");
    }

    @Test
    @SuppressWarnings("unchecked")
    void missingByokKeyLeavesARepairableInvalidSettingsView() {
        Fixture fixture = new Fixture("byok");

        Map<String, Object> view = fixture.service.getView(USER);
        Map<String, Object> current = (Map<String, Object>) view.get("current");

        assertThat(view.get("success")).isEqualTo(true);
        assertThat(current).containsEntry("configurationValid", false)
                .containsEntry("hasApiKey", false).containsEntry("apiKeySource", "none")
                .containsEntry("baseUrl", "").containsEntry("modelName", "");
        assertThat((String) current.get("configurationError")).contains("自己的 API Key");
    }

    @Test
    void byokSaveRejectsMissingOrClearedUserKeyBeforeMutatingTheRow() {
        Fixture fixture = new Fixture("byok");

        assertThat(fixture.service.save(USER, "default", null, null, null))
                .containsEntry("success", false).containsEntry("errorCode", "API_KEY_REQUIRED");
        UserModelConfig saved = fixture.ownedRow();
        fixture.row.set(saved);
        Map<String, Object> cleared = fixture.service.save(USER, "default", null, null, "__CLEAR__");

        assertThat(cleared).containsEntry("success", false).containsEntry("errorCode", "API_KEY_REQUIRED");
        assertThat((String) cleared.get("message")).contains("自己的 API Key");
        assertThat(saved.getCustomBaseUrl()).isEqualTo(OWN_ENDPOINT);
        assertThat(saved.getCustomApiKey()).isEqualTo("encrypted(synthetic-user-key)");
        assertThat(saved.getCustomApiKeyBaseUrl()).isEqualTo(OWN_ENDPOINT);
        verify(fixture.repository, never()).save(any(UserModelConfig.class));
    }

    @Test
    void byokSaveEncryptsAndBindsTheUserKeyBeforeItBecomesEffective() {
        Fixture fixture = new Fixture("byok");

        Map<String, Object> saved = fixture.service.save(USER, "default", OWN_ENDPOINT,
                "user-model", " synthetic-new-user-key ");

        assertThat(saved).containsEntry("success", true);
        assertThat(fixture.row.get().getCustomApiKey()).isEqualTo("encrypted(synthetic-new-user-key)");
        assertThat(fixture.row.get().getCustomApiKeyBaseUrl()).isEqualTo(OWN_ENDPOINT);
        assertThat(fixture.service.getEffective(USER).apiKey()).isEqualTo("synthetic-new-user-key");
        verify(fixture.crypto).encrypt("synthetic-new-user-key");
    }

    @Test
    void accountModeRetainsGlobalAndPresetCredentialFallbacks() {
        Fixture fixture = new Fixture(null);

        assertThat(fixture.service.getEffective(USER).apiKey()).isEqualTo("synthetic-global-key");
        fixture.preset.setApiKey("synthetic-preset-key");
        assertThat(fixture.service.getEffective(USER).apiKey()).isEqualTo("synthetic-preset-key");
        assertThat(fixture.service.save(USER, "default", null, null, null)).containsEntry("success", true);
        assertThat(fixture.row.get().getCustomApiKey()).isNull();
    }

    private static final class Fixture {
        final UserModelConfigService service = new UserModelConfigService();
        final UserModelConfigRepository repository = mock(UserModelConfigRepository.class);
        final SecretCryptoService crypto = mock(SecretCryptoService.class);
        final AgentModelsProperties.Preset preset = new AgentModelsProperties.Preset();
        final AtomicReference<UserModelConfig> row = new AtomicReference<>();

        Fixture(String billingMode) {
            AgentModelsProperties properties = new AgentModelsProperties();
            preset.setId("default");
            preset.setLabel("Synthetic default");
            properties.setPresets(List.of(preset));
            ReflectionTestUtils.setField(service, "repository", repository);
            ReflectionTestUtils.setField(service, "modelsProperties", properties);
            ReflectionTestUtils.setField(service, "crypto", crypto);
            ReflectionTestUtils.setField(service, "globalApiKey", "synthetic-global-key");
            ReflectionTestUtils.setField(service, "globalBaseUrl", GLOBAL_ENDPOINT);
            ReflectionTestUtils.setField(service, "globalModelName", "global-model");
            ReflectionTestUtils.setField(service, "customBaseUrlEnabled", true);
            if (billingMode != null)
                ReflectionTestUtils.setField(service, "billingPolicy", new ModelBillingPolicy(billingMode));
            when(repository.findByUserId(USER)).thenAnswer(ignored -> Optional.ofNullable(row.get()));
            when(repository.save(any(UserModelConfig.class))).thenAnswer(invocation -> {
                UserModelConfig saved = invocation.getArgument(0);
                row.set(saved);
                return saved;
            });
            when(crypto.encrypt(anyString())).thenAnswer(invocation -> "encrypted(" + invocation.getArgument(0) + ")");
            when(crypto.decrypt(anyString())).thenAnswer(invocation -> {
                String value = invocation.getArgument(0);
                return value.substring("encrypted(".length(), value.length() - 1);
            });
        }

        UserModelConfig ownedRow() {
            UserModelConfig saved = new UserModelConfig();
            saved.setUserId(USER);
            saved.setPresetId("default");
            saved.setCustomBaseUrl(OWN_ENDPOINT);
            saved.setCustomModelName("user-model");
            saved.setCustomApiKey("encrypted(synthetic-user-key)");
            saved.setCustomApiKeyBaseUrl(OWN_ENDPOINT);
            return saved;
        }
    }
}

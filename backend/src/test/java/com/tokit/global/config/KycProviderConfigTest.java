package com.tokit.global.config;

import com.tokit.domain.kyc.provider.StubKycVerificationProvider;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class KycProviderConfigTest {

    private final KycProviderConfig config = new KycProviderConfig();

    @Test
    @DisplayName("스텁이 허용되지 않은 환경에서 실제 제공자가 없으면 기동을 막는다.")
    void rejectsStubWhenNotAllowed() {
        assertThatThrownBy(() -> config.stubKycVerificationProvider(false))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("KYC_ALLOW_STUB");
    }

    @Test
    @DisplayName("로컬·시연 환경에서는 스텁을 등록한다.")
    void registersStubWhenAllowed() {
        assertThat(config.stubKycVerificationProvider(true)).isInstanceOf(StubKycVerificationProvider.class);
    }
}

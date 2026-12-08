package com.tokit.global.config;

import com.tokit.TokitApplication;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.mock.env.MockEnvironment;

import java.io.IOException;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SecretsGuardTest {

    private static final String STRONG_JWT_SECRET = "c2VjcmV0LWZvci10ZXN0LW9ubHktNjQtYnl0ZXMtbG9uZy0wMTIzNDU2Nzg5YWJj";
    private static final String UNKNOWN_PRIVATE_KEY =
            "0x1111111111111111111111111111111111111111111111111111111111111111";

    private static MockEnvironment strongProdEnvironment() {
        MockEnvironment env = new MockEnvironment()
                .withProperty("tokit.jwt.secret", STRONG_JWT_SECRET)
                .withProperty("tokit.blockchain.private-key", UNKNOWN_PRIVATE_KEY)
                .withProperty("spring.datasource.password", "db-strong-password")
                .withProperty("spring.flyway.password", "db-strong-password")
                .withProperty("spring.rabbitmq.password", "mq-strong-password");
        env.setActiveProfiles(SecretsGuard.PRODUCTION_PROFILE);
        return env;
    }

    @Test
    @DisplayName("운영 프로필에서 모든 비밀값이 주입되어 있으면 기동을 막지 않는다.")
    void passesWithInjectedSecrets() {
        assertThatCode(() -> SecretsGuard.check(strongProdEnvironment())).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("운영 프로필에서 로컬 기본 JWT 시크릿을 쓰면 기동을 거부한다.")
    void rejectsLocalJwtSecret() {
        MockEnvironment env = strongProdEnvironment()
                .withProperty("tokit.jwt.secret", SecretsGuard.LOCAL_JWT_SECRET);

        assertThatThrownBy(() -> SecretsGuard.check(env))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("JWT_SECRET이 저장소에 공개된 로컬 기본값");
    }

    @Test
    @DisplayName("운영 프로필에서 256비트보다 짧은 JWT 시크릿은 거부한다.")
    void rejectsShortJwtSecret() {
        MockEnvironment env = strongProdEnvironment().withProperty("tokit.jwt.secret", "short-secret");

        assertThatThrownBy(() -> SecretsGuard.check(env))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("256비트");
    }

    @Test
    @DisplayName("운영 프로필에서 공개된 Hardhat 계정 키는 0x 접두어나 대소문자와 상관없이 거부한다.")
    void rejectsPublicHardhatKey() {
        MockEnvironment env = strongProdEnvironment().withProperty("tokit.blockchain.private-key",
                "0x59C6995E998F97A5A0044966F0945389DC9E86DAE88C7A8412F4603B6B78690D");

        assertThatThrownBy(() -> SecretsGuard.check(env))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Hardhat 기본 계정");
    }

    @Test
    @DisplayName("운영 프로필에서 로컬 기본 DB·RabbitMQ 비밀번호를 거부한다.")
    void rejectsLocalServicePasswords() {
        MockEnvironment env = strongProdEnvironment()
                .withProperty("spring.datasource.password", SecretsGuard.LOCAL_SERVICE_PASSWORD)
                .withProperty("spring.rabbitmq.password", SecretsGuard.LOCAL_SERVICE_PASSWORD);

        assertThat(SecretsGuard.findViolations(env))
                .anyMatch(v -> v.contains("spring.datasource.password"))
                .anyMatch(v -> v.contains("spring.rabbitmq.password"))
                .noneMatch(v -> v.contains("spring.flyway.password"));
    }

    @Test
    @DisplayName("운영 프로필이 아니면 기본값이어도 기동을 막지 않는다(로컬 개발·테스트).")
    void onlyWarnsOutsideProduction() {
        MockEnvironment env = new MockEnvironment()
                .withProperty("tokit.jwt.secret", SecretsGuard.LOCAL_JWT_SECRET);

        assertThat(SecretsGuard.findViolations(env)).isNotEmpty();
        assertThatCode(() -> SecretsGuard.check(env)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("application-prod.yml은 비밀값의 기본값을 모두 지운다. 환경 변수가 없으면 다섯 항목 모두 미설정이다.")
    void prodProfileClearsEveryDefault() throws IOException {
        StandardEnvironment env = new StandardEnvironment();
        MutablePropertySources sources = env.getPropertySources();
        // 실행 환경의 환경 변수·시스템 속성에 영향받지 않도록 설정 파일만 남긴다.
        sources.remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        sources.remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        YamlPropertySourceLoader loader = new YamlPropertySourceLoader();
        for (PropertySource<?> source : loader.load("prod", new ClassPathResource("application-prod.yml"))) {
            sources.addLast(source);
        }
        for (PropertySource<?> source : loader.load("default", new ClassPathResource("application.yml"))) {
            sources.addLast(source);
        }

        List<String> violations = SecretsGuard.findViolations(env);

        assertThat(violations).hasSize(5).allMatch(v -> v.contains("설정되지 않았습니다"));
    }

    @Test
    @DisplayName("prod 프로필로 앱을 띄우면 DB 연결 전에 위반 항목을 모두 담은 메시지로 기동이 실패한다.")
    void applicationFailsFastWithProdProfile() {
        SpringApplicationBuilder builder = new SpringApplicationBuilder(TokitApplication.class)
                .profiles(SecretsGuard.PRODUCTION_PROFILE)
                .web(WebApplicationType.NONE);
        // 실행 환경에 같은 이름의 환경 변수가 있어도 결과가 같도록, 환경 변수보다 우선하는
        // 명령행 인자로 비밀값을 비운다.
        String[] args = {"--JWT_SECRET=", "--BLOCKCHAIN_PRIVATE_KEY=", "--DB_PASSWORD=", "--RABBITMQ_PASSWORD="};

        assertThatThrownBy(() -> builder.run(args))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("JWT_SECRET")
                .hasMessageContaining("BLOCKCHAIN_PRIVATE_KEY")
                .hasMessageContaining("DB_PASSWORD")
                .hasMessageContaining("RABBITMQ_PASSWORD");
    }
}

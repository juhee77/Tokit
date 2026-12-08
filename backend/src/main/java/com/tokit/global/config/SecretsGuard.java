package com.tokit.global.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.context.EnvironmentAware;
import org.springframework.core.PriorityOrdered;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 운영 프로필(prod)이 로컬 기본 비밀값이나 공개된 키로 기동되는 것을 막는다 (#44).
 *
 * <p>application.yml은 로컬 개발 편의를 위해 비밀값마다 기본값을 둔다. 그대로 배포되면
 * JWT 서명 키가 저장소에 공개된 문자열이 되어 누구나 관리자 토큰을 위조할 수 있고,
 * 온체인 트랜잭션은 Hardhat 기본 계정의 공개된 개인키로 서명된다.
 * 환경 변수를 빠뜨려도 앱이 정상 기동하므로 배포 시점에는 알아챌 방법이 없다.
 *
 * <p>BeanFactoryPostProcessor로 두어 어떤 빈보다 먼저 실행한다. 비밀값을 읽는 빈
 * (JwtTokenProvider, ContractService)이 만들어지기 전에 원인을 모두 모아 한 번에 알린다.
 * 운영 프로필이 아니면 기동을 막지 않고 경고만 남긴다.
 */
@Slf4j
@Component
public class SecretsGuard implements BeanFactoryPostProcessor, EnvironmentAware, PriorityOrdered {

    static final String PRODUCTION_PROFILE = "prod";

    /** HS256 서명 키의 최소 길이(256비트). 이보다 짧으면 jjwt도 키 생성을 거부한다. */
    static final int MIN_JWT_SECRET_BYTES = 32;

    /** application.yml에 들어 있는 로컬 개발용 JWT 시크릿. */
    static final String LOCAL_JWT_SECRET =
            "tokit-local-development-secret-key-do-not-use-in-production-0123456789";

    /** application.yml과 docker-compose.yml의 로컬 DB·RabbitMQ 비밀번호. */
    static final String LOCAL_SERVICE_PASSWORD = "tokit";

    /**
     * Hardhat 기본 니모닉에서 파생되는 계정의 개인키(0x 제외, 소문자). 공개 문서에 실려 있어
     * 이 키로 서명된 계정의 자산은 누구나 가져갈 수 있다. 0번은 application.yml의 기본값이다.
     */
    static final Set<String> PUBLIC_DEV_PRIVATE_KEYS = Set.of(
            "ac0974bec39a17e36ba4a6b4d238ff944bacb478cbed5efcae784d7bf4f2ff80",
            "59c6995e998f97a5a0044966f0945389dc9e86dae88c7a8412f4603b6b78690d",
            "5de4111afa1a4b94908f83103eb1f1706367c2e68ca870fc3fb9a804cdab365a");

    private Environment environment;

    @Override
    public void setEnvironment(Environment environment) {
        this.environment = environment;
    }

    @Override
    public int getOrder() {
        return HIGHEST_PRECEDENCE;
    }

    @Override
    public void postProcessBeanFactory(ConfigurableListableBeanFactory beanFactory) {
        check(environment);
    }

    /** 운영 프로필이면 위반 시 예외를 던지고, 아니면 경고만 남긴다. */
    static void check(Environment env) {
        List<String> violations = findViolations(env);
        if (violations.isEmpty()) {
            return;
        }
        if (env.acceptsProfiles(Profiles.of(PRODUCTION_PROFILE))) {
            throw new IllegalStateException(
                    "운영 프로필(prod)에서 사용할 수 없는 비밀값 설정이 있어 기동을 중단합니다.\n - "
                            + String.join("\n - ", violations));
        }
        log.warn("로컬 기본 비밀값으로 기동합니다. 운영 프로필(prod)에서는 다음 항목 때문에 기동이 거부됩니다: {}",
                violations);
    }

    static List<String> findViolations(Environment env) {
        List<String> violations = new ArrayList<>();

        String jwtSecret = read(env, "tokit.jwt.secret");
        if (isBlank(jwtSecret)) {
            violations.add("JWT_SECRET(tokit.jwt.secret)이 설정되지 않았습니다.");
        } else if (LOCAL_JWT_SECRET.equals(jwtSecret)) {
            violations.add("JWT_SECRET이 저장소에 공개된 로컬 기본값입니다.");
        } else if (jwtSecret.getBytes(StandardCharsets.UTF_8).length < MIN_JWT_SECRET_BYTES) {
            violations.add("JWT_SECRET이 " + MIN_JWT_SECRET_BYTES + "바이트(256비트)보다 짧습니다.");
        }

        String privateKey = read(env, "tokit.blockchain.private-key");
        if (isBlank(privateKey)) {
            violations.add("BLOCKCHAIN_PRIVATE_KEY(tokit.blockchain.private-key)가 설정되지 않았습니다.");
        } else if (PUBLIC_DEV_PRIVATE_KEYS.contains(normalizeKey(privateKey))) {
            violations.add("BLOCKCHAIN_PRIVATE_KEY가 공개된 Hardhat 기본 계정의 개인키입니다.");
        }

        checkPassword(env, "spring.datasource.password", "DB_PASSWORD", violations);
        checkPassword(env, "spring.flyway.password", "DB_PASSWORD", violations);
        checkPassword(env, "spring.rabbitmq.password", "RABBITMQ_PASSWORD", violations);

        return violations;
    }

    private static void checkPassword(Environment env, String property, String envName, List<String> violations) {
        String value = read(env, property);
        if (isBlank(value)) {
            violations.add(envName + "(" + property + ")가 설정되지 않았습니다.");
        } else if (LOCAL_SERVICE_PASSWORD.equals(value)) {
            violations.add(envName + "(" + property + ")가 로컬 기본값입니다.");
        }
    }

    /** 기본값이 없는 placeholder가 풀리지 않으면 미설정으로 본다. */
    private static String read(Environment env, String property) {
        try {
            return env.getProperty(property);
        } catch (IllegalArgumentException unresolved) {
            return null;
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static String normalizeKey(String key) {
        String trimmed = key.trim().toLowerCase(Locale.ROOT);
        return trimmed.startsWith("0x") ? trimmed.substring(2) : trimmed;
    }
}

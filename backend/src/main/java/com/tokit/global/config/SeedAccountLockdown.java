package com.tokit.global.config;

import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.DependsOn;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 운영 프로필에서 공개된 비밀번호를 쓰는 시드 계정을 잠근다.
 *
 * <p>V4·V13·V14 마이그레이션은 프로필과 무관하게 실행되어, 새 운영 DB에도 비밀번호가 저장소에
 * 공개된 관리자 계정({@code test-investor@tokit.com})을 만든다. 이미 배포된 마이그레이션은
 * 체크섬 때문에 고칠 수 없으므로, 기동할 때 해당 해시를 쓰는 계정의 로그인과 관리자 권한을 없앤다.
 *
 * <p>빈 초기화 단계에서 실행한다. 웹 서버는 모든 빈이 만들어진 뒤에 요청을 받으므로, 잠기지 않은
 * 상태로 로그인할 수 있는 틈이 없다.
 */
@Component
@Profile(SecretsGuard.PRODUCTION_PROFILE)
@DependsOn("flyway")
@RequiredArgsConstructor
@Slf4j
public class SeedAccountLockdown {

    /** V13이 모든 기존 계정에 넣은 공용 개발 비밀번호의 BCrypt 해시. */
    static final String PUBLIC_SEED_PASSWORD_HASH =
            "$2a$10$jmR7aODrJzBiQ29S/RQMzuNC8JGAahq046HTQZjBrA06XYfeaF8yu";

    /** BCrypt 형식이 아니어서 어떤 입력과도 일치하지 않는다. */
    static final String LOGIN_DISABLED = "{noop}LOGIN_DISABLED";

    private final JdbcTemplate jdbcTemplate;

    @PostConstruct
    void lock() {
        int locked = jdbcTemplate.update(
                "UPDATE users SET password = ?, role = 'USER' WHERE password = ?",
                LOGIN_DISABLED, PUBLIC_SEED_PASSWORD_HASH);
        if (locked > 0) {
            log.warn("공개된 시드 비밀번호를 쓰던 계정 {}개의 로그인과 관리자 권한을 해제했습니다.", locked);
        }
    }
}

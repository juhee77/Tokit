package com.tokit.global.config;

import com.tokit.domain.user.entity.Role;
import com.tokit.domain.user.entity.User;
import com.tokit.domain.user.repository.UserRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@Transactional
class SeedAccountLockdownTest {

    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private UserRepository userRepository;
    @Autowired private PasswordEncoder passwordEncoder;

    @Test
    @DisplayName("공개된 시드 비밀번호를 쓰는 관리자 계정만 잠그고, 다른 계정은 건드리지 않는다.")
    void locksOnlyAccountsWithPublicPassword() {
        // 상수가 실제로 공개된 비밀번호의 해시인지부터 확인한다.
        assertThat(passwordEncoder.matches("tokit1234", SeedAccountLockdown.PUBLIC_SEED_PASSWORD_HASH)).isTrue();
        String ownHash = passwordEncoder.encode("a-private-password");
        Long seeded = saveAdmin(SeedAccountLockdown.PUBLIC_SEED_PASSWORD_HASH);
        Long real = saveAdmin(ownHash);

        new SeedAccountLockdown(jdbcTemplate).lock();

        assertThat(column(seeded, "role")).isEqualTo("USER");
        assertThat(passwordEncoder.matches("tokit1234", column(seeded, "password"))).isFalse();
        assertThat(column(real, "role")).isEqualTo("ADMIN");
        assertThat(column(real, "password")).isEqualTo(ownHash);
    }

    private Long saveAdmin(String passwordHash) {
        String uid = UUID.randomUUID().toString();
        return userRepository.saveAndFlush(User.builder()
                .name("lockdown").email(uid + "@test.com").password(passwordHash)
                .walletAddress("0x" + uid).kycStatus(true).role(Role.ADMIN).build()).getId();
    }

    private String column(Long id, String column) {
        return jdbcTemplate.queryForObject("SELECT " + column + " FROM users WHERE id = ?", String.class, id);
    }
}

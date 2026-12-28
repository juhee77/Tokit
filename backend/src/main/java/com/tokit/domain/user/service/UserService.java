package com.tokit.domain.user.service;

import java.math.BigDecimal;
import org.springframework.beans.factory.annotation.Value;
import com.tokit.domain.wallet.service.WalletService;
import com.tokit.domain.user.entity.User;
import com.tokit.domain.user.repository.UserRepository;
import com.tokit.domain.asset.repository.AssetRepository;
import com.tokit.domain.wallet.entity.Wallet;
import com.tokit.domain.wallet.repository.WalletRepository;
import com.tokit.global.exception.BusinessException;
import com.tokit.global.exception.ErrorCode;
import com.tokit.infra.blockchain.ContractService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.List;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class UserService {

    /** 가입 시 지급하는 시연용 예치금. */
    private static final BigDecimal DEMO_KRW_GRANT = BigDecimal.valueOf(10_000_000);

    private final UserRepository userRepository;
    private final ContractService contractService;
    private final WalletRepository walletRepository;
    private final AssetRepository assetRepository;
    private final PasswordEncoder passwordEncoder;
    private final WalletService walletService;

    @Value("${tokit.demo.signup-grant-enabled:true}")
    private boolean demoGrantEnabled = true;

    @Transactional
    public User signUp(String email, String name, String rawPassword, String walletAddress) {
        if (userRepository.findByEmail(email).isPresent()) {
            throw new BusinessException(ErrorCode.EMAIL_DUPLICATION);
        }
        return createUserWithSeededWallets(email, name, rawPassword, walletAddress);
    }

    private User createUserWithSeededWallets(String email, String name, String rawPassword, String walletAddress) {
        User newUser = userRepository.save(User.builder()
                .email(email)
                .name(name)
                .password(passwordEncoder.encode(rawPassword))
                .walletAddress(walletAddress)
                .build());

        // 시연용 예치금과 토큰은 근거 없이 만들어지는 자산이므로 운영 프로필에서는 지급하지 않는다.
        walletService.openKrwWalletWithDemoGrant(newUser, demoGrantEnabled ? DEMO_KRW_GRANT : BigDecimal.ZERO);
        if (!demoGrantEnabled) {
            return newUser;
        }

        // 대표 토큰증권 보유 지갑 개설 및 초기 보유량 시딩
        List<String> defaultSymbols = List.of("HDYT", "GNPM", "BSND", "JJIS");
        for (String symbol : defaultSymbols) {
            assetRepository.findBySymbol(symbol).ifPresent(asset -> {
                walletRepository.save(Wallet.builder()
                        .user(newUser)
                        .asset(asset)
                        .balance(BigDecimal.valueOf(1000.0))
                        .lockedBalance(BigDecimal.ZERO)
                        .build());
            });
        }

        return newUser;
    }

    public User getUserById(Long id) {
        return userRepository.findById(id)
                .orElseThrow(() -> new BusinessException(ErrorCode.MEMBER_NOT_FOUND));
    }

    @Transactional
    public User updateKycStatus(Long id, boolean kycStatus) {
        User user = getUserById(id);
        user.updateKycStatus(kycStatus);
        
        // 온체인 화이트리스트 동기화
        if (kycStatus) {
            contractService.addToWhitelist(user.getWalletAddress());
        } else {
            contractService.removeFromWhitelist(user.getWalletAddress());
        }
        
        return user;
    }

    public List<User> getAllUsers() {
        return userRepository.findAll();
    }
}

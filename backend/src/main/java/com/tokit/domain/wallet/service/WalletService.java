package com.tokit.domain.wallet.service;

import java.time.LocalDate;
import org.springframework.beans.factory.annotation.Value;
import com.tokit.global.exception.ErrorCode;
import com.tokit.global.exception.BusinessException;
import com.tokit.domain.wallet.repository.KrwTransferRepository;
import com.tokit.domain.wallet.entity.KrwTransfer;
import com.tokit.domain.user.entity.User;
import com.tokit.domain.user.repository.UserRepository;
import com.tokit.domain.wallet.dto.WalletResponse;
import com.tokit.domain.wallet.entity.Wallet;
import com.tokit.domain.wallet.repository.WalletRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;

import com.tokit.domain.wallet.dto.WalletSummaryResponse;
import java.util.List;

@Service
@RequiredArgsConstructor
public class WalletService {

    private final WalletRepository walletRepository;
    private final UserRepository userRepository;
    private final KrwTransferRepository krwTransferRepository;

    @Value("${tokit.wallet.mock-deposit-enabled:true}")
    private boolean mockDepositEnabled = true;

    @Value("${tokit.wallet.deposit-limit-per-transaction:10000000}")
    private BigDecimal depositLimitPerTransaction = BigDecimal.valueOf(10_000_000);

    @Value("${tokit.wallet.deposit-limit-per-day:50000000}")
    private BigDecimal depositLimitPerDay = BigDecimal.valueOf(50_000_000);

    @Transactional(readOnly = true)
    public WalletSummaryResponse getWalletSummary(Long userId) {
        userRepository.findById(userId)
                .orElseThrow(() -> new IllegalArgumentException("존재하지 않는 유저입니다."));

        List<Wallet> wallets = walletRepository.findAllByUserId(userId);

        BigDecimal krwBalance = BigDecimal.ZERO;
        BigDecimal krwLockedBalance = BigDecimal.ZERO;
        BigDecimal totalAssetValuation = BigDecimal.ZERO;
        int assetCount = 0;

        for (Wallet wallet : wallets) {
            if (wallet.getAsset() == null) {
                krwBalance = wallet.getBalance();
                krwLockedBalance = wallet.getLockedBalance();
            } else {
                assetCount++;
                BigDecimal totalQty = wallet.getBalance().add(wallet.getLockedBalance());
                BigDecimal issuePrice = wallet.getAsset().getIssuePrice() != null
                        ? wallet.getAsset().getIssuePrice()
                        : BigDecimal.ZERO;
                totalAssetValuation = totalAssetValuation.add(totalQty.multiply(issuePrice));
            }
        }

        BigDecimal totalPortfolioValue = krwBalance.add(krwLockedBalance).add(totalAssetValuation);
        List<WalletResponse> walletResponses = wallets.stream().map(WalletResponse::from).toList();

        return new WalletSummaryResponse(
                userId,
                krwBalance,
                krwLockedBalance,
                totalPortfolioValue,
                assetCount,
                walletResponses
        );
    }

    /**
     * 모의 충전. 실제 입금을 확인하지 않고 잔액을 늘리므로 시연 환경에서만 켠다.
     *
     * @param idempotencyKey Redis 키가 만료된 뒤 같은 요청이 다시 와도 두 번 충전하지 않도록 원장에 남긴다.
     */
    @Transactional
    public WalletResponse depositKrw(Long userId, BigDecimal amount, String idempotencyKey) {
        if (!mockDepositEnabled) {
            throw new BusinessException("모의 충전을 사용할 수 없는 환경입니다.", ErrorCode.HANDLE_ACCESS_DENIED);
        }
        if (amount.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("충전 금액은 0보다 커야 합니다.");
        }
        if (amount.compareTo(depositLimitPerTransaction) > 0) {
            throw new BusinessException("1회 충전 한도(" + depositLimitPerTransaction.toPlainString() + "원)를 초과했습니다.",
                    ErrorCode.INVALID_INPUT_VALUE);
        }

        // 지갑 락을 먼저 잡아야 같은 사용자의 동시 충전이 한도를 함께 통과하지 못한다.
        Wallet wallet = getOrCreateKrwWalletWithLock(userId);
        if (alreadyApplied(userId, KrwTransfer.Direction.DEPOSIT, amount, idempotencyKey)) {
            return WalletResponse.from(wallet);
        }
        BigDecimal depositedToday = krwTransferRepository.sumUserDepositsSince(userId, LocalDate.now().atStartOfDay());
        if (depositedToday.add(amount).compareTo(depositLimitPerDay) > 0) {
            throw new BusinessException("1일 충전 한도(" + depositLimitPerDay.toPlainString() + "원)를 초과했습니다.",
                    ErrorCode.INVALID_INPUT_VALUE);
        }

        record(userId, KrwTransfer.Direction.DEPOSIT, KrwTransfer.Source.MOCK, amount, idempotencyKey);
        wallet.updateBalance(wallet.getBalance().add(amount), wallet.getLockedBalance());
        return WalletResponse.from(wallet);
    }

    @Transactional
    public WalletResponse withdrawKrw(Long userId, BigDecimal amount, String idempotencyKey) {
        if (amount.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("출금 금액은 0보다 커야 합니다.");
        }

        Wallet wallet = getOrCreateKrwWalletWithLock(userId);
        if (alreadyApplied(userId, KrwTransfer.Direction.WITHDRAWAL, amount, idempotencyKey)) {
            return WalletResponse.from(wallet);
        }
        if (wallet.getBalance().compareTo(amount) < 0) {
            throw new IllegalArgumentException("출금 가능 잔고가 부족합니다.");
        }

        record(userId, KrwTransfer.Direction.WITHDRAWAL, KrwTransfer.Source.MOCK, amount, idempotencyKey);
        wallet.updateBalance(wallet.getBalance().subtract(amount), wallet.getLockedBalance());
        return WalletResponse.from(wallet);
    }

    /** 시연용 초기 예치금을 넣은 원화 지갑을 만든다. 지급액도 외부에서 들어온 원화이므로 원장에 남긴다. */
    @Transactional
    public Wallet openKrwWalletWithDemoGrant(User user, BigDecimal grant) {
        if (grant.signum() > 0) {
            record(user.getId(), KrwTransfer.Direction.DEPOSIT, KrwTransfer.Source.DEMO_GRANT, grant, null);
        }
        return walletRepository.save(Wallet.builder()
                .user(user)
                .asset(null)
                .balance(grant)
                .lockedBalance(BigDecimal.ZERO)
                .build());
    }

    private boolean alreadyApplied(Long userId, KrwTransfer.Direction direction, BigDecimal amount, String idempotencyKey) {
        if (idempotencyKey == null) {
            return false;
        }
        return krwTransferRepository.findByUserIdAndDirectionAndIdempotencyKey(userId, direction, idempotencyKey)
                .map(previous -> {
                    if (previous.getAmount().compareTo(amount) != 0) {
                        throw new BusinessException("같은 멱등성 키로 다른 금액을 요청할 수 없습니다.", ErrorCode.INVALID_INPUT_VALUE);
                    }
                    return true;
                })
                .orElse(false);
    }

    private void record(Long userId, KrwTransfer.Direction direction, KrwTransfer.Source source,
                        BigDecimal amount, String idempotencyKey) {
        krwTransferRepository.save(KrwTransfer.builder()
                .userId(userId)
                .direction(direction)
                .source(source)
                .amount(amount)
                .idempotencyKey(idempotencyKey)
                .build()
                .confirm());
    }

    private Wallet getOrCreateKrwWalletWithLock(Long userId) {
        return walletRepository.findKrwWalletByUserIdWithPessimisticLock(userId)
                .orElseGet(() -> {
                    User user = userRepository.findById(userId)
                            .orElseThrow(() -> new IllegalArgumentException("존재하지 않는 유저입니다."));
                    Wallet newWallet = Wallet.builder()
                            .user(user)
                            .asset(null)
                            .balance(BigDecimal.ZERO)
                            .lockedBalance(BigDecimal.ZERO)
                            .build();
                    return walletRepository.save(newWallet);
                });
    }
}

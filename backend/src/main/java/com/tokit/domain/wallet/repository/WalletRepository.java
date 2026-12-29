package com.tokit.domain.wallet.repository;

import com.tokit.domain.wallet.entity.Wallet;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import java.math.BigDecimal;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface WalletRepository extends JpaRepository<Wallet, Long> {

    @Query("SELECT w FROM Wallet w WHERE w.user.id = :userId")
    List<Wallet> findAllByUserId(@Param("userId") Long userId);

    // 토큰 자산 지갑 조회를 위한 페이징 메서드 (Batch 용)
    Page<Wallet> findByAssetIsNotNull(Pageable pageable);

    // 특정 토큰 자산 지갑 조회를 위한 페이징 메서드 (배당금 Batch 용)
    Page<Wallet> findByAsset_IdAndBalanceGreaterThan(Long assetId, BigDecimal balance, Pageable pageable);

    /**
     * 배당 대상 주주 조회 (#28).
     * 매도 주문을 걸어둔 수량(lockedBalance)도 체결 전까지는 해당 주주의 보유분이므로
     * 가용 잔고(balance)와 홀딩 잔고(lockedBalance)의 합이 0보다 큰 모든 지갑을 읽는다.
     */
    @Query("SELECT w FROM Wallet w WHERE w.asset.id = :assetId AND (w.balance + w.lockedBalance) > :minTotal")
    Page<Wallet> findActiveHoldersByAssetId(@Param("assetId") Long assetId,
                                            @Param("minTotal") BigDecimal minTotal,
                                            Pageable pageable);

    // 원화(KRW) 지갑 조회를 위한 메서드 (asset_id IS NULL)
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT w FROM Wallet w WHERE w.user.id = :userId AND w.asset IS NULL")
    Optional<Wallet> findKrwWalletByUserIdWithPessimisticLock(@Param("userId") Long userId);
    
    @Query("SELECT w FROM Wallet w WHERE w.user.id = :userId AND w.asset IS NULL")
    Optional<Wallet> findKrwWalletByUserId(@Param("userId") Long userId);

    /** 여러 사용자의 원화 지갑을 userId 오름차순으로 한 번에 잠근다. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT w FROM Wallet w WHERE w.user.id IN :userIds AND w.asset IS NULL ORDER BY w.user.id")
    List<Wallet> lockKrwWalletsInUserIdOrder(@Param("userIds") Collection<Long> userIds);

    /** 여러 사용자의 해당 종목 지갑을 userId 오름차순으로 한 번에 잠근다. 없는 지갑은 건너뛴다. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT w FROM Wallet w WHERE w.user.id IN :userIds AND w.asset.id = :assetId ORDER BY w.user.id")
    List<Wallet> lockAssetWalletsInUserIdOrder(@Param("userIds") Collection<Long> userIds,
                                               @Param("assetId") Long assetId);

    // 원화(KRW) 지갑 전체 조회 (매수 홀딩 정산 드라이런 용)
    @Query("SELECT w FROM Wallet w WHERE w.asset IS NULL")
    List<Wallet> findAllKrwWallets();

    // 특정 토큰 자산 지갑 조회를 위한 메서드
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT w FROM Wallet w WHERE w.user.id = :userId AND w.asset.id = :assetId")
    Optional<Wallet> findAssetWalletByUserIdAndAssetIdWithPessimisticLock(@Param("userId") Long userId, @Param("assetId") Long assetId);

    Optional<Wallet> findByUserIdAndAssetId(Long userId, Long assetId);

    @Query("SELECT COALESCE(SUM(w.balance + w.lockedBalance), 0) FROM Wallet w WHERE w.asset.id = :assetId")
    BigDecimal sumBalanceByAssetId(@Param("assetId") Long assetId);

    @Query("SELECT COUNT(DISTINCT w.user.id) FROM Wallet w WHERE w.asset.id = :assetId AND (w.balance + w.lockedBalance) > 0")
    long countInvestorsByAssetId(@Param("assetId") Long assetId);

    /** 보유량이 많은 주주부터. 매도 주문에 묶인 수량도 체결 전까지는 그 주주의 보유분이다. */
    @Query("SELECT w FROM Wallet w JOIN FETCH w.user WHERE w.asset.id = :assetId "
            + "AND (w.balance + w.lockedBalance) > 0 ORDER BY (w.balance + w.lockedBalance) DESC")
    List<Wallet> findHoldersByAssetId(@Param("assetId") Long assetId);

    @Query("SELECT w.asset.id, COALESCE(SUM(w.balance + w.lockedBalance), 0) FROM Wallet w WHERE w.asset IS NOT NULL GROUP BY w.asset.id")
    List<Object[]> sumBalancesGroupByAssetId();

    @Query("SELECT w.asset.id, COUNT(DISTINCT w.user.id) FROM Wallet w WHERE w.asset IS NOT NULL AND (w.balance + w.lockedBalance) > 0 GROUP BY w.asset.id")
    List<Object[]> countInvestorsGroupByAssetId();
}

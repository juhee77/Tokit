package com.tokit.domain.trade.service;

import com.tokit.domain.wallet.entity.Wallet;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * 매칭 한 번에 참여하는 지갑들. 모두 이 트랜잭션이 이미 배타 락을 쥐고 있으므로
 * 체결마다 다시 잠그거나 조회하지 않고 꺼내 쓴다.
 */
public final class SettlementWallets {

    private final Map<Long, Wallet> krwByUserId;
    private final Map<Long, Wallet> assetByUserId;

    SettlementWallets(List<Wallet> krwWallets, List<Wallet> assetWallets) {
        this.krwByUserId = byUserId(krwWallets);
        this.assetByUserId = byUserId(assetWallets);
    }

    Wallet krwOf(Long userId) {
        Wallet wallet = krwByUserId.get(userId);
        if (wallet == null) {
            throw new IllegalArgumentException("KRW wallet not found: user " + userId);
        }
        return wallet;
    }

    Wallet assetOf(Long userId) {
        Wallet wallet = assetByUserId.get(userId);
        if (wallet == null) {
            throw new IllegalArgumentException("Asset wallet not found: user " + userId);
        }
        return wallet;
    }

    /** 처음 사는 종목이면 매수자에게 지갑이 없다. 새로 만들고, 같은 매칭의 다음 체결에서도 그 지갑을 쓴다. */
    Wallet assetOfOrCreate(Long userId, Supplier<Wallet> creator) {
        return assetByUserId.computeIfAbsent(userId, id -> creator.get());
    }

    private static Map<Long, Wallet> byUserId(List<Wallet> wallets) {
        return wallets.stream().collect(Collectors.toMap(w -> w.getUser().getId(), Function.identity(),
                (first, second) -> {
                    throw new IllegalStateException("한 사용자에게 같은 지갑이 둘 있습니다: " + first.getUser().getId());
                }, java.util.HashMap::new));
    }
}

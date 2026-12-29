package com.tokit.domain.trade.service;

import com.tokit.domain.trade.dto.TradeResponse;
import com.tokit.domain.trade.entity.Trade;
import com.tokit.domain.trade.repository.TradeRepository;
import com.tokit.domain.trade.dto.CandleResponse;
import com.tokit.domain.order.entity.Order;
import com.tokit.domain.order.repository.OrderRepository;
import com.tokit.domain.asset.entity.Asset;
import com.tokit.domain.asset.repository.AssetRepository;
import com.tokit.domain.wallet.entity.Wallet;
import com.tokit.domain.wallet.repository.WalletRepository;
import com.tokit.domain.wallet.service.WalletLockOrder;
import com.tokit.domain.fee.entity.TradeFee;
import com.tokit.domain.fee.repository.TradeFeeRepository;
import com.tokit.domain.fee.service.FeePolicy;
import com.tokit.global.event.PostCommitEvents;
import com.tokit.global.observability.MatchingPhaseProfiler;
import com.tokit.global.observability.MatchingPhaseProfiler.Phase;
import com.tokit.global.observability.TradingMetrics;
import com.tokit.infra.rabbitmq.TradeEvent;
import com.tokit.infra.rabbitmq.OrderEventPublisher;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
@Slf4j
public class TradeService {

    private final TradeRepository tradeRepository;
    private final OrderRepository orderRepository;
    private final AssetRepository assetRepository;
    private final WalletRepository walletRepository;
    private final OrderEventPublisher orderEventPublisher;
    private final TradingMetrics tradingMetrics;
    private final FeePolicy feePolicy;
    private final TradeFeeRepository tradeFeeRepository;
    private final ApplicationEventPublisher eventPublisher;
    private final TradeStreamBroadcaster tradeStreamBroadcaster;
    private final MatchingPhaseProfiler profiler;
    
    /**
     * 매칭 한 번에 참여하는 모든 지갑을 정산 전에 미리 잠근다.
     *
     * <p>{@link #saveTrade}는 체결 한 건 안에서만 락 순서를 지킨다. 주문 하나가 메이커 여럿과
     * 체결되면 체결마다 새 지갑을 잡으므로 트랜잭션 전체로는 순서가 섞이고, 같은 사용자들이
     * 참여한 다른 종목의 매칭과 교착한다. 참여자 전원의 원화 지갑을 userId 순으로, 그다음
     * 자산 지갑을 userId 순으로 먼저 잡으면 이후의 락 조회는 이미 쥔 락을 다시 얻는 것뿐이다.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void lockWalletsForSettlement(Collection<Long> userIds, Long assetId) {
        long krwLockStarted = profiler.tick();
        walletRepository.lockKrwWalletsInUserIdOrder(userIds);
        profiler.record(Phase.SETTLE_KRW_WALLET_LOCK, krwLockStarted);

        long assetLockStarted = profiler.tick();
        walletRepository.lockAssetWalletsInUserIdOrder(userIds, assetId);
        profiler.record(Phase.SETTLE_ASSET_WALLET_LOCK, assetLockStarted);
    }

    @Transactional
    public Trade saveTrade(Long buyOrderId, Long sellOrderId, String assetSymbol, BigDecimal price, BigDecimal quantity,
                           BigDecimal buyerRemainAfter) {
        long entityLoadStarted = profiler.tick();
        Order buyOrder = orderRepository.findById(buyOrderId)
                .orElseThrow(() -> new IllegalArgumentException("Buy order not found: " + buyOrderId));
        Order sellOrder = orderRepository.findById(sellOrderId)
                .orElseThrow(() -> new IllegalArgumentException("Sell order not found: " + sellOrderId));
        Asset asset = assetRepository.findBySymbol(assetSymbol)
                .orElseThrow(() -> new IllegalArgumentException("Asset not found with symbol: " + assetSymbol));
        profiler.record(Phase.SETTLE_ENTITY_LOAD, entityLoadStarted);

        Trade trade = Trade.builder()
                .buyOrder(buyOrder)
                .sellOrder(sellOrder)
                .asset(asset)
                .price(price)
                .quantity(quantity)
                .tradedAt(LocalDateTime.now())
                .build();
        
        // 1. 체결 금액 및 수수료 계산 (매수/매도 양측 편도 부과)
        BigDecimal totalAmount = price.multiply(quantity);
        BigDecimal fee = feePolicy.calculate(totalAmount);

        Long buyerId = buyOrder.getUser().getId();
        Long sellerId = sellOrder.getUser().getId();

        // 2. 매수자(Buyer)와 매도자(Seller)의 원화(KRW) 지갑 비관적 락 조회 및 업데이트
        //    매수자/매도자 순서가 아니라 userId 오름차순으로 잡는다. 서로 다른 종목의 체결은
        //    병렬로 진행되므로, 역할 순서로 잡으면 A↔B가 반대 방향으로 동시에 체결될 때 교착이 생긴다.
        //    락 조회 전에 Hibernate가 보류된 변경을 flush하므로, 이 구간에는 직전까지 쌓인
        //    UPDATE를 내보내는 비용도 섞여 들어온다.
        long krwLockStarted = profiler.tick();
        WalletLockOrder.Locked<Wallet> krwWallets = WalletLockOrder.inUserIdOrder(buyerId, sellerId,
                userId -> walletRepository.findKrwWalletByUserIdWithPessimisticLock(userId)
                        .orElseThrow(() -> new IllegalArgumentException(
                                (userId.equals(buyerId) ? "Buyer" : "Seller") + " KRW wallet not found")));
        profiler.record(Phase.SETTLE_KRW_WALLET_LOCK, krwLockStarted);
        Wallet buyerKrwWallet = krwWallets.first();
        Wallet sellerKrwWallet = krwWallets.second();

        // 매수자: 주문 시 지정가 기준으로 홀딩한 금액에서 이번 체결분을 풀고, 실제 비용과의 차액은 환급한다.
        // 메이커 호가가 지정가보다 낮으면 체결가 차액과 수수료 차액이 남는다.
        BigDecimal releaseAmount = holdFor(buyOrder.getPrice(), buyerRemainAfter.add(quantity))
                .subtract(holdFor(buyOrder.getPrice(), buyerRemainAfter));
        BigDecimal refundAmount = releaseAmount.subtract(totalAmount).subtract(fee);
        buyerKrwWallet.updateBalance(
                buyerKrwWallet.getBalance().add(refundAmount),
                buyerKrwWallet.getLockedBalance().subtract(releaseAmount));
        // 매도자: 매도 대금에서 수수료를 제한 금액을 수령
        sellerKrwWallet.updateBalance(
                sellerKrwWallet.getBalance().add(totalAmount).subtract(fee),
                sellerKrwWallet.getLockedBalance());

        // 3. 매수자(Buyer)와 매도자(Seller)의 토큰(Asset) 지갑 비관적 락 조회 및 업데이트
        //    KRW 지갑과 같은 규칙(userId 오름차순)으로 잡는다.
        //    매수자는 지갑이 없을 수 있으므로 없으면 새로 생성한다.
        long assetLockStarted = profiler.tick();
        WalletLockOrder.Locked<Wallet> assetWallets = WalletLockOrder.inUserIdOrder(buyerId, sellerId,
                userId -> userId.equals(buyerId)
                        ? walletRepository.findAssetWalletByUserIdAndAssetIdWithPessimisticLock(userId, asset.getId())
                                .orElseGet(() -> walletRepository.save(Wallet.builder()
                                        .user(buyOrder.getUser())
                                        .asset(asset)
                                        .balance(BigDecimal.ZERO)
                                        .lockedBalance(BigDecimal.ZERO)
                                        .build()))
                        : walletRepository.findAssetWalletByUserIdAndAssetIdWithPessimisticLock(userId, asset.getId())
                                .orElseThrow(() -> new IllegalArgumentException("Seller Asset wallet not found")));
        profiler.record(Phase.SETTLE_ASSET_WALLET_LOCK, assetLockStarted);
        Wallet buyerAssetWallet = assetWallets.first();
        Wallet sellerAssetWallet = assetWallets.second();

        // 매도자: 홀딩된 토큰 수량 차감
        sellerAssetWallet.updateBalance(sellerAssetWallet.getBalance(), sellerAssetWallet.getLockedBalance().subtract(quantity));
        // 매수자: 토큰 잔고 증가
        buyerAssetWallet.updateBalance(buyerAssetWallet.getBalance().add(quantity), buyerAssetWallet.getLockedBalance());
        
        long tradeInsertStarted = profiler.tick();
        Trade savedTrade = tradeRepository.save(trade);
        profiler.record(Phase.SETTLE_TRADE_INSERT, tradeInsertStarted);
        
        // RabbitMQ 체결 이벤트 발행 (온체인 동기화용)
        TradeEvent tradeEvent = new TradeEvent(
                savedTrade.getId(),
                buyOrder.getId(),
                sellOrder.getId(),
                assetSymbol,
                buyOrder.getUser().getWalletAddress(),
                sellOrder.getUser().getWalletAddress(),
                price,
                quantity
        );
        // 발행과 스트리밍은 커밋 이후로 미룬다. 여기서 바로 발행하면 롤백 시
        // 원장에 없는 체결이 온체인으로 넘어간다.
        eventPublisher.publishEvent(new PostCommitEvents.TradeSettled(
                savedTrade.getId(), assetSymbol, tradeEvent));

        long feeLedgerStarted = profiler.tick();
        recordFee(savedTrade, buyOrder.getUser(), TradeFee.FeeSide.BUY, totalAmount, fee);
        recordFee(savedTrade, sellOrder.getUser(), TradeFee.FeeSide.SELL, totalAmount, fee);
        profiler.record(Phase.SETTLE_FEE_LEDGER, feeLedgerStarted);

        tradingMetrics.recordTradeSettled();

        return savedTrade;
    }

    public List<Trade> getTradesByAsset(String assetSymbol) {
        return tradeRepository.findByAsset_SymbolOrderByTradedAtDesc(assetSymbol);
    }

    public SseEmitter subscribeTrades(String assetSymbol) {
        return tradeStreamBroadcaster.subscribe(assetSymbol);
    }


    /**
     * 커밋이 끝나고 락이 풀린 뒤에 실행된다.
     *
     * <p>클래스에 걸린 {@code @Transactional}을 그대로 물려받으면 커밋 이후 리스너에서는
     * 쓸 수 없으므로, 조회를 위한 새 트랜잭션을 명시적으로 연다.
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
    public void onTradeSettled(PostCommitEvents.TradeSettled event) {
        orderEventPublisher.publishTrade(event.onChainEvent());
        tradeRepository.findById(event.tradeId()).ifPresent(this::broadcastTrade);
    }

    /**
     * 체결 내역을 구독자에게 전파한다.
     *
     * <p>엔티티가 아니라 DTO를 내보낸다. 변환은 이 메서드를 호출하는 트랜잭션 안에서
     * 일어나므로 지연 로딩이 안전하게 해결되고, 전파 시점에는 더 이상 영속성 컨텍스트에
     * 의존하지 않는다. 연관 관계를 따라 상대 투자자 정보가 내려가는 것도 막는다.
     */
    private void broadcastTrade(Trade trade) {
        tradeStreamBroadcaster.broadcast(
                trade.getAssetSymbol(), "TRADE", String.valueOf(trade.getId()),
                TradeResponse.from(trade));
    }

    public List<CandleResponse> getCandlesBySymbol(String symbol) {
        return tradeRepository.findCandlesBySymbol(symbol).stream()
                .map(CandleResponse::from)
                .toList();
    }

    /**
     * 잔량 {@code remainQty}에 대해 홀딩되어 있어야 할 금액. 주문 접수·취소와 같은 식을 쓴다.
     *
     * <p>체결마다 "직전 잔량의 홀딩액 - 직후 잔량의 홀딩액"을 풀면 합이 최초 홀딩액으로 정확히
     * 맞아떨어진다. 체결분마다 수수료를 따로 절사하면 절사 오차가 쌓여 전량 체결 뒤에도
     * 홀딩이 남는다.
     */
    private BigDecimal holdFor(BigDecimal orderPrice, BigDecimal remainQty) {
        BigDecimal amount = orderPrice.multiply(remainQty);
        return amount.add(feePolicy.calculate(amount));
    }

    private void recordFee(Trade trade, com.tokit.domain.user.entity.User user,
                           TradeFee.FeeSide side, BigDecimal taxableAmount, BigDecimal feeAmount) {
        if (feeAmount.signum() <= 0) {
            return;
        }
        tradeFeeRepository.save(TradeFee.builder()
                .trade(trade)
                .user(user)
                .side(side)
                .taxableAmount(taxableAmount)
                .feeAmount(feeAmount)
                .feeRate(feePolicy.getRate())
                .chargedAt(LocalDateTime.now())
                .build());
    }
}

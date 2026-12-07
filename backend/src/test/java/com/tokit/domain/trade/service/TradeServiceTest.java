package com.tokit.domain.trade.service;

import com.tokit.domain.asset.entity.Asset;
import com.tokit.domain.asset.repository.AssetRepository;
import com.tokit.domain.order.entity.Order;
import com.tokit.domain.order.entity.OrderStatus;
import com.tokit.domain.order.entity.OrderType;
import com.tokit.domain.order.repository.OrderRepository;
import com.tokit.domain.trade.entity.Trade;
import com.tokit.domain.trade.repository.TradeRepository;
import com.tokit.domain.user.entity.User;
import com.tokit.domain.wallet.entity.Wallet;
import com.tokit.domain.wallet.repository.WalletRepository;
import com.tokit.infra.rabbitmq.OrderEventPublisher;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import com.tokit.global.event.PostCommitEvents;
import org.springframework.context.ApplicationEventPublisher;

import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class TradeServiceTest {

    @InjectMocks
    private TradeService tradeService;

    @Mock
    private TradeStreamBroadcaster tradeStreamBroadcaster;

    @Mock
    private ApplicationEventPublisher eventPublisher;

    @Mock
    private TradeRepository tradeRepository;

    @Mock
    private OrderRepository orderRepository;

    @Mock
    private AssetRepository assetRepository;

    @Mock
    private WalletRepository walletRepository;

    @Mock
    private OrderEventPublisher orderEventPublisher;

    @Mock
    private com.tokit.global.observability.TradingMetrics tradingMetrics;

    @Mock
    private com.tokit.domain.fee.repository.TradeFeeRepository tradeFeeRepository;

    /** 계측기는 비활성 상태를 흉내 내기만 하면 된다. tick()은 0, record()는 no-op이다. */
    @Mock
    private com.tokit.global.observability.MatchingPhaseProfiler profiler;

    @Spy
    private com.tokit.domain.fee.service.FeePolicy feePolicy =
            new com.tokit.domain.fee.service.FeePolicy(new java.math.BigDecimal("0.001"));

    private User buyer;
    private User seller;
    private Asset testAsset;
    private Order buyOrder;
    private Order sellOrder;
    private Wallet buyerKrwWallet;
    private Wallet sellerKrwWallet;
    private Wallet buyerAssetWallet;
    private Wallet sellerAssetWallet;

    private void setField(Object target, String fieldName, Object value) throws Exception {
        java.lang.reflect.Field field = target.getClass().getDeclaredField(fieldName);
        field.setAccessible(true);
        field.set(target, value);
    }

    @BeforeEach
    void setUp() throws Exception {
        buyer = User.builder()
                .name("Trade Buyer")
                .email("buyer.trade@tokit.com")
                .walletAddress("0xTRADE_BUYER_ADDRESS_01")
                .build();
        setField(buyer, "id", 1L);

        seller = User.builder()
                .name("Trade Seller")
                .email("seller.trade@tokit.com")
                .walletAddress("0xTRADE_SELLER_ADDRESS_02")
                .build();
        setField(seller, "id", 2L);

        testAsset = Asset.builder()
                .name("Gwanghwamun Building STO")
                .symbol("GWANGHWAMUN-STO")
                .totalSupply(new BigDecimal("100000"))
                .issuePrice(new BigDecimal("10000"))
                .status("상장완료")
                .build();
        setField(testAsset, "id", 10L);

        buyOrder = Order.builder()
                .user(buyer)
                .asset(testAsset)
                .type(OrderType.BUY)
                .price(new BigDecimal("10000"))
                .quantity(new BigDecimal("5"))
                .status(OrderStatus.OPEN)
                .build();
        setField(buyOrder, "id", 100L);

        sellOrder = Order.builder()
                .user(seller)
                .asset(testAsset)
                .type(OrderType.SELL)
                .price(new BigDecimal("10000"))
                .quantity(new BigDecimal("5"))
                .status(OrderStatus.OPEN)
                .build();
        setField(sellOrder, "id", 200L);

        buyerKrwWallet = Wallet.builder()
                .user(buyer)
                .asset(null)
                .balance(new BigDecimal("500000")) // 가용 50만 원
                .lockedBalance(new BigDecimal("50050")) // 매수 주문 5만 원 + 수수료 50원 락
                .build();
        setField(buyerKrwWallet, "id", 1000L);

        sellerKrwWallet = Wallet.builder()
                .user(seller)
                .asset(null)
                .balance(new BigDecimal("100000")) // 가용 10만 원
                .lockedBalance(BigDecimal.ZERO)
                .build();
        setField(sellerKrwWallet, "id", 1001L);

        buyerAssetWallet = Wallet.builder()
                .user(buyer)
                .asset(testAsset)
                .balance(BigDecimal.ZERO)
                .lockedBalance(BigDecimal.ZERO)
                .build();
        setField(buyerAssetWallet, "id", 2000L);

        sellerAssetWallet = Wallet.builder()
                .user(seller)
                .asset(testAsset)
                .balance(new BigDecimal("10")) // 가용 10주
                .lockedBalance(new BigDecimal("5")) // 매도 주문으로 5주 락
                .build();
        setField(sellerAssetWallet, "id", 2001L);
    }

    @Test
    @DisplayName("saveTrade: 10,000원에 5주(5만 원) 체결 시 매수자/매도자 원화 및 토큰 잔액이 동시 정산된다.")
    void saveTrade_SettlesKrwAndTokens() throws Exception {
        // Given
        BigDecimal tradePrice = new BigDecimal("10000");
        BigDecimal tradeQty = new BigDecimal("5"); // 총 5만 원

        Trade mockTrade = Trade.builder()
                .buyOrder(buyOrder)
                .sellOrder(sellOrder)
                .asset(testAsset)
                .price(tradePrice)
                .quantity(tradeQty)
                .tradedAt(LocalDateTime.now())
                .build();
        setField(mockTrade, "id", 999L);

        when(orderRepository.findById(100L)).thenReturn(Optional.of(buyOrder));
        when(orderRepository.findById(200L)).thenReturn(Optional.of(sellOrder));
        when(assetRepository.findBySymbol("GWANGHWAMUN-STO")).thenReturn(Optional.of(testAsset));
        when(walletRepository.findKrwWalletByUserIdWithPessimisticLock(1L)).thenReturn(Optional.of(buyerKrwWallet));
        when(walletRepository.findKrwWalletByUserIdWithPessimisticLock(2L)).thenReturn(Optional.of(sellerKrwWallet));
        when(walletRepository.findAssetWalletByUserIdAndAssetIdWithPessimisticLock(1L, 10L)).thenReturn(Optional.of(buyerAssetWallet));
        when(walletRepository.findAssetWalletByUserIdAndAssetIdWithPessimisticLock(2L, 10L)).thenReturn(Optional.of(sellerAssetWallet));
        when(tradeRepository.save(any(Trade.class))).thenReturn(mockTrade);

        // When
        Trade result = tradeService.saveTrade(100L, 200L, "GWANGHWAMUN-STO", tradePrice, tradeQty, BigDecimal.ZERO);

        // Then
        // 1. 매수자: 홀딩 원화 차감 (50,050 -> 0원)
        assertThat(buyerKrwWallet.getLockedBalance().stripTrailingZeros()).isEqualTo(BigDecimal.ZERO);
        // 2. 매수자: 토큰 수량 증가 (0 -> 5주)
        assertThat(buyerAssetWallet.getBalance().stripTrailingZeros()).isEqualTo(new BigDecimal("5").stripTrailingZeros());

        // 3. 매도자: 원화 잔액 증가 (10만 + 5만 - 수수료 50원 = 149,950원)
        assertThat(sellerKrwWallet.getBalance().stripTrailingZeros()).isEqualTo(new BigDecimal("149950").stripTrailingZeros());
        // 4. 매도자: 홀딩 토큰 차감 (5 -> 0주)
        assertThat(sellerAssetWallet.getLockedBalance().stripTrailingZeros()).isEqualTo(BigDecimal.ZERO);

        verify(tradeRepository, times(1)).save(any(Trade.class));

        // 온체인 발행은 커밋 이후로 미뤄졌다. 체결 트랜잭션 안에서 발행하면
        // 롤백되어도 원장에 없는 체결이 블록체인으로 넘어간다.
        verify(orderEventPublisher, never()).publishTrade(any());
        verify(eventPublisher, times(1)).publishEvent(any(PostCommitEvents.TradeSettled.class));
    }

    @Test
    @DisplayName("saveTrade: 매수 지정가(12,000원)보다 저렴한 메이커 호가(10,000원)에 체결될 때 차액과 수수료 차액이 매수자 가용 잔고로 환급된다")
    void saveTrade_PriceImprovementRefundsDifferenceToBuyerBalance() throws Exception {
        // Given: 매수 지정가 12,000원 / 매수 수량 5주 (홀딩액 = 60,000 + 수수료 60 = 60,060원)
        Order highPriceBuyOrder = Order.builder()
                .user(buyer)
                .asset(testAsset)
                .type(OrderType.BUY)
                .price(new BigDecimal("12000"))
                .quantity(new BigDecimal("5"))
                .status(OrderStatus.OPEN)
                .build();
        setField(highPriceBuyOrder, "id", 102L);

        buyerKrwWallet.updateBalance(new BigDecimal("500000"), new BigDecimal("60060"));

        BigDecimal tradePrice = new BigDecimal("10000"); // 메이커 매도 호가 10,000원에 체결
        BigDecimal tradeQty = new BigDecimal("5");

        Trade mockTrade = Trade.builder()
                .buyOrder(highPriceBuyOrder)
                .sellOrder(sellOrder)
                .asset(testAsset)
                .price(tradePrice)
                .quantity(tradeQty)
                .tradedAt(LocalDateTime.now())
                .build();
        setField(mockTrade, "id", 998L);

        when(orderRepository.findById(102L)).thenReturn(Optional.of(highPriceBuyOrder));
        when(orderRepository.findById(200L)).thenReturn(Optional.of(sellOrder));
        when(assetRepository.findBySymbol("GWANGHWAMUN-STO")).thenReturn(Optional.of(testAsset));
        when(walletRepository.findKrwWalletByUserIdWithPessimisticLock(1L)).thenReturn(Optional.of(buyerKrwWallet));
        when(walletRepository.findKrwWalletByUserIdWithPessimisticLock(2L)).thenReturn(Optional.of(sellerKrwWallet));
        when(walletRepository.findAssetWalletByUserIdAndAssetIdWithPessimisticLock(1L, 10L)).thenReturn(Optional.of(buyerAssetWallet));
        when(walletRepository.findAssetWalletByUserIdAndAssetIdWithPessimisticLock(2L, 10L)).thenReturn(Optional.of(sellerAssetWallet));
        when(tradeRepository.save(any(Trade.class))).thenReturn(mockTrade);

        // When
        tradeService.saveTrade(102L, 200L, "GWANGHWAMUN-STO", tradePrice, tradeQty, BigDecimal.ZERO);

        // Then
        // 실제 소요 비용: 50,000 + 수수료 50 = 50,050원
        // 홀딩 해제: 60,060원 -> lockedBalance = 0원
        // 환급액: 60,060 - 50,050 = 10,010원 -> 가용 잔고: 500,000 + 10,010 = 510,010원
        assertThat(buyerKrwWallet.getLockedBalance().stripTrailingZeros()).isEqualTo(BigDecimal.ZERO);
        assertThat(buyerKrwWallet.getBalance().stripTrailingZeros()).isEqualTo(new BigDecimal("510010").stripTrailingZeros());
    }

    @Test
    @DisplayName("saveTrade: 부분 체결이 여러 번 나도 수수료 절사 오차 없이 전량 체결 시 홀딩이 0이 된다.")
    void saveTrade_PartialFillsReleaseExactHold() throws Exception {
        // Given: 500원 x 2주 매수 (홀딩액 = 1,000 + 수수료 floor(1.0) = 1,001원)
        // 체결분마다 수수료를 따로 절사하면 floor(0.5) + floor(0.5) = 0이라 1원이 영구히 남는다.
        Order smallBuyOrder = Order.builder()
                .user(buyer)
                .asset(testAsset)
                .type(OrderType.BUY)
                .price(new BigDecimal("500"))
                .quantity(new BigDecimal("2"))
                .status(OrderStatus.OPEN)
                .build();
        setField(smallBuyOrder, "id", 103L);

        buyerKrwWallet.updateBalance(new BigDecimal("500000"), new BigDecimal("1001"));
        BigDecimal tradePrice = new BigDecimal("500");
        BigDecimal oneShare = BigDecimal.ONE;

        when(orderRepository.findById(103L)).thenReturn(Optional.of(smallBuyOrder));
        when(orderRepository.findById(200L)).thenReturn(Optional.of(sellOrder));
        when(assetRepository.findBySymbol("GWANGHWAMUN-STO")).thenReturn(Optional.of(testAsset));
        when(walletRepository.findKrwWalletByUserIdWithPessimisticLock(1L)).thenReturn(Optional.of(buyerKrwWallet));
        when(walletRepository.findKrwWalletByUserIdWithPessimisticLock(2L)).thenReturn(Optional.of(sellerKrwWallet));
        when(walletRepository.findAssetWalletByUserIdAndAssetIdWithPessimisticLock(1L, 10L)).thenReturn(Optional.of(buyerAssetWallet));
        when(walletRepository.findAssetWalletByUserIdAndAssetIdWithPessimisticLock(2L, 10L)).thenReturn(Optional.of(sellerAssetWallet));
        when(tradeRepository.save(any(Trade.class))).thenAnswer(invocation -> {
            Trade trade = invocation.getArgument(0);
            setField(trade, "id", 997L);
            return trade;
        });

        // When: 1주씩 두 번 체결 (잔량 2 -> 1 -> 0)
        tradeService.saveTrade(103L, 200L, "GWANGHWAMUN-STO", tradePrice, oneShare, BigDecimal.ONE);
        tradeService.saveTrade(103L, 200L, "GWANGHWAMUN-STO", tradePrice, oneShare, BigDecimal.ZERO);

        // Then: 실제 비용은 500 + 500 (수수료는 각각 절사되어 0원), 남은 1원은 가용 잔고로 환급된다.
        assertThat(buyerKrwWallet.getLockedBalance()).isEqualByComparingTo("0");
        assertThat(buyerKrwWallet.getBalance()).isEqualByComparingTo("500001");
    }

    @Test
    @DisplayName("subscribeTrades: 클라이언트 체결 내역 SSE 스트림 구독 요청 시 SseEmitter를 생성하여 반환한다.")
    void subscribeTrades_ReturnsSseEmitter() {
        // Given — 구독자 관리는 TradeStreamBroadcaster가 담당하고 서비스는 위임만 한다.
        SseEmitter expected = new SseEmitter();
        when(tradeStreamBroadcaster.subscribe("GWANGHWAMUN-STO")).thenReturn(expected);

        // When
        SseEmitter emitter = tradeService.subscribeTrades("GWANGHWAMUN-STO");

        // Then
        assertThat(emitter).isSameAs(expected);
        verify(tradeStreamBroadcaster, times(1)).subscribe("GWANGHWAMUN-STO");
    }

}

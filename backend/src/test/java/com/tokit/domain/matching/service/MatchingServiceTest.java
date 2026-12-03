package com.tokit.domain.matching.service;

import com.tokit.domain.asset.entity.Asset;
import com.tokit.domain.asset.repository.AssetRepository;
import com.tokit.domain.orderbook.service.OrderBookService;
import com.tokit.global.event.PostCommitEvents;
import com.tokit.global.observability.MatchingPhaseProfiler;
import com.tokit.domain.matching.engine.MatchResult;
import com.tokit.domain.matching.engine.MatchingEngine;
import com.tokit.domain.order.entity.Order;
import com.tokit.domain.order.entity.OrderStatus;
import com.tokit.domain.order.entity.OrderType;
import com.tokit.domain.order.repository.OrderRepository;
import com.tokit.domain.trade.service.TradeService;
import com.tokit.domain.user.entity.User;
import com.tokit.infra.redis.OrderBookDto;
import com.tokit.infra.redis.RedisOrderBookRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.messaging.simp.SimpMessagingTemplate;

import java.math.BigDecimal;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import org.springframework.context.ApplicationEventPublisher;

import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class MatchingServiceTest {

    @InjectMocks
    private MatchingService matchingService;

    @Mock
    private ApplicationEventPublisher eventPublisher;

    @Mock
    private OrderBookService orderBookService;

    @Mock
    private AssetRepository assetRepository;

    @Mock
    private OrderRepository orderRepository;

    @Mock
    private MatchingEngine matchingEngine;

    @Mock
    private TradeService tradeService;

    @Mock
    private RedisOrderBookRepository redisOrderBookRepository;

    @Mock
    private SimpMessagingTemplate messagingTemplate;

    /** 계측기는 비활성 상태를 흉내 내기만 하면 된다. tick()은 0, record()는 no-op이다. */
    @Mock
    private MatchingPhaseProfiler profiler;

    private User buyer;
    private User seller;
    private Asset testAsset;
    private Order buyOrder;
    private Order sellOrder;

    private void setField(Object target, String fieldName, Object value) throws Exception {
        java.lang.reflect.Field field = target.getClass().getDeclaredField(fieldName);
        field.setAccessible(true);
        field.set(target, value);
    }

    @BeforeEach
    void setUp() throws Exception {
        buyer = User.builder()
                .name("Taker Buyer")
                .email("buyer.match@tokit.com")
                .walletAddress("0xBUYER_MATCH")
                .build();
        setField(buyer, "id", 1L);

        seller = User.builder()
                .name("Maker Seller")
                .email("seller.match@tokit.com")
                .walletAddress("0xSELLER_MATCH")
                .build();
        setField(seller, "id", 2L);

        testAsset = Asset.builder()
                .name("Pangyo STO")
                .symbol("PANGYO-STO")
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
                .quantity(new BigDecimal("10"))
                .status(OrderStatus.OPEN)
                .build();
        setField(buyOrder, "id", 100L);
        setField(buyOrder, "remainQty", new BigDecimal("10"));

        sellOrder = Order.builder()
                .user(seller)
                .asset(testAsset)
                .type(OrderType.SELL)
                .price(new BigDecimal("10000"))
                .quantity(new BigDecimal("10"))
                .status(OrderStatus.OPEN)
                .build();
        setField(sellOrder, "id", 200L);
        setField(sellOrder, "remainQty", new BigDecimal("10"));
    }


    @Test
    @DisplayName("matchOrder: 매수 주문 매칭 성공 시 체결 내역 저장과 DB 업데이트가 이뤄지고, 호가창 브로드캐스트는 커밋 이후로 미뤄진다.")
    void matchOrder_ExecutesTradeAndBroadcastsOrderBook() {
        // Given
        when(assetRepository.findBySymbolForUpdate("PANGYO-STO")).thenReturn(Optional.of(testAsset));
        // 락 획득 후 주문 상태를 다시 읽는다. (취소된 주문을 되살리지 않기 위함)
        when(orderRepository.findByIdWithAsset(buyOrder.getId())).thenReturn(Optional.of(buyOrder));
        // 체결 후보 조회는 방향·가격 조건과 정렬을 DB에서 수행한다.
        when(orderRepository.findMatchableOrders(eq("PANGYO-STO"), eq(OrderType.SELL), any(), any(), any()))
                .thenReturn(List.of(sellOrder));

        MatchResult.Match match = new MatchResult.Match(sellOrder, new BigDecimal("10000"), new BigDecimal("10"), BigDecimal.ZERO);
        MatchResult matchResult = new MatchResult(buyOrder, List.of(match));

        when(matchingEngine.match(eq(buyOrder), any())).thenReturn(matchResult);

        // When
        matchingService.matchOrder(buyOrder);

        // Then
        verify(tradeService, times(1)).saveTrade(
                eq(100L), eq(200L), eq("PANGYO-STO"), eq(new BigDecimal("10000")), eq(new BigDecimal("10")),
                eq(BigDecimal.ZERO)
        );
        verify(orderRepository, atLeastOnce()).save(any(Order.class));

        // 브로드캐스트는 커밋 이후로 미뤄졌다. 매칭 구간에서는 이벤트 발행만 일어나야 하며,
        // 여기서 직접 전송하면 롤백 시 잘못된 호가창이 이미 나간 뒤가 된다.
        verify(messagingTemplate, never()).convertAndSend(anyString(), any(OrderBookDto.class));
        verify(eventPublisher, times(1))
                .publishEvent(new PostCommitEvents.OrderBookChanged("PANGYO-STO"));
    }

    @Test
    @DisplayName("matchOrder: DLQ에서 재발행된 이벤트라도 락 획득 후 주문이 이미 체결되었으면 다시 매칭하지 않는다. (#23)")
    void matchOrder_ReplayedEventForFilledOrder_DoesNotMatchAgain() throws Exception {
        // 첫 처리가 실제로는 커밋된 뒤 실패로 보고되어 DLQ로 갔고, 관리자가 재발행한 상황.
        setField(buyOrder, "status", OrderStatus.FILLED);
        setField(buyOrder, "remainQty", BigDecimal.ZERO);
        when(assetRepository.findBySymbolForUpdate("PANGYO-STO")).thenReturn(Optional.of(testAsset));
        when(orderRepository.findByIdWithAsset(buyOrder.getId())).thenReturn(Optional.of(buyOrder));

        matchingService.matchOrder(buyOrder);

        verifyNoInteractions(matchingEngine, tradeService);
        verify(orderRepository, never()).save(any(Order.class));
    }

    @Test
    @DisplayName("updateAndBroadcastOrderBook: 매수/매도 호가창을 가격순 정렬 집계하여 Redis 및 STOMP 주제로 전송한다.")
    void updateAndBroadcastOrderBook_Success() {
        // Given

        when(orderBookService.getOrderBook(eq("PANGYO-STO"), anyInt()))
                .thenReturn(new OrderBookDto("PANGYO-STO",
                        List.of(new OrderBookDto.OrderBookEntry(new BigDecimal("10000"), new BigDecimal("10"))),
                        List.of(new OrderBookDto.OrderBookEntry(new BigDecimal("10500"), new BigDecimal("10")))));

        // When
        matchingService.updateAndBroadcastOrderBook("PANGYO-STO");

        // Then
        verify(redisOrderBookRepository, times(1)).saveOrderBook(eq("PANGYO-STO"), any(OrderBookDto.class));
        verify(messagingTemplate, times(1)).convertAndSend(eq("/topic/orderbook/PANGYO-STO"), any(OrderBookDto.class));
    }
}

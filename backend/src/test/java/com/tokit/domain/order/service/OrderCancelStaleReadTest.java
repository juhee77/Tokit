package com.tokit.domain.order.service;

import com.tokit.domain.asset.entity.Asset;
import com.tokit.domain.asset.repository.AssetRepository;
import com.tokit.domain.issuer.entity.Issuer;
import com.tokit.domain.issuer.repository.IssuerRepository;
import com.tokit.domain.matching.service.MatchingService;
import com.tokit.domain.fee.repository.TradeFeeRepository;
import com.tokit.domain.order.entity.Order;
import com.tokit.domain.order.entity.OrderStatus;
import com.tokit.domain.order.entity.OrderType;
import com.tokit.domain.order.repository.OrderRepository;
import com.tokit.domain.trade.repository.TradeRepository;
import com.tokit.domain.user.entity.User;
import com.tokit.domain.user.repository.UserRepository;
import com.tokit.domain.wallet.entity.Wallet;
import com.tokit.domain.wallet.repository.WalletRepository;
import com.tokit.global.exception.BusinessException;
import com.tokit.global.exception.ErrorCode;
import com.tokit.infra.blockchain.ContractService;
import com.tokit.infra.rabbitmq.OrderEventPublisher;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 취소가 종목 락을 기다리는 사이 체결이 커밋되는 경합.
 *
 * <p>취소는 주문을 먼저 읽고 종목 락을 잡는다. 락을 기다리는 동안 체결이 커밋되면 영속성 컨텍스트에는
 * 체결 전 잔량이 남아 있다. 이 값으로 홀딩을 풀면 이미 매도자에게 지급한 돈을 매수자에게도 돌려준다.
 *
 * <p>경합을 확률에 맡기지 않는다. 체결 트랜잭션이 종목 락을 쥔 상태에서 취소를 출발시키고,
 * 취소가 DB에서 락 대기에 들어간 것을 확인한 뒤에 체결을 진행해 커밋한다.
 */
@SpringBootTest
class OrderCancelStaleReadTest {

    private static final BigDecimal PRICE = BigDecimal.valueOf(10_000);
    private static final BigDecimal BUYER_KRW = BigDecimal.valueOf(1_000_000);

    @Autowired private OrderService orderService;
    @Autowired private MatchingService matchingService;
    @Autowired private OrderRepository orderRepository;
    @Autowired private TradeRepository tradeRepository;
    @Autowired private TradeFeeRepository tradeFeeRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private WalletRepository walletRepository;
    @Autowired private AssetRepository assetRepository;
    @Autowired private IssuerRepository issuerRepository;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private JdbcTemplate jdbcTemplate;

    @MockitoBean private ContractService contractService;
    /** 매칭 시점을 테스트가 정한다. 컨슈머가 먼저 매칭하지 않도록 주문 이벤트를 내보내지 않는다. */
    @MockitoBean private OrderEventPublisher orderEventPublisher;

    private Asset asset;
    private User buyer;
    private User seller;

    @BeforeEach
    void setUp() {
        cleanUp();
        String uid = UUID.randomUUID().toString().substring(0, 8);
        Issuer issuer = issuerRepository.save(Issuer.builder()
                .companyName("Cancel Race Issuer").bizRegNo("cr-" + uid).build());
        asset = assetRepository.save(Asset.builder()
                .issuer(issuer).name("Cancel Race Asset").symbol("CR-" + uid)
                .totalSupply(BigDecimal.valueOf(1000)).issuePrice(PRICE)
                .status("거래중").contractAddress("0xCancelRace").build());
        buyer = newUser("cr-buyer-" + uid);
        seller = newUser("cr-seller-" + uid);
        walletRepository.save(wallet(buyer, null, BUYER_KRW));
        walletRepository.save(wallet(seller, null, BigDecimal.ZERO));
        walletRepository.save(wallet(seller, asset, BigDecimal.TEN));
    }

    @AfterEach
    void cleanUp() {
        tradeFeeRepository.deleteAll();
        tradeRepository.deleteAll();
        orderRepository.deleteAll();
        walletRepository.deleteAll();
    }

    @Test
    @DisplayName("부분 체결이 끼어들면 취소는 체결 뒤에 남은 잔량만 돌려준다.")
    void cancelReleasesOnlyWhatRemainsAfterConcurrentPartialFill() throws Exception {
        Order buy = place(buyer, OrderType.BUY, 10);
        Order sell = place(seller, OrderType.SELL, 4);

        Throwable cancelFailure = matchWhileCancelIsWaiting(buy, sell);

        assertThat(cancelFailure).isNull();
        Order after = orderRepository.findById(buy.getId()).orElseThrow();
        assertThat(after.getStatus()).isEqualTo(OrderStatus.CANCELED);
        assertThat(after.getRemainQty()).isEqualByComparingTo("6");

        // 4주 체결(40,000 + 수수료 40)만 빠지고 나머지는 모두 돌아와야 한다.
        Wallet buyerKrw = krw(buyer);
        assertThat(buyerKrw.getBalance()).isEqualByComparingTo("959960");
        assertThat(buyerKrw.getLockedBalance()).isEqualByComparingTo("0");
        assertKrwConserved();
    }

    @Test
    @DisplayName("전량 체결이 끼어들면 취소는 거절되고 돈은 한 번만 움직인다.")
    void cancelIsRejectedWhenConcurrentMatchFillsTheOrder() throws Exception {
        Order buy = place(buyer, OrderType.BUY, 10);
        Order sell = place(seller, OrderType.SELL, 10);

        Throwable cancelFailure = matchWhileCancelIsWaiting(buy, sell);

        assertKrwConserved();
        assertThat(orderRepository.findById(buy.getId()).orElseThrow().getStatus()).isEqualTo(OrderStatus.FILLED);
        assertThat(cancelFailure).isInstanceOf(BusinessException.class);
        assertThat(((BusinessException) cancelFailure).getErrorCode()).isEqualTo(ErrorCode.ORDER_ALREADY_CLOSED);
        assertThat(krw(buyer).getLockedBalance()).isEqualByComparingTo("0");
    }

    /** 체결 트랜잭션이 종목 락을 쥔 채 취소가 대기에 들어가기를 기다렸다가 체결하고 커밋한다. */
    private Throwable matchWhileCancelIsWaiting(Order buy, Order incomingSell) throws Exception {
        CompletableFuture<Throwable> cancel = new TransactionTemplate(transactionManager).execute(status -> {
            assetRepository.findBySymbolForUpdate(asset.getSymbol()).orElseThrow();
            CompletableFuture<Throwable> running = CompletableFuture.supplyAsync(() -> {
                try {
                    orderService.cancelOrder(buy.getId(), buyer.getId());
                    return null;
                } catch (Exception e) {
                    return e;
                }
            });
            awaitLockWaiter();
            matchingService.matchOrder(incomingSell);
            return running;
        });
        return cancel.get(20, TimeUnit.SECONDS);
    }

    private void awaitLockWaiter() {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            // pg_stat_activity는 트랜잭션 안에서 첫 조회 결과가 고정되므로 매번 비운다.
            jdbcTemplate.execute("SELECT pg_stat_clear_snapshot()");
            Integer waiting = jdbcTemplate.queryForObject("""
                    SELECT count(*) FROM pg_stat_activity
                    WHERE datname = current_database() AND wait_event_type = 'Lock'
                    """, Integer.class);
            if (waiting != null && waiting > 0) {
                return;
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
        throw new IllegalStateException("취소가 종목 락 대기에 들어가지 않았다");
    }

    /** 지갑 원화 합계 + 수수료 합계 = 최초 투입 원화. */
    private void assertKrwConserved() {
        BigDecimal wallets = walletRepository.findAllKrwWallets().stream()
                .map(w -> w.getBalance().add(w.getLockedBalance()))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal fees = tradeFeeRepository.findAll().stream()
                .map(f -> f.getFeeAmount()).reduce(BigDecimal.ZERO, BigDecimal::add);
        assertThat(wallets.add(fees)).as("원화 총량").isEqualByComparingTo(BUYER_KRW);
    }

    private Order place(User user, OrderType type, int quantity) {
        return orderService.placeOrder(user.getId(), asset.getSymbol(), type, PRICE, BigDecimal.valueOf(quantity));
    }

    private Wallet krw(User user) {
        return walletRepository.findKrwWalletByUserId(user.getId()).orElseThrow();
    }

    private User newUser(String tag) {
        return userRepository.save(User.builder()
                .name(tag).email(tag + "@test.com").password("{noop}test-password")
                .walletAddress("0x" + tag).kycStatus(true).build());
    }

    private Wallet wallet(User user, Asset asset, BigDecimal balance) {
        return Wallet.builder().user(user).asset(asset).balance(balance).lockedBalance(BigDecimal.ZERO).build();
    }
}

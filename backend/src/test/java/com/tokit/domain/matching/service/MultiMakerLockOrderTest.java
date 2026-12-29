package com.tokit.domain.matching.service;

import com.tokit.domain.asset.entity.Asset;
import com.tokit.domain.asset.repository.AssetRepository;
import com.tokit.domain.fee.repository.TradeFeeRepository;
import com.tokit.domain.issuer.entity.Issuer;
import com.tokit.domain.issuer.repository.IssuerRepository;
import com.tokit.domain.order.entity.Order;
import com.tokit.domain.order.entity.OrderType;
import com.tokit.domain.order.repository.OrderRepository;
import com.tokit.domain.order.service.OrderService;
import com.tokit.domain.trade.repository.TradeRepository;
import com.tokit.domain.user.entity.User;
import com.tokit.domain.user.repository.UserRepository;
import com.tokit.domain.wallet.entity.Wallet;
import com.tokit.domain.wallet.repository.WalletRepository;
import com.tokit.infra.blockchain.ContractService;
import com.tokit.infra.rabbitmq.OrderEventPublisher;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 주문 하나가 여러 메이커와 체결될 때의 락 순서.
 *
 * <p>#21은 체결 한 건 안에서 두 지갑을 userId 순으로 잡게 했다. 그런데 매칭 한 번이 메이커 여럿을 거치면
 * 체결마다 새 지갑 쌍을 잡으므로, 트랜잭션 전체로는 순서가 다시 섞인다.
 *
 * <pre>
 *   종목 X: 테이커 C가 B, A 순으로 체결 → (B, C) 락 → A 대기
 *   종목 Y: A와 C가 체결               → A 락 → C 대기
 * </pre>
 *
 * <p>호가창 행도 같은 문제를 만든다. 첫 체결에서 가격대 행을 잡은 채 다음 메이커의 지갑을 기다리면,
 * 지갑을 쥐고 같은 가격대에 주문을 올리는 접수와 서로를 기다린다.
 */
@SpringBootTest
class MultiMakerLockOrderTest {

    private static final int ROUNDS = 60;
    private static final BigDecimal PRICE = BigDecimal.valueOf(1000);
    private static final BigDecimal PLENTY = BigDecimal.valueOf(100_000_000);

    @Autowired private MatchingService matchingService;
    @Autowired private OrderService orderService;
    @Autowired private OrderRepository orderRepository;
    @Autowired private TradeRepository tradeRepository;
    @Autowired private TradeFeeRepository tradeFeeRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private WalletRepository walletRepository;
    @Autowired private AssetRepository assetRepository;
    @Autowired private IssuerRepository issuerRepository;

    @MockitoBean private ContractService contractService;
    /** 매칭 시점을 테스트가 정한다. */
    @MockitoBean private OrderEventPublisher orderEventPublisher;

    private Asset assetX;
    private Asset assetY;
    private User a;
    private User b;
    private User c;

    @BeforeEach
    void setUp() {
        cleanUp();
        String uid = UUID.randomUUID().toString().substring(0, 8);
        Issuer issuer = issuerRepository.save(Issuer.builder()
                .companyName("Multi Maker Issuer").bizRegNo("mm-" + uid).build());
        assetX = newAsset(issuer, "MMX-" + uid);
        assetY = newAsset(issuer, "MMY-" + uid);
        // userId는 a < b < c 순으로 커진다.
        a = newUser("mm-a-" + uid);
        b = newUser("mm-b-" + uid);
        c = newUser("mm-c-" + uid);
        for (User u : List.of(a, b, c)) {
            walletRepository.save(wallet(u, null));
            walletRepository.save(wallet(u, assetX));
            walletRepository.save(wallet(u, assetY));
        }
    }

    @AfterEach
    void cleanUp() {
        tradeFeeRepository.deleteAll();
        tradeRepository.deleteAll();
        orderRepository.deleteAll();
        walletRepository.deleteAll();
    }

    @Test
    @DisplayName("교착: 메이커 여럿을 거치는 매칭과 다른 종목의 매칭이 겹쳐도 교착이 생기지 않는다.")
    void sweepingMakersMustNotDeadlockWithAnotherSymbol() throws Exception {
        ConcurrentLinkedQueue<Exception> failures = new ConcurrentLinkedQueue<>();
        for (int i = 0; i < ROUNDS; i++) {
            place(b, assetX, OrderType.SELL, 1);
            place(a, assetX, OrderType.SELL, 1);
            Order sweep = place(c, assetX, OrderType.BUY, 2);
            place(a, assetY, OrderType.SELL, 1);
            Order other = place(c, assetY, OrderType.BUY, 1);

            race(failures, () -> matchingService.matchOrder(sweep), () -> matchingService.matchOrder(other));
        }
        assertThat(failures).as("%d회 중 실패 %d건", ROUNDS, failures.size()).isEmpty();
        assertThat(tradeRepository.count()).isEqualTo(ROUNDS * 3L);
    }

    @Test
    @DisplayName("교착: 메이커 여럿을 거치는 매칭과 같은 가격대의 주문 접수가 겹쳐도 교착이 생기지 않는다.")
    void sweepingMakersMustNotDeadlockWithOrderPlacement() throws Exception {
        ConcurrentLinkedQueue<Exception> failures = new ConcurrentLinkedQueue<>();
        for (int i = 0; i < ROUNDS; i++) {
            place(b, assetX, OrderType.SELL, 1);
            place(a, assetX, OrderType.SELL, 1);
            Order sweep = place(c, assetX, OrderType.BUY, 2);

            Order[] placed = new Order[1];
            race(failures, () -> matchingService.matchOrder(sweep),
                    () -> placed[0] = place(a, assetX, OrderType.SELL, 1));
            // 다음 회차의 메이커 순서를 흔들지 않도록 남은 주문을 치운다.
            if (placed[0] != null) {
                orderService.cancelOrder(placed[0].getId(), a.getId());
            }
        }
        assertThat(failures).as("%d회 중 실패 %d건", ROUNDS, failures.size()).isEmpty();
        assertThat(tradeRepository.count()).isEqualTo(ROUNDS * 2L);
    }

    private void race(ConcurrentLinkedQueue<Exception> failures, Runnable first, Runnable second) throws Exception {
        CyclicBarrier barrier = new CyclicBarrier(2);
        CompletableFuture.allOf(run(failures, barrier, first), run(failures, barrier, second))
                .get(30, TimeUnit.SECONDS);
    }

    private CompletableFuture<Void> run(ConcurrentLinkedQueue<Exception> failures, CyclicBarrier barrier, Runnable task) {
        return CompletableFuture.runAsync(() -> {
            try {
                barrier.await();
                task.run();
            } catch (Exception e) {
                failures.add(e);
            }
        });
    }

    private Order place(User user, Asset asset, OrderType type, int quantity) {
        return orderService.placeOrder(user.getId(), asset.getSymbol(), type, PRICE, BigDecimal.valueOf(quantity));
    }

    private Asset newAsset(Issuer issuer, String symbol) {
        return assetRepository.save(Asset.builder()
                .issuer(issuer).name(symbol).symbol(symbol)
                .totalSupply(PLENTY).issuePrice(PRICE)
                .status("거래중").contractAddress("0xMultiMaker").build());
    }

    private User newUser(String tag) {
        return userRepository.save(User.builder()
                .name(tag).email(tag + "@test.com").password("{noop}test-password")
                .walletAddress("0x" + tag).kycStatus(true).build());
    }

    private Wallet wallet(User user, Asset asset) {
        return Wallet.builder().user(user).asset(asset).balance(PLENTY).lockedBalance(BigDecimal.ZERO).build();
    }
}

package com.tokit.domain.reconciliation.service;

import com.tokit.domain.asset.entity.Asset;
import com.tokit.domain.asset.repository.AssetRepository;
import com.tokit.domain.asset.service.AssetService;
import com.tokit.domain.issuer.entity.Issuer;
import com.tokit.domain.issuer.repository.IssuerRepository;
import com.tokit.domain.matching.service.MatchingService;
import com.tokit.domain.order.entity.Order;
import com.tokit.domain.order.entity.OrderType;
import com.tokit.domain.order.service.OrderService;
import com.tokit.domain.user.entity.InvestorType;
import com.tokit.domain.user.entity.User;
import com.tokit.domain.user.repository.UserRepository;
import com.tokit.domain.wallet.entity.Wallet;
import com.tokit.domain.wallet.repository.WalletRepository;
import com.tokit.domain.wallet.service.WalletService;
import com.tokit.infra.blockchain.ContractService;
import com.tokit.infra.rabbitmq.OrderEventPublisher;
import com.tokit.domain.dividend.entity.DividendPayout;
import com.tokit.domain.dividend.repository.DividendPayoutRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.batch.core.Job;
import org.springframework.batch.core.JobParametersBuilder;
import org.springframework.batch.core.launch.JobLauncher;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 원화를 움직이는 모든 경로를 거친 뒤에도 총량이 입출금 원장과 맞는지 본다 (#46).
 *
 * <p>다른 테스트가 지갑을 직접 넣고 지우므로 절대값이 아니라 시나리오 전후의 차이를 비교한다.
 */
@SpringBootTest
class KrwLedgerConservationTest {

    private static final BigDecimal PRICE = BigDecimal.valueOf(10_001); // 수수료 절사가 일어나는 가격

    @Autowired private KrwLedgerAuditService auditService;
    @Autowired private WalletService walletService;
    @Autowired private OrderService orderService;
    @Autowired private MatchingService matchingService;
    @Autowired private AssetService assetService;
    @Autowired private UserRepository userRepository;
    @Autowired private WalletRepository walletRepository;
    @Autowired private AssetRepository assetRepository;
    @Autowired private IssuerRepository issuerRepository;
    @Autowired private DividendPayoutRepository dividendPayoutRepository;
    @Autowired private JobLauncher jobLauncher;
    @Autowired private Job dividendPayoutJob;

    @MockitoBean private ContractService contractService;
    @MockitoBean private OrderEventPublisher orderEventPublisher;

    private User buyer;
    private User seller;
    private Asset trading;
    private Asset offering;
    private BigDecimal differenceBefore;

    @BeforeEach
    void setUp() {
        differenceBefore = auditService.audit().difference();
        String uid = UUID.randomUUID().toString().substring(0, 8);
        Issuer issuer = issuerRepository.save(Issuer.builder().companyName("Ledger Issuer").bizRegNo("kl-" + uid).build());
        trading = newAsset(issuer, "KLT-" + uid, "거래중");
        offering = newAsset(issuer, "KLO-" + uid, "청약중");
        buyer = newUser("kl-buyer-" + uid);
        seller = newUser("kl-seller-" + uid);
        walletService.openKrwWalletWithDemoGrant(buyer, BigDecimal.valueOf(1_000_000));
        walletService.openKrwWalletWithDemoGrant(seller, BigDecimal.ZERO);
        walletRepository.save(Wallet.builder().user(seller).asset(trading)
                .balance(BigDecimal.valueOf(7)).lockedBalance(BigDecimal.ZERO).build());
    }

    @Test
    @DisplayName("지급·충전·출금·체결·취소·청약·배당을 거쳐도 원화 총량은 입출금 원장과 맞는다.")
    void krwIsConservedAcrossEveryPath() throws Exception {
        walletService.depositKrw(buyer.getId(), BigDecimal.valueOf(500_000), "d1");
        walletService.withdrawKrw(buyer.getId(), BigDecimal.valueOf(120_000), "w1");
        assertBalanced("입출금");

        orderService.placeOrder(seller.getId(), trading.getSymbol(), OrderType.SELL, PRICE, BigDecimal.valueOf(3));
        Order buy = orderService.placeOrder(buyer.getId(), trading.getSymbol(), OrderType.BUY,
                PRICE.add(BigDecimal.TEN), BigDecimal.valueOf(5));
        matchingService.matchOrder(buy);
        assertBalanced("부분 체결");
        orderService.cancelOrder(buy.getId(), buyer.getId());
        assertBalanced("취소");

        assetService.subscribeAsset(offering.getSymbol(), buyer.getId(), BigDecimal.valueOf(100_010));
        assertBalanced("청약");

        DividendPayout payout = dividendPayoutRepository.save(DividendPayout.builder().asset(trading)
                .totalDividendAmount(BigDecimal.valueOf(1_000_003)).payoutDate(LocalDateTime.now()).status("PENDING").build());
        jobLauncher.run(dividendPayoutJob, new JobParametersBuilder()
                .addLong("payoutId", payout.getId()).addLong("time", System.nanoTime()).toJobParameters());
        assertThat(dividendPayoutRepository.findById(payout.getId()).orElseThrow().getStatus()).isEqualTo("COMPLETED");
        assertBalanced("배당");
    }

    @Test
    @DisplayName("원장을 거치지 않고 잔액을 늘리면 점검이 그 금액을 찾아낸다.")
    void auditDetectsUnrecordedMoney() {
        Wallet wallet = walletRepository.findKrwWalletByUserId(buyer.getId()).orElseThrow();
        wallet.updateBalance(wallet.getBalance().add(BigDecimal.valueOf(777)), wallet.getLockedBalance());
        walletRepository.save(wallet);

        assertThat(auditService.audit().difference().subtract(differenceBefore)).isEqualByComparingTo("777");

        wallet = walletRepository.findKrwWalletByUserId(buyer.getId()).orElseThrow();
        wallet.updateBalance(wallet.getBalance().subtract(BigDecimal.valueOf(777)), wallet.getLockedBalance());
        walletRepository.save(wallet);
    }

    @Test
    @DisplayName("Redis 멱등 키가 만료된 뒤 같은 키로 다시 충전해도 한 번만 반영되고, 금액이 다르면 거절한다.")
    void sameKeyIsAppliedOnce() {
        walletService.depositKrw(buyer.getId(), BigDecimal.valueOf(5_000), "same");
        walletService.depositKrw(buyer.getId(), BigDecimal.valueOf(5_000), "same");

        assertThat(walletRepository.findKrwWalletByUserId(buyer.getId()).orElseThrow().getBalance())
                .isEqualByComparingTo("1005000");
        assertThatThrownBy(() -> walletService.depositKrw(buyer.getId(), BigDecimal.valueOf(6_000), "same"))
                .hasMessageContaining("멱등성 키");
        assertBalanced("재요청");
    }

    private void assertBalanced(String step) {
        assertThat(auditService.audit().difference()).as("%s 이후 원화 총량 차이", step)
                .isEqualByComparingTo(differenceBefore);
    }

    private Asset newAsset(Issuer issuer, String symbol, String status) {
        return assetRepository.save(Asset.builder().issuer(issuer).name(symbol).symbol(symbol)
                .totalSupply(BigDecimal.valueOf(1000)).issuePrice(PRICE).status(status)
                .contractAddress("0xLedger").build());
    }

    private User newUser(String tag) {
        return userRepository.save(User.builder().name(tag).email(tag + "@test.com").password("{noop}x")
                .walletAddress("0x" + tag).kycStatus(true).investorType(InvestorType.PROFESSIONAL).build());
    }
}

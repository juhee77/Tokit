package com.tokit.domain.asset.service;

import com.tokit.domain.asset.entity.Asset;
import com.tokit.domain.asset.repository.AssetRepository;
import com.tokit.domain.asset.repository.SubscriptionRepository;
import com.tokit.domain.issuer.entity.Issuer;
import com.tokit.domain.user.entity.InvestorType;
import com.tokit.domain.user.entity.User;
import com.tokit.domain.user.repository.UserRepository;
import com.tokit.domain.wallet.entity.Wallet;
import com.tokit.domain.wallet.repository.WalletRepository;
import com.tokit.global.exception.BusinessException;
import com.tokit.infra.blockchain.ContractService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import com.tokit.global.event.PostCommitEvents;
import org.springframework.context.ApplicationEventPublisher;

import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class AssetServiceTest {

    @InjectMocks
    private AssetService assetService;

    @Mock
    private AssetRepository assetRepository;

    @Mock
    private UserRepository userRepository;

    @Mock
    private WalletRepository walletRepository;

    @Mock
    private ContractService contractService;

    @Mock
    private SubscriptionRepository subscriptionRepository;

    @Mock
    private ApplicationEventPublisher eventPublisher;

    private User kycUser;
    private User unkycUser;
    private Asset subscribingAsset;
    private Wallet krwWallet;
    private Wallet tokenWallet;

    private void setField(Object target, String fieldName, Object value) throws Exception {
        java.lang.reflect.Field field = target.getClass().getDeclaredField(fieldName);
        field.setAccessible(true);
        field.set(target, value);
    }

    @BeforeEach
    void setUp() throws Exception {
        kycUser = User.builder()
                .name("KYC Investor")
                .email("kyc@tokit.com")
                .walletAddress("0xKYC_INVESTOR_ADDRESS_01")
                .kycStatus(true)
                .investorType(InvestorType.GENERAL) // 일반투자자 (한도 1천만원)
                .build();
        setField(kycUser, "id", 1L);

        unkycUser = User.builder()
                .name("Un-KYC User")
                .email("unkyc@tokit.com")
                .walletAddress("0xUNKYC_ADDRESS_02")
                .kycStatus(false)
                .build();
        setField(unkycUser, "id", 2L);

        Issuer issuer = Issuer.builder()
                .companyName("서울랜드트러스트")
                .bizRegNo("123-45-67890")
                .build();
        setField(issuer, "id", 7L);

        subscribingAsset = Asset.builder()
                .issuer(issuer)
                .name("Teheran Building STO")
                .symbol("TEHERAN-STO")
                .contractAddress("0x5FbDB2315678afecb367f032d93F642f64180aa3")
                .totalSupply(new BigDecimal("100000"))
                .issuePrice(new BigDecimal("10000")) // 주당 1만원
                .status("청약중")
                .build();
        setField(subscribingAsset, "id", 10L);

        krwWallet = Wallet.builder()
                .user(kycUser)
                .asset(null)
                .balance(new BigDecimal("5000000")) // 예치금 500만원
                .lockedBalance(BigDecimal.ZERO)
                .build();
        setField(krwWallet, "id", 100L);

        tokenWallet = Wallet.builder()
                .user(kycUser)
                .asset(subscribingAsset)
                .balance(BigDecimal.ZERO)
                .lockedBalance(BigDecimal.ZERO)
                .build();
        setField(tokenWallet, "id", 101L);
    }

    @Test
    @DisplayName("subscribeAsset: KYC 완료 사용자가 100만원(100주) 청약 성공 시 예치금 차감, 토큰 지급 및 온체인 전송이 수행된다.")
    void subscribeAsset_Success() {
        // Given
        BigDecimal subscribeAmount = new BigDecimal("1000000"); // 100만원 청약
        when(userRepository.findById(1L)).thenReturn(Optional.of(kycUser));
        when(assetRepository.findBySymbolForUpdate("TEHERAN-STO")).thenReturn(Optional.of(subscribingAsset));
        when(subscriptionRepository.sumTokenQuantityByAsset(10L)).thenReturn(BigDecimal.ZERO);
        when(walletRepository.findKrwWalletByUserIdWithPessimisticLock(1L)).thenReturn(Optional.of(krwWallet));
        when(walletRepository.findAssetWalletByUserIdAndAssetIdWithPessimisticLock(1L, 10L)).thenReturn(Optional.of(tokenWallet));
        when(subscriptionRepository.sumAmountByUserAndIssuer(1L, 7L)).thenReturn(BigDecimal.ZERO);
        when(subscriptionRepository.sumAmountByUserSince(eq(1L), any(LocalDateTime.class))).thenReturn(BigDecimal.ZERO);

        // When
        assetService.subscribeAsset("TEHERAN-STO", 1L, subscribeAmount);

        // Then
        // 1. 원화 예치금 500만 -> 400만 원 차감
        assertThat(krwWallet.getBalance().stripTrailingZeros()).isEqualTo(new BigDecimal("4000000").stripTrailingZeros());

        // 2. 토큰 100주 (100만원 / 1만원) 지급
        assertThat(tokenWallet.getBalance().stripTrailingZeros()).isEqualTo(new BigDecimal("100").stripTrailingZeros());

        // 3. 온체인 배정은 트랜잭션 안에서 실행하지 않고 커밋 이후로 미룬다.
        verify(contractService, never()).handleTransferByPartition(any(), any(), any(), any(), any(), any());
        verify(eventPublisher, times(1)).publishEvent(new PostCommitEvents.SubscriptionAllocated(
                "0x5FbDB2315678afecb367f032d93F642f64180aa3", "TEHERAN-STO", kycUser.getWalletAddress(), new BigDecimal("100.0000")));
    }

    @Test
    @DisplayName("subscribeAsset: 누적 배정 수량과 신청 수량의 합이 총 발행량을 넘으면 예외가 발생한다.")
    void subscribeAsset_TotalSupplyExceeded_ThrowsException() {
        when(userRepository.findById(1L)).thenReturn(Optional.of(kycUser));
        when(assetRepository.findBySymbolForUpdate("TEHERAN-STO")).thenReturn(Optional.of(subscribingAsset));
        // 총 발행량 100,000주 중 99,950주가 이미 배정됨 → 잔여 50주
        when(subscriptionRepository.sumTokenQuantityByAsset(10L)).thenReturn(new BigDecimal("99950"));

        // 100주(100만 원) 청약
        assertThatThrownBy(() -> assetService.subscribeAsset("TEHERAN-STO", 1L, new BigDecimal("1000000")))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("총 발행량");

        assertThat(krwWallet.getBalance()).isEqualByComparingTo("5000000");
        verify(subscriptionRepository, never()).save(any());
        verify(eventPublisher, never()).publishEvent(any(Object.class));
    }

    @Test
    @DisplayName("onSubscriptionAllocated: 커밋 후 투자자 지갑으로 온체인 배정을 실행하고, 실패해도 예외를 전파하지 않는다.")
    void onSubscriptionAllocated_TransfersOnChain() {
        PostCommitEvents.SubscriptionAllocated event = new PostCommitEvents.SubscriptionAllocated(
                "0x5FbDB2315678afecb367f032d93F642f64180aa3", "TEHERAN-STO", kycUser.getWalletAddress(), new BigDecimal("100.0000"));
        when(contractService.getOperatorAddress()).thenReturn("0xOPERATOR");
        doThrow(new RuntimeException("rpc down")).when(contractService)
                .handleTransferByPartition(any(), any(), any(), any(), any(), any());

        assetService.onSubscriptionAllocated(event);

        verify(contractService, times(1)).handleTransferByPartition(
                eq("0x5FbDB2315678afecb367f032d93F642f64180aa3"), // 종목의 컨트랙트 주소 (#29)
                eq("TEHERAN-STO"),
                eq("DEFAULT"),
                eq("0xOPERATOR"), // 고정 주소가 아니라 설정된 운영 지갑에서 배정한다
                eq(kycUser.getWalletAddress()),
                eq(new BigDecimal("100.0000"))
        );
    }

    @Test
    @DisplayName("subscribeAsset: KYC 미인증 사용자가 청약 시도 시 BusinessException 예외가 발생한다.")
    void subscribeAsset_KycNotCompleted_ThrowsException() {
        // Given
        when(userRepository.findById(2L)).thenReturn(Optional.of(unkycUser));

        // When & Then
        assertThatThrownBy(() -> assetService.subscribeAsset("TEHERAN-STO", 2L, new BigDecimal("100000")))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("KYC 신원인증이 완료되지 않은 사용자입니다.");
    }

    @Test
    @DisplayName("subscribeAsset: 동일 발행인 누적 청약이 한도(1,000만 원)를 넘으면 예외가 발생한다.")
    void subscribeAsset_PerIssuerLimitExceeded_ThrowsException() {
        // Given: 같은 발행인의 다른 종목으로 이미 900만원을 청약해 둔 상태.
        // 종목별 잔고만 보던 예전 검증은 이 경우를 통과시켰습니다.
        when(userRepository.findById(1L)).thenReturn(Optional.of(kycUser));
        when(assetRepository.findBySymbolForUpdate("TEHERAN-STO")).thenReturn(Optional.of(subscribingAsset));
        when(subscriptionRepository.sumTokenQuantityByAsset(10L)).thenReturn(BigDecimal.ZERO);
        when(walletRepository.findKrwWalletByUserIdWithPessimisticLock(1L)).thenReturn(Optional.of(krwWallet));
        when(walletRepository.findAssetWalletByUserIdAndAssetIdWithPessimisticLock(1L, 10L)).thenReturn(Optional.of(tokenWallet));
        when(subscriptionRepository.sumAmountByUserAndIssuer(1L, 7L)).thenReturn(new BigDecimal("9000000"));

        // When & Then: 추가 200만원 -> 누적 1,100만원으로 한도 초과
        assertThatThrownBy(() -> assetService.subscribeAsset("TEHERAN-STO", 1L, new BigDecimal("2000000")))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("동일 발행인 투자 한도를 초과");

        verify(subscriptionRepository, never()).save(any());
    }

    @Test
    @DisplayName("subscribeAsset: 발행인별 한도 내라도 연간 누적(2,000만 원)을 넘으면 예외가 발생한다.")
    void subscribeAsset_AnnualLimitExceeded_ThrowsException() {
        // Given: 이 발행인에게는 100만원만 청약했지만, 1년간 다른 발행인 포함 총 1,950만원을 청약한 상태
        when(userRepository.findById(1L)).thenReturn(Optional.of(kycUser));
        when(assetRepository.findBySymbolForUpdate("TEHERAN-STO")).thenReturn(Optional.of(subscribingAsset));
        when(subscriptionRepository.sumTokenQuantityByAsset(10L)).thenReturn(BigDecimal.ZERO);
        when(walletRepository.findKrwWalletByUserIdWithPessimisticLock(1L)).thenReturn(Optional.of(krwWallet));
        when(walletRepository.findAssetWalletByUserIdAndAssetIdWithPessimisticLock(1L, 10L)).thenReturn(Optional.of(tokenWallet));
        when(subscriptionRepository.sumAmountByUserAndIssuer(1L, 7L)).thenReturn(new BigDecimal("1000000"));
        when(subscriptionRepository.sumAmountByUserSince(eq(1L), any(LocalDateTime.class)))
                .thenReturn(new BigDecimal("19500000"));

        // When & Then: 추가 100만원 -> 연간 누적 2,050만원으로 한도 초과
        assertThatThrownBy(() -> assetService.subscribeAsset("TEHERAN-STO", 1L, new BigDecimal("1000000")))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("연간 누적 투자 한도를 초과");

        verify(subscriptionRepository, never()).save(any());
    }

    @Test
    @DisplayName("subscribeAsset: 전문투자자는 발행인별·연간 한도를 모두 면제받는다.")
    void subscribeAsset_ProfessionalInvestor_HasNoLimit() throws Exception {
        User professional = User.builder()
                .name("Professional Investor")
                .email("pro@tokit.com")
                .walletAddress("0xPRO_INVESTOR_ADDRESS")
                .kycStatus(true)
                .investorType(InvestorType.PROFESSIONAL)
                .build();
        setField(professional, "id", 3L);

        Wallet proKrwWallet = Wallet.builder()
                .user(professional)
                .asset(null)
                .balance(new BigDecimal("500000000"))
                .lockedBalance(BigDecimal.ZERO)
                .build();
        setField(proKrwWallet, "id", 300L);

        Wallet proTokenWallet = Wallet.builder()
                .user(professional)
                .asset(subscribingAsset)
                .balance(BigDecimal.ZERO)
                .lockedBalance(BigDecimal.ZERO)
                .build();
        setField(proTokenWallet, "id", 301L);

        when(userRepository.findById(3L)).thenReturn(Optional.of(professional));
        when(assetRepository.findBySymbolForUpdate("TEHERAN-STO")).thenReturn(Optional.of(subscribingAsset));
        when(subscriptionRepository.sumTokenQuantityByAsset(10L)).thenReturn(BigDecimal.ZERO);
        when(walletRepository.findKrwWalletByUserIdWithPessimisticLock(3L)).thenReturn(Optional.of(proKrwWallet));
        when(walletRepository.findAssetWalletByUserIdAndAssetIdWithPessimisticLock(3L, 10L)).thenReturn(Optional.of(proTokenWallet));

        // 한도가 없으므로 누적 조회 자체를 하지 않고 1억원 청약이 통과해야 합니다.
        assetService.subscribeAsset("TEHERAN-STO", 3L, new BigDecimal("100000000"));

        verify(subscriptionRepository, never()).sumAmountByUserAndIssuer(any(), any());
        verify(subscriptionRepository, never()).sumAmountByUserSince(any(), any());
        verify(subscriptionRepository, times(1)).save(any());
    }

    @Test
    @DisplayName("subscribeAsset: 나누어떨어지지 않는 금액은 버림해 납입액보다 많은 토큰을 배정하지 않는다.")
    void subscribeAsset_RoundsQuantityDown() throws Exception {
        setField(subscribingAsset, "issuePrice", new BigDecimal("30000"));
        when(userRepository.findById(1L)).thenReturn(Optional.of(kycUser));
        when(assetRepository.findBySymbolForUpdate("TEHERAN-STO")).thenReturn(Optional.of(subscribingAsset));
        when(subscriptionRepository.sumTokenQuantityByAsset(10L)).thenReturn(BigDecimal.ZERO);
        when(walletRepository.findKrwWalletByUserIdWithPessimisticLock(1L)).thenReturn(Optional.of(krwWallet));
        when(walletRepository.findAssetWalletByUserIdAndAssetIdWithPessimisticLock(1L, 10L)).thenReturn(Optional.of(tokenWallet));
        when(subscriptionRepository.sumAmountByUserAndIssuer(1L, 7L)).thenReturn(BigDecimal.ZERO);
        when(subscriptionRepository.sumAmountByUserSince(eq(1L), any(LocalDateTime.class))).thenReturn(BigDecimal.ZERO);

        assetService.subscribeAsset("TEHERAN-STO", 1L, new BigDecimal("200000")); // 6.66666...

        assertThat(tokenWallet.getBalance()).isEqualByComparingTo("6.6666");
    }

    @Test
    @DisplayName("subscribeAsset: 토큰이 한 단위도 배정되지 않는 금액은 돈을 받지 않고 거절한다.")
    void subscribeAsset_AmountBelowOneUnit_Rejected() throws Exception {
        setField(subscribingAsset, "issuePrice", new BigDecimal("100000000"));
        when(userRepository.findById(1L)).thenReturn(Optional.of(kycUser));
        when(assetRepository.findBySymbolForUpdate("TEHERAN-STO")).thenReturn(Optional.of(subscribingAsset));

        assertThatThrownBy(() -> assetService.subscribeAsset("TEHERAN-STO", 1L, new BigDecimal("5000")))
                .isInstanceOf(BusinessException.class);
        assertThat(krwWallet.getBalance()).isEqualByComparingTo("5000000");
    }
}

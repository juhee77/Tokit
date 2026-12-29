package com.tokit.domain.dividend.service;

import com.tokit.domain.asset.entity.Asset;
import com.tokit.domain.asset.repository.AssetRepository;
import com.tokit.domain.dividend.repository.DividendPayoutRepository;
import com.tokit.domain.issuer.entity.Issuer;
import com.tokit.domain.issuer.repository.IssuerRepository;
import com.tokit.infra.blockchain.ContractService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.batch.core.Job;
import org.springframework.batch.core.JobExecution;
import org.springframework.batch.core.JobParameters;
import org.springframework.batch.core.launch.JobLauncher;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 배당 배치는 배당 등록이 커밋된 뒤에 시작되어야 한다.
 *
 * <p>등록 트랜잭션 안에서 비동기로 배치를 띄우면, 배치 스레드가 아직 커밋되지 않은 배당 행을 찾지 못해
 * 실패한다. 이때 마감 처리도 행을 찾지 못하므로 배당은 PENDING으로 남고 아무도 지급받지 못한다.
 * 주문 이벤트의 커밋 전 소비(#19)와 같은 유형이다.
 */
@SpringBootTest
class DividendLaunchTest {

    @Autowired private DividendService dividendService;
    @Autowired private DividendPayoutRepository dividendPayoutRepository;
    @Autowired private AssetRepository assetRepository;
    @Autowired private IssuerRepository issuerRepository;
    @Autowired private PlatformTransactionManager transactionManager;

    @MockitoBean private JobLauncher jobLauncher;
    @MockitoBean private ContractService contractService;

    private Long assetId;
    private final CompletableFuture<Boolean> payoutVisibleToBatch = new CompletableFuture<>();

    @BeforeEach
    void setUp() throws Exception {
        String uid = UUID.randomUUID().toString().substring(0, 8);
        Issuer issuer = issuerRepository.save(Issuer.builder()
                .companyName("Dividend Launch Issuer").bizRegNo("dl-" + uid).build());
        assetId = assetRepository.save(Asset.builder()
                .issuer(issuer).name("Dividend Launch Asset").symbol("DL-" + uid)
                .totalSupply(BigDecimal.valueOf(1000)).issuePrice(BigDecimal.valueOf(1000))
                .status("거래중").contractAddress("0xDividendLaunch").build()).getId();

        // 배치 스레드의 시점에서 배당 행이 보이는지 기록한다.
        when(jobLauncher.run(any(Job.class), any(JobParameters.class))).thenAnswer(invocation -> {
            JobParameters params = invocation.getArgument(1);
            payoutVisibleToBatch.complete(dividendPayoutRepository.existsById(params.getLong("payoutId")));
            return mock(JobExecution.class);
        });
    }

    @Test
    @DisplayName("등록 트랜잭션이 커밋되기 전에는 배치를 띄우지 않고, 커밋 뒤에는 배치가 배당 행을 볼 수 있다.")
    void launchesOnlyAfterCommit() throws Exception {
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            dividendService.createDividendPayout(assetId, BigDecimal.valueOf(1_000_000));
            try {
                verify(jobLauncher, after(500).never()).run(any(Job.class), any(JobParameters.class));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });

        assertThat(payoutVisibleToBatch.get(10, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    @DisplayName("등록이 롤백되면 배치를 띄우지 않는다.")
    void doesNotLaunchOnRollback() throws Exception {
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            dividendService.createDividendPayout(assetId, BigDecimal.valueOf(1_000_000));
            status.setRollbackOnly();
        });

        verify(jobLauncher, after(500).never()).run(any(Job.class), any(JobParameters.class));
    }
}

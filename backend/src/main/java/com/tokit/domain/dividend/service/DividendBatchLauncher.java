package com.tokit.domain.dividend.service;

import com.tokit.global.event.PostCommitEvents;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.batch.core.Job;
import org.springframework.batch.core.JobParameters;
import org.springframework.batch.core.JobParametersBuilder;
import org.springframework.batch.core.launch.JobLauncher;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.concurrent.CompletableFuture;

/**
 * 배당 등록이 커밋된 뒤 지급 배치를 띄운다.
 *
 * <p>{@link DividendService}와 분리한 이유는 실패 기록 때문이다. 같은 클래스 안에서
 * {@code updatePayoutStatus}를 부르면 프록시를 거치지 않아 트랜잭션이 열리지 않는다.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class DividendBatchLauncher {

    private final JobLauncher jobLauncher;
    private final Job dividendPayoutJob;
    private final DividendService dividendService;

    /** 배치는 오래 걸리므로 요청 스레드를 붙잡지 않도록 별도 스레드에서 실행한다. */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onDividendRegistered(PostCommitEvents.DividendRegistered event) {
        CompletableFuture.runAsync(() -> launch(event.payoutId()));
    }

    private void launch(Long payoutId) {
        try {
            JobParameters params = new JobParametersBuilder()
                    .addLong("payoutId", payoutId)
                    .addLong("time", System.currentTimeMillis())
                    .toJobParameters();
            var execution = jobLauncher.run(dividendPayoutJob, params);
            log.info("Dividend batch for payout {} finished with status {}", payoutId, execution.getStatus());
        } catch (Exception e) {
            log.error("Failed to launch dividend batch for payout {}", payoutId, e);
            dividendService.updatePayoutStatus(payoutId, "FAILED");
        }
    }
}

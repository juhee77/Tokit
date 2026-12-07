package com.tokit.global.observability;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.EnumMap;
import java.util.Map;

/**
 * 매칭 트랜잭션의 구간별 비용을 계측한다.
 *
 * <p>"단일 종목 처리량이 낮다"는 관찰만으로는 어디를 고쳐야 하는지 알 수 없다. 매칭 결정
 * (후보 조회 + 엔진)이 비싸다면 인메모리 호가창이 효과가 있지만, 정산(지갑 락 4개 + insert 5건)이
 * 지배적이라면 매칭을 메모리로 옮겨도 상한은 거의 그대로다. 두 경우의 처방이 정반대이므로
 * 구조를 바꾸기 전에 숫자로 구분한다.
 *
 * <p>종목 락 획득({@link Phase#ASSET_LOCK})은 대기 시간이라 처리량 상한과 직접 관계가 없다.
 * 상한을 정하는 것은 락을 쥐고 있는 구간, 즉 {@code TOTAL - ASSET_LOCK}이다.
 *
 * <p>{@code tokit.profiling.matching.enabled=false}(기본값)이면 모든 메서드가 분기 하나로
 * 끝난다. 계측이 켜진 상태와 꺼진 상태의 처리량을 각각 측정해 계측 자체의 왜곡을 확인할 수 있게
 * 하기 위한 것으로, 운영 기본값은 꺼진 상태다.
 */
@Component
@Slf4j
public class MatchingPhaseProfiler {

    public enum Phase {
        /** 종목 행 배타 락 획득. 앞선 체결이 끝나기를 기다린 시간이 대부분이다. */
        ASSET_LOCK,
        /** 락 획득 후 주문 재조회. */
        ORDER_RELOAD,
        /** 체결 후보 조회(방향·가격 교차 + 가격-시간 정렬을 DB로 내린 쿼리). */
        CANDIDATE_QUERY,
        /** 매칭 엔진. 순수 계산이라 DB가 끼지 않는다. */
        MATCH_ENGINE,
        /** 체결 1건의 정산 전체({@code TradeService#saveTrade}). */
        SETTLEMENT,
        /** 정산 중 주문·종목 조회. 영속성 컨텍스트에 이미 있으면 거의 0이어야 한다. */
        SETTLE_ENTITY_LOAD,
        /** 정산 중 원화 지갑 비관적 락 2건. */
        SETTLE_KRW_WALLET_LOCK,
        /** 정산 중 토큰 지갑 비관적 락 2건. */
        SETTLE_ASSET_WALLET_LOCK,
        /** 정산 중 trades insert. */
        SETTLE_TRADE_INSERT,
        /** 정산 중 수수료 원장 insert 2건. */
        SETTLE_FEE_LEDGER,
        /** 호가창 가격대 잔량 증분 갱신. */
        ORDER_BOOK_DELTA,
        /** 주문 엔티티 save 호출. 영속 상태라 실제 UPDATE는 flush로 미뤄진다. */
        ORDER_SAVE,
        /** 본문 끝에서 강제한 flush. 쌓인 UPDATE/INSERT가 실제로 DB에 나가는 비용. */
        FLUSH,
        /** flush 이후의 커밋. 종목 락이 풀리는 지점이다. */
        COMMIT,
        /** 매칭 1건 전체(락 대기 포함, 커밋까지). */
        TOTAL
    }

    private final boolean enabled;
    private final Map<Phase, Timer> timers = new EnumMap<>(Phase.class);
    private final ThreadLocal<TransactionTrace> trace = new ThreadLocal<>();

    @PersistenceContext
    private EntityManager entityManager;

    public MatchingPhaseProfiler(MeterRegistry registry,
                                 @Value("${tokit.profiling.matching.enabled:false}") boolean enabled) {
        this.enabled = enabled;
        if (enabled) {
            for (Phase phase : Phase.values()) {
                timers.put(phase, Timer.builder("tokit.matching.phase")
                        .description("매칭 트랜잭션 구간별 소요 시간")
                        .tag("phase", phase.name())
                        .publishPercentiles(0.5, 0.95, 0.99)
                        .register(registry));
            }
            log.warn("매칭 구간 계측이 켜져 있습니다. 측정용 설정이므로 운영에서는 끄십시오.");
        }
    }

    public boolean isEnabled() {
        return enabled;
    }

    /** 구간 시작 시각. 계측이 꺼져 있으면 {@code nanoTime()}조차 읽지 않는다. */
    public long tick() {
        return enabled ? System.nanoTime() : 0L;
    }

    /** {@code since}(= {@link #tick()}의 반환값)부터 지금까지를 해당 구간에 기록한다. */
    public void record(Phase phase, long since) {
        if (!enabled) {
            return;
        }
        timers.get(phase).record(System.nanoTime() - since, java.util.concurrent.TimeUnit.NANOSECONDS);
    }

    /**
     * 매칭 트랜잭션의 시작을 표시하고, 커밋 구간을 재기 위한 동기화를 등록한다.
     *
     * <p>커밋은 메서드 본문 밖에서 일어나므로 본문 안에서는 잴 수 없다. 트랜잭션 동기화를
     * 가장 높은 우선순위로 등록해, 다른 콜백(커밋 후 브로드캐스트 등)의 비용이 커밋 구간에
     * 섞이지 않게 한다.
     */
    public void beginTransaction() {
        if (!enabled) {
            return;
        }
        TransactionTrace current = new TransactionTrace(System.nanoTime());
        trace.set(current);

        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public int getOrder() {
                return Ordered.HIGHEST_PRECEDENCE;
            }

            @Override
            public void beforeCompletion() {
                current.commitStartedAt = System.nanoTime();
            }

            @Override
            public void afterCompletion(int status) {
                if (current.commitStartedAt > 0) {
                    record(Phase.COMMIT, current.commitStartedAt);
                }
                record(Phase.TOTAL, current.startedAt);
                trace.remove();
            }
        });
    }

    /**
     * 본문 끝에서 flush를 강제해 그 비용을 {@link Phase#FLUSH}로 분리한다.
     *
     * <p>flush는 원래 커밋 직전에 일어나므로, 몇 마이크로초 앞당기는 것일 뿐 트랜잭션이 하는
     * 일과 전체 소요 시간은 달라지지 않는다. 다만 이렇게 해야 "쌓인 UPDATE를 내보내는 비용"과
     * "커밋 자체(락 해제)"를 구분할 수 있다. 계측이 꺼져 있으면 아무 일도 하지 않는다.
     */
    public void measureFlush() {
        if (!enabled) {
            return;
        }
        long started = System.nanoTime();
        entityManager.flush();
        record(Phase.FLUSH, started);
    }

    private static final class TransactionTrace {
        private final long startedAt;
        private long commitStartedAt;

        private TransactionTrace(long startedAt) {
            this.startedAt = startedAt;
        }
    }
}

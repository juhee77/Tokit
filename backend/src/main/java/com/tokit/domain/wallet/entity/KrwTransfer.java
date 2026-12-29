package com.tokit.domain.wallet.entity;

import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/** 플랫폼 밖에서 들어오거나 밖으로 나간 원화 한 건 (#46). */
@Entity
@Table(name = "krw_transfers")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class KrwTransfer {

    public enum Direction { DEPOSIT, WITHDRAWAL }

    /** 모의 입출금인지, 시연용으로 지급한 금액인지. 실제 결제를 연동하면 그 수단을 추가한다. */
    public enum Source { MOCK, DEMO_GRANT }

    /** 지갑 잔액에 반영된 것은 CONFIRMED뿐이다. 모의 입출금은 확인할 상대가 없어 곧바로 확정한다. */
    public enum Status { PENDING, CONFIRMED }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "user_id", nullable = false)
    private Long userId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private Direction direction;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private Source source;

    @Column(nullable = false, precision = 20, scale = 4)
    private BigDecimal amount;

    @Column(name = "idempotency_key")
    private String idempotencyKey;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private Status status;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    @Column(name = "confirmed_at")
    private LocalDateTime confirmedAt;

    @Builder
    private KrwTransfer(Long userId, Direction direction, Source source, BigDecimal amount, String idempotencyKey) {
        this.userId = userId;
        this.direction = direction;
        this.source = source;
        this.amount = amount;
        this.idempotencyKey = idempotencyKey;
        this.status = Status.PENDING;
        this.createdAt = LocalDateTime.now();
    }

    /** 입출금이 확인되어 지갑에 반영된다. 같은 트랜잭션에서 잔액을 함께 바꿔야 한다. */
    public KrwTransfer confirm() {
        this.status = Status.CONFIRMED;
        this.confirmedAt = LocalDateTime.now();
        return this;
    }
}

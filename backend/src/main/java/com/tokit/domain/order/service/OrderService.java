package com.tokit.domain.order.service;

import com.tokit.domain.asset.repository.AssetRepository;
import com.tokit.domain.asset.service.AssetService;
import com.tokit.domain.user.service.UserService;
import com.tokit.domain.order.entity.Order;
import com.tokit.domain.order.entity.OrderType;
import com.tokit.domain.order.repository.OrderRepository;
import com.tokit.domain.order.entity.OrderStatus;
import com.tokit.domain.user.entity.User;
import com.tokit.domain.asset.entity.Asset;
import com.tokit.domain.wallet.entity.Wallet;
import com.tokit.domain.wallet.repository.WalletRepository;
import com.tokit.domain.fee.service.FeePolicy;
import com.tokit.domain.orderbook.service.OrderBookService;
import com.tokit.global.event.PostCommitEvents;
import com.tokit.global.exception.BusinessException;
import com.tokit.global.observability.TradingMetrics;
import com.tokit.global.exception.ErrorCode;
import com.tokit.infra.rabbitmq.OrderEvent;
import com.tokit.infra.rabbitmq.OrderEventPublisher;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.math.BigDecimal;
import java.util.List;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class OrderService {

    private final OrderRepository orderRepository;
    private final UserService userService;
    private final AssetService assetService;
    private final AssetRepository assetRepository;
    private final WalletRepository walletRepository;
    private final OrderEventPublisher orderEventPublisher;
    private final TradingMetrics tradingMetrics;
    private final FeePolicy feePolicy;
    private final OrderBookService orderBookService;
    private final ApplicationEventPublisher eventPublisher;

    @Transactional
    public Order placeOrder(Long userId, String assetSymbol, OrderType orderType, BigDecimal price, BigDecimal quantity) {
        // 회원 및 자산 유효성 검증
        User user = userService.getUserById(userId);
        Asset asset = assetService.getAssetBySymbol(assetSymbol);

        // 온체인 이체는 화이트리스트(실명확인 완료) 지갑 사이에서만 허용된다. 여기서 막지 않으면
        // 원장에서는 체결되고 온체인에서는 거절되는 거래가 생긴다.
        if (!user.isKycStatus()) {
            throw new BusinessException("실명확인을 완료한 뒤 주문할 수 있습니다.", ErrorCode.KYC_REQUIRED);
        }
        if (!asset.isTradable()) {
            throw new BusinessException("현재 거래할 수 없는 종목입니다.", ErrorCode.ASSET_NOT_TRADABLE);
        }

        // 예치금 홀딩 (비관적 락)
        if (orderType == OrderType.BUY) {
            Wallet krwWallet = walletRepository.findKrwWalletByUserIdWithPessimisticLock(userId)
                    .orElseThrow(() -> new IllegalArgumentException("KRW 지갑을 찾을 수 없습니다."));
            BigDecimal totalAmount = price.multiply(quantity);
            // 체결 시점에 수수료를 걷을 수 있도록 주문 금액과 수수료를 함께 홀딩합니다.
            BigDecimal holdAmount = totalAmount.add(feePolicy.calculate(totalAmount));
            if (krwWallet.getBalance().compareTo(holdAmount) < 0) {
                throw new IllegalArgumentException("매수 주문을 위한 예치금이 부족합니다.");
            }
            krwWallet.updateBalance(krwWallet.getBalance().subtract(holdAmount), krwWallet.getLockedBalance().add(holdAmount));
        } else {
            Wallet assetWallet = walletRepository.findAssetWalletByUserIdAndAssetIdWithPessimisticLock(userId, asset.getId())
                    .orElseThrow(() -> new IllegalArgumentException("매도할 자산 지갑을 찾을 수 없습니다."));
            if (assetWallet.getBalance().compareTo(quantity) < 0) {
                throw new IllegalArgumentException("매도 주문을 위한 자산 잔고가 부족합니다.");
            }
            assetWallet.updateBalance(assetWallet.getBalance().subtract(quantity), assetWallet.getLockedBalance().add(quantity));
        }

        // 주문 생성 및 저장
        Order order = Order.builder()
                .user(user)
                .asset(asset)
                .type(orderType)
                .price(price)
                .quantity(quantity)
                .remainQty(quantity)
                .status(OrderStatus.OPEN)
                .build();
        
        orderRepository.save(order);

        // 접수 즉시 호가창에 올린다. 매칭은 비동기지만 주문은 이미 체결 대기 상태다.
        orderBookService.addOrder(order);

        // RabbitMQ 주문 등록 이벤트는 커밋 이후에 발행한다 (#19).
        // 트랜잭션 안에서 발행하면 커밋 전에 컨슈머가 먼저 소비해 "주문 없음"으로 DLQ에 빠지거나,
        // 롤백된 주문이 매칭 큐로 나간다.
        OrderEvent event = new OrderEvent(
                order.getId(),
                order.getUserId(),
                order.getAssetSymbol(),
                order.getOrderType(),
                order.getPrice(),
                order.getQuantity()
        );
        eventPublisher.publishEvent(new PostCommitEvents.OrderPlaced(event));
        tradingMetrics.recordOrderPlaced();

        return order;
    }

    /** 주문 트랜잭션이 커밋되어 DB에 주문 행이 확정된 뒤에 RabbitMQ로 발행한다 (#19). */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
    public void onOrderPlaced(PostCommitEvents.OrderPlaced event) {
        orderEventPublisher.publishOrder(event.orderEvent());
    }

    @Transactional
    public void cancelOrder(Long orderId, Long userId) {
        OrderRepository.OrderKey key = findKey(orderId);
        if (!key.getUserId().equals(userId)) {
            throw new BusinessException(ErrorCode.HANDLE_ACCESS_DENIED);
        }
        if (!cancelUnderAssetLock(orderId, key.getAssetSymbol())) {
            throw new BusinessException(ErrorCode.ORDER_ALREADY_CLOSED);
        }
    }

    /**
     * 주문이 아직 활성 상태면 취소하고 홀딩을 해제한다. (운영자 복구 경로)
     *
     * @return 취소했으면 true, 이미 체결·취소되어 해제할 홀딩이 없으면 false
     */
    @Transactional
    public boolean cancelIfActive(Long orderId) {
        return cancelUnderAssetLock(orderId, findKey(orderId).getAssetSymbol());
    }

    private OrderRepository.OrderKey findKey(Long orderId) {
        return orderRepository.findKeyById(orderId)
                .orElseThrow(() -> new BusinessException(ErrorCode.ORDER_NOT_FOUND));
    }

    /**
     * 종목 락을 잡은 <b>뒤에</b> 주문을 읽어 취소한다.
     *
     * <p>락을 잡기 전에 주문 엔티티를 읽으면, 락을 기다리는 사이 커밋된 체결이 보이지 않는다.
     * 같은 트랜잭션의 재조회는 영속성 컨텍스트에 있는 옛 엔티티를 돌려주기 때문이다. 그 잔량으로
     * 홀딩을 풀면 이미 매도자에게 지급한 돈을 매수자에게도 돌려주게 된다. 그래서 락에 필요한
     * 종목 심볼은 엔티티가 아니라 값으로만 읽는다.
     */
    private boolean cancelUnderAssetLock(Long orderId, String assetSymbol) {
        // 매칭과 동일하게 종목 행 락을 먼저 잡는다. 락 순서를 맞춰야 교착이 생기지 않는다.
        assetRepository.findBySymbolForUpdate(assetSymbol)
                .orElseThrow(() -> new BusinessException(ErrorCode.ASSET_NOT_FOUND));

        Order order = orderRepository.findById(orderId)
                .orElseThrow(() -> new BusinessException(ErrorCode.ORDER_NOT_FOUND));
        if (order.getStatus() != OrderStatus.OPEN && order.getStatus() != OrderStatus.PARTIAL) {
            return false;
        }

        // 미체결 잔량만큼 홀딩되어 있던 예치금/자산을 반환
        if (order.getOrderType() == OrderType.BUY) {
            Wallet krwWallet = walletRepository.findKrwWalletByUserIdWithPessimisticLock(order.getUserId())
                    .orElseThrow(() -> new IllegalArgumentException("KRW 지갑을 찾을 수 없습니다."));
            BigDecimal remainingAmount = order.getPrice().multiply(order.getRemainingQuantity());
            // 홀딩할 때 수수료를 포함했으므로 반환도 동일하게 수수료를 포함해야 합니다.
            BigDecimal releaseAmount = remainingAmount.add(feePolicy.calculate(remainingAmount));
            krwWallet.updateBalance(krwWallet.getBalance().add(releaseAmount), krwWallet.getLockedBalance().subtract(releaseAmount));
        } else {
            Wallet assetWallet = walletRepository.findAssetWalletByUserIdAndAssetIdWithPessimisticLock(order.getUserId(), order.getAsset().getId())
                    .orElseThrow(() -> new IllegalArgumentException("매도 자산 지갑을 찾을 수 없습니다."));
            BigDecimal releaseQuantity = order.getRemainingQuantity();
            assetWallet.updateBalance(assetWallet.getBalance().add(releaseQuantity), assetWallet.getLockedBalance().subtract(releaseQuantity));
        }

        // 취소 전 잔량을 호가창에서 덜어낸다. (cancel() 이후에는 상태만 바뀌고 잔량은 그대로다)
        orderBookService.removeRemaining(order, order.getRemainingQuantity());

        order.cancel();
        tradingMetrics.recordOrderCanceled();
        return true;
    }

    public Order getOrderById(Long id) {
        return orderRepository.findById(id)
                .orElseThrow(() -> new BusinessException(ErrorCode.ORDER_NOT_FOUND));
    }

    public List<Order> getOrdersByUser(Long userId) {
        return orderRepository.findByUser_Id(userId);
    }
}

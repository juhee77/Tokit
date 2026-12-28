package com.tokit.domain.orderbook.service;

import java.util.TreeMap;
import java.util.Map;
import com.tokit.domain.matching.engine.MatchResult;
import com.tokit.domain.order.entity.Order;
import com.tokit.domain.order.entity.OrderType;
import com.tokit.domain.orderbook.repository.OrderBookLevelRepository;
import com.tokit.infra.redis.OrderBookDto;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.List;

/**
 * 호가창 집계의 증분 갱신과 조회를 담당한다.
 *
 * <p>호가창 잔량이 변하는 지점은 셋뿐이다. 주문 접수(잔량 추가), 체결(잔량 감소),
 * 주문 취소(미체결 잔량 제거). 이 세 곳에서만 증감을 반영하면 집계는 항상 원장과 일치한다.
 *
 * <p>모든 갱신은 호출자의 트랜잭션에 참여한다. 주문·체결과 같은 트랜잭션에서 커밋되므로
 * 한쪽만 반영되는 상태가 존재하지 않는다.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class OrderBookService {

    private final OrderBookLevelRepository levelRepository;

    /** 신규 주문이 호가창에 올라간다. */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void addOrder(Order order) {
        applyDelta(order, order.getRemainingQuantity());
    }

    /**
     * 매칭 한 번의 체결 전부를 가격대별로 합쳐 한 번씩만 반영한다.
     *
     * <p>체결마다 반영하면 같은 가격대를 여러 번 갱신하고 빈 가격대 정리도 매번 실행된다.
     * 테이커는 자기 지정가에, 메이커는 자기 호가에 올라가 있다.
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void reduceFilled(Order incoming, List<MatchResult.Match> matches) {
        if (matches.isEmpty()) {
            return;
        }
        // BigDecimal은 자릿수가 다르면 같은 값도 다른 키가 되므로 비교 기반 맵을 쓴다.
        Map<BigDecimal, BigDecimal> filledByMakerPrice = new TreeMap<>();
        BigDecimal filled = BigDecimal.ZERO;
        for (MatchResult.Match match : matches) {
            filledByMakerPrice.merge(match.makerOrder().getPrice(), match.matchQuantity(), BigDecimal::add);
            filled = filled.add(match.matchQuantity());
        }

        Long assetId = incoming.getAsset().getId();
        String makerSide = matches.getFirst().makerOrder().getOrderType().name();
        filledByMakerPrice.forEach((price, quantity) ->
                levelRepository.applyDelta(assetId, makerSide, price, quantity.negate()));
        levelRepository.applyDelta(assetId, incoming.getOrderType().name(), incoming.getPrice(), filled.negate());
        levelRepository.removeEmptyLevels(assetId);
    }

    /** 취소된 주문의 미체결 잔량을 호가창에서 제거한다. */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void removeRemaining(Order order, BigDecimal remainingQuantity) {
        applyDelta(order, remainingQuantity.negate());
    }

    private void applyDelta(Order order, BigDecimal delta) {
        if (delta.signum() == 0) {
            return;
        }
        Long assetId = order.getAsset().getId();
        levelRepository.applyDelta(assetId, order.getOrderType().name(), order.getPrice(), delta);
        if (delta.signum() < 0) {
            // 잔량이 모두 소진된 가격대는 호가창에서 사라져야 한다.
            levelRepository.removeEmptyLevels(assetId);
        }
    }

    /** 상위 N호가를 읽는다. 스캔 범위가 활성 주문 수가 아니라 노출 호가 수에만 비례한다. */
    @Transactional(readOnly = true)
    public OrderBookDto getOrderBook(String symbol, int depth) {
        return new OrderBookDto(
                symbol,
                toEntries(levelRepository.findTopBids(symbol, depth)),
                toEntries(levelRepository.findTopAsks(symbol, depth)));
    }

    /**
     * 활성 주문으로부터 집계를 다시 만든다.
     *
     * <p>증분 갱신은 변경 지점을 하나라도 놓치면 그 오차가 계속 누적된다. 원장으로
     * 되돌릴 수 있는 경로를 남겨 복구와 검증에 쓴다.
     */
    @Transactional
    public void rebuild(Long assetId) {
        levelRepository.deleteByAssetId(assetId);
        levelRepository.rebuildFromOrders(assetId);
    }

    private List<OrderBookDto.OrderBookEntry> toEntries(List<Object[]> rows) {
        return rows.stream()
                .map(r -> new OrderBookDto.OrderBookEntry(
                        (BigDecimal) r[0], (BigDecimal) r[1]))
                .toList();
    }
}

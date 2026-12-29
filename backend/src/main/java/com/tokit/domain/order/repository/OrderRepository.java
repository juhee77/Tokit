package com.tokit.domain.order.repository;

import com.tokit.domain.order.entity.Order;
import com.tokit.domain.order.entity.OrderStatus;
import com.tokit.domain.order.entity.OrderType;
import com.tokit.infra.redis.OrderBookDto;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import java.math.BigDecimal;
import java.util.List;

import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import java.util.Optional;

public interface OrderRepository extends JpaRepository<Order, Long> {
    List<Order> findByUser_Id(Long userId);
    List<Order> findByAsset_Symbol(String symbol);
    List<Order> findByAsset_SymbolAndStatusIn(String symbol, List<OrderStatus> statuses);
    List<Order> findByTypeAndStatusIn(OrderType type, List<OrderStatus> statuses);
    List<Order> findByUser_IdAndTypeAndStatusIn(Long userId, OrderType type, List<OrderStatus> statuses);

    @Query("select o from Order o join fetch o.asset join fetch o.user where o.id = :id")
    Optional<Order> findByIdWithAsset(@Param("id") Long id);

    /**
     * 매수 주문과 체결 가능한 매도 주문을 가격-시간 우선순위(싼 호가, 먼저 온 주문)로 조회한다.
     *
     * <p>방향을 파라미터로 받아 CASE로 정렬하면 정렬 키가 식이 되어 인덱스 순서를 쓸 수 없고, LIMIT이
     * 있어도 교차하는 활성 주문을 모두 읽어 정렬한다. 방향마다 쿼리를 나누고 방향과 상태를 상수로 적어
     * 부분 인덱스({@code idx_orders_active_sell/buy})를 앞에서부터 LIMIT만큼만 읽게 한다.
     */
    @Query("""
            select o from Order o
            where o.asset.id = :assetId
              and o.type = com.tokit.domain.order.entity.OrderType.SELL
              and o.status in (com.tokit.domain.order.entity.OrderStatus.OPEN,
                               com.tokit.domain.order.entity.OrderStatus.PARTIAL)
              and o.price <= :price
            order by o.price asc, o.createdAt asc
            """)
    List<Order> findSellOrdersMatchableAt(@Param("assetId") Long assetId, @Param("price") BigDecimal price,
                                          Pageable pageable);

    /** 매도 주문과 체결 가능한 매수 주문을 비싼 호가, 먼저 온 주문 순서로 조회한다. */
    @Query("""
            select o from Order o
            where o.asset.id = :assetId
              and o.type = com.tokit.domain.order.entity.OrderType.BUY
              and o.status in (com.tokit.domain.order.entity.OrderStatus.OPEN,
                               com.tokit.domain.order.entity.OrderStatus.PARTIAL)
              and o.price >= :price
            order by o.price desc, o.createdAt asc
            """)
    List<Order> findBuyOrdersMatchableAt(@Param("assetId") Long assetId, @Param("price") BigDecimal price,
                                         Pageable pageable);

    /**
     * 호가창 한쪽(매수 또는 매도)을 가격대별로 집계한다.
     *
     * <p>이전에는 활성 주문 전체를 메모리로 읽어 Java에서 그룹핑·정렬한 뒤 상위 20호가만
     * 남겼다. 최종 결과가 20건인데도 읽는 행 수는 활성 주문 수에 비례해, 체결마다 수행되는
     * 이 재집계가 매칭 처리량의 상한이 되었다. 집계와 정렬, 상위 N 제한을 모두 DB로 내린다.
     */
    @Query("""
            select new com.tokit.infra.redis.OrderBookDto$OrderBookEntry(
                       o.price, sum(o.remainQty))
            from Order o
            where o.asset.symbol = :symbol
              and o.type = :type
              and o.status in :statuses
            group by o.price
            order by case when :type = com.tokit.domain.order.entity.OrderType.BUY
                          then -o.price else o.price end asc
            """)
    List<OrderBookDto.OrderBookEntry> aggregateOrderBookSide(@Param("symbol") String symbol,
                                                            @Param("type") OrderType type,
                                                            @Param("statuses") List<OrderStatus> statuses,
                                                            Pageable pageable);

    /** 엔티티를 영속성 컨텍스트에 올리지 않고 읽는 주문의 소유자와 종목. 둘 다 접수 뒤에 바뀌지 않는다. */
    interface OrderKey {
        Long getUserId();
        String getAssetSymbol();
    }

    /** 종목 락을 잡기 전에 주문 엔티티를 읽으면 락 이후에도 옛 잔량이 보이므로, 락에 필요한 값만 읽는다. */
    @Query("select o.user.id as userId, o.asset.symbol as assetSymbol from Order o where o.id = :id")
    Optional<OrderKey> findKeyById(@Param("id") Long id);
}

package com.tokit.domain.dividend.service;

import com.tokit.domain.asset.entity.Asset;
import com.tokit.domain.asset.service.AssetService;
import com.tokit.domain.dividend.entity.DividendPayout;
import com.tokit.domain.dividend.entity.DividendPayoutDetail;
import com.tokit.domain.dividend.repository.DividendPayoutDetailRepository;
import com.tokit.domain.dividend.repository.DividendPayoutRepository;
import com.tokit.global.event.PostCommitEvents;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

@Service
@RequiredArgsConstructor
@Slf4j
@Transactional(readOnly = true)
public class DividendService {

    private final DividendPayoutRepository dividendPayoutRepository;
    private final DividendPayoutDetailRepository dividendPayoutDetailRepository;
    private final AssetService assetService;
    private final ApplicationEventPublisher eventPublisher;

    @Transactional
    public DividendPayout createDividendPayout(Long assetId, BigDecimal totalDividendAmount) {
        log.info("[Dividend Service] Registering dividend payout. AssetId: {}, Amount: {}", assetId, totalDividendAmount);
        Asset asset = assetService.getAssetById(assetId);

        // 1. PENDING 상태로 배당 이력 우선 등록
        DividendPayout payout = DividendPayout.builder()
                .asset(asset)
                .totalDividendAmount(totalDividendAmount)
                .payoutDate(LocalDateTime.now())
                .status("PENDING")
                .build();
        dividendPayoutRepository.save(payout);

        // 2. 지급 배치는 커밋 이후에 띄운다. 여기서 바로 띄우면 배치가 아직 커밋되지 않은
        //    배당 행을 찾지 못해 실패하고, 롤백된 배당이 지급될 수도 있다.
        eventPublisher.publishEvent(new PostCommitEvents.DividendRegistered(payout.getId()));

        return payout;
    }

    @Transactional
    public void updatePayoutStatus(Long payoutId, String status) {
        DividendPayout payout = dividendPayoutRepository.findById(payoutId).orElse(null);
        if (payout != null) {
            payout.updateStatus(status);
            dividendPayoutRepository.save(payout);
        }
    }

    public List<DividendPayout> getAllDividends() {
        return dividendPayoutRepository.findAll();
    }

    public List<DividendPayoutDetail> getDividendDetails(Long payoutId) {
        return dividendPayoutDetailRepository.findByPayout_Id(payoutId);
    }
}

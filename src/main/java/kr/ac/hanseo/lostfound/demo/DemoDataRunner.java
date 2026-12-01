package kr.ac.hanseo.lostfound.demo;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import kr.ac.hanseo.lostfound.common.config.AppProperties;
import kr.ac.hanseo.lostfound.founditem.FoundItemRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/** 습득물이 하나도 없을 때만 시연 데이터를 넣는다 (기본 데이터·보행 그래프 다음 순서). 이미 쓰던 DB는 건드리지 않는다 */
@Slf4j
@Component
@Order(3)
@RequiredArgsConstructor
public class DemoDataRunner implements ApplicationRunner {

    private final AppProperties properties;
    private final FoundItemRepository foundItemRepository;
    private final DemoDataService demoDataService;

    @Override
    public void run(ApplicationArguments args) {
        if (!properties.demoDataEnabled() || !demoDataService.available()) {
            return;
        }
        if (foundItemRepository.count() > 0) {
            log.info("[demo] 습득물이 이미 있어 시연 데이터를 넣지 않습니다 (다시 넣으려면 관리자로 POST /api/admin/demo/reset)");
            return;
        }
        try {
            demoDataService.load();
        } catch (RuntimeException e) {
            log.error("[demo] 시연 데이터를 넣지 못했습니다: {}", e.getMessage());
        }
    }
}

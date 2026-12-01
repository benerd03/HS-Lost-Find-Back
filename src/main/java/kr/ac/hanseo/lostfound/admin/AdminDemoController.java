package kr.ac.hanseo.lostfound.admin;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import kr.ac.hanseo.lostfound.common.api.ApiResponse;
import kr.ac.hanseo.lostfound.common.config.AppProperties;
import kr.ac.hanseo.lostfound.common.error.BusinessException;
import kr.ac.hanseo.lostfound.common.error.ErrorCode;
import kr.ac.hanseo.lostfound.demo.DemoDataService;
import kr.ac.hanseo.lostfound.demo.DemoDataService.DemoResult;
import lombok.RequiredArgsConstructor;

/** 시연 리허설용 (운영용, 화면 없음). 시연 모드(app.demo-mode=true)에서만 동작한다 */
@RestController
@RequestMapping("/api/admin/demo")
@RequiredArgsConstructor
public class AdminDemoController {

    private final DemoDataService demoDataService;
    private final AppProperties appProperties;

    /** 습득물·분실 신고·신청·전달·알림을 지우고 data/demo의 샘플 데이터로 되돌린다 */
    @PostMapping("/reset")
    public ApiResponse<DemoResult> reset() {
        if (!appProperties.demoMode()) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "시연 모드에서만 쓸 수 있습니다.");
        }
        if (!demoDataService.available()) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "data/demo 폴더에 시연 데이터가 없습니다.");
        }
        return ApiResponse.ok(demoDataService.reset());
    }
}

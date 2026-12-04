package kr.ac.hanseo.lostfound.admin;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import kr.ac.hanseo.lostfound.admin.AdminResponses.ApproveResult;
import kr.ac.hanseo.lostfound.admin.AdminResponses.HandoverRef;
import kr.ac.hanseo.lostfound.admin.AdminResponses.RejectResult;
import kr.ac.hanseo.lostfound.claim.ClaimRequest;
import kr.ac.hanseo.lostfound.claim.ClaimRequestRepository;
import kr.ac.hanseo.lostfound.claim.ClaimStatus;
import kr.ac.hanseo.lostfound.common.auth.SessionUser;
import kr.ac.hanseo.lostfound.common.error.BusinessException;
import kr.ac.hanseo.lostfound.common.error.ErrorCode;
import kr.ac.hanseo.lostfound.common.time.TimeProvider;
import kr.ac.hanseo.lostfound.founditem.FoundItem;
import kr.ac.hanseo.lostfound.founditem.FoundItemRepository;
import kr.ac.hanseo.lostfound.founditem.FoundItemStatus;
import kr.ac.hanseo.lostfound.handover.Handover;
import kr.ac.hanseo.lostfound.handover.HandoverRepository;
import kr.ac.hanseo.lostfound.lostitem.LostItem;
import kr.ac.hanseo.lostfound.lostitem.LostItemRepository;
import kr.ac.hanseo.lostfound.lostitem.LostItemStatus;
import kr.ac.hanseo.lostfound.notification.LinkKind;
import kr.ac.hanseo.lostfound.notification.NotificationService;
import kr.ac.hanseo.lostfound.notification.NotificationType;
import kr.ac.hanseo.lostfound.user.Admin;
import kr.ac.hanseo.lostfound.user.AdminRepository;
import lombok.RequiredArgsConstructor;

/**
 * 주인 확정·거절 (FR-05, 기획안 "트랜잭션 규칙" 1·4).
 * 학생의 신청·취소와 같은 순서로 잠근다: 습득물 행 → 그 습득물의 신청 전부 (모두 SELECT … FOR UPDATE).
 * 판단은 잠금 읽기로 가져온 최신 값으로만 한다. 일반 조회는 MySQL REPEATABLE READ에서 잠금을 기다리기 전
 * 스냅숏을 보여 주므로, 먼저 커밋된 취소·거절·확정을 놓친다 (I10).
 * 하나라도 실패하면 예외로 전체가 롤백된다.
 */
@Service
@RequiredArgsConstructor
public class AdminClaimService {

    static final String AUTO_REJECT_REASON = "다른 신청자가 주인으로 확정됨";

    private final ClaimRequestRepository claimRequestRepository;
    private final FoundItemRepository foundItemRepository;
    private final LostItemRepository lostItemRepository;
    private final HandoverRepository handoverRepository;
    private final AdminRepository adminRepository;
    private final NotificationService notificationService;
    private final TimeProvider timeProvider;

    /**
     * 1. 습득물 행 잠금 → 그 습득물의 신청 전부 잠금
     * 2. 이미 주인이 정해졌으면(수령대기·완료이거나 APPROVED 신청이 있음) OWNER_ALREADY_CONFIRMED
     * 3. 선택한 신청이 PENDING이 아니면 CLAIM_NOT_PENDING
     * 4. 선택한 신청 APPROVED, 나머지 PENDING은 REJECTED
     * 5. 습득물 AWAITING_PICKUP  6. 전달 WAITING 생성  7. 연결된 OPEN 분실 신고 CLOSED (분실 신고 행도 잠금)
     * 8. 알림: 확정자 CLAIM_APPROVED, 거절된 사람들 CLAIM_REJECTED, 습득자 HANDOVER_STARTED
     */
    @Transactional
    public ApproveResult approve(Long claimId, SessionUser adminUser) {
        Locked locked = lock(claimId);
        FoundItem item = locked.item();
        ClaimRequest claim = locked.claim();
        if (item.getStatus() == FoundItemStatus.AWAITING_PICKUP || item.getStatus() == FoundItemStatus.CLAIMED
                || locked.claims().stream().anyMatch(c -> c.getStatus() == ClaimStatus.APPROVED)) {
            throw new BusinessException(ErrorCode.OWNER_ALREADY_CONFIRMED);
        }
        requirePending(claim);
        Admin admin = adminRepository.getReferenceById(adminUser.loginId());
        LocalDateTime now = timeProvider.now();
        String itemName = item.getItemName();

        claim.approve(admin, now);
        List<Long> rejectedIds = new ArrayList<>();
        for (ClaimRequest other : locked.claims()) {
            if (other == claim || other.getStatus() != ClaimStatus.PENDING) {
                continue;
            }
            other.reject(admin, AUTO_REJECT_REASON, now);
            rejectedIds.add(other.getId());
            notificationService.notify(other.getStudent(), NotificationType.CLAIM_REJECTED,
                    itemName + " 수령 신청이 거절됐어요", LinkKind.CLAIM, other.getId());
        }
        item.changeStatus(FoundItemStatus.AWAITING_PICKUP);
        Handover handover = handoverRepository.save(new Handover(claim));

        Long closedLostItemId = null;
        if (claim.getLostItem() != null) {
            // 분실 신고도 잠그고 최신 상태로 판단한다 (학생의 수정·찾았음과 겹쳐도 옛 값으로 덮어쓰지 않게)
            LostItem lostItem = lostItemRepository.findByIdForUpdate(claim.getLostItem().getId()).orElse(null);
            if (lostItem != null && lostItem.getStatus() == LostItemStatus.OPEN) {
                lostItem.close();
                closedLostItemId = lostItem.getId();
            }
        }

        notificationService.notify(claim.getStudent(), NotificationType.CLAIM_APPROVED,
                itemName + "의 주인으로 확정됐어요", LinkKind.HANDOVER, handover.getId());
        notificationService.notify(item.getFinder(), NotificationType.HANDOVER_STARTED,
                itemName + " 주인이 확정됐어요. 전달을 진행해 주세요", LinkKind.HANDOVER, handover.getId());

        return new ApproveResult(claim.getId(), claim.getStatus(), item.getStatus(), rejectedIds,
                new HandoverRef(handover.getId(), handover.getStatus()), closedLostItemId);
    }

    /** 거절. 같은 잠금 순서. 마지막 PENDING을 거절하면 습득물은 STORED로 돌아간다 */
    @Transactional
    public RejectResult reject(Long claimId, String reason, SessionUser adminUser) {
        Locked locked = lock(claimId);
        FoundItem item = locked.item();
        ClaimRequest claim = locked.claim();
        requirePending(claim);
        claim.reject(adminRepository.getReferenceById(adminUser.loginId()),
                reason == null || reason.isBlank() ? null : reason.trim(), timeProvider.now());
        if (item.getStatus() == FoundItemStatus.CLAIM_REQUESTED && !locked.hasPending()) {
            item.changeStatus(FoundItemStatus.STORED);
        }
        notificationService.notify(claim.getStudent(), NotificationType.CLAIM_REJECTED,
                item.getItemName() + " 수령 신청이 거절됐어요", LinkKind.CLAIM, claim.getId());
        return new RejectResult(claim.getId(), claim.getStatus(), item.getStatus());
    }

    /**
     * 신청 엔티티를 미리 읽지 않고 습득물 ID만 얻어 습득물을 잠근 뒤, 그 습득물의 신청 전부를 잠그며 읽는다.
     * 습득물이 없거나 삭제됐거나 신청이 없으면 NOT_FOUND.
     */
    private Locked lock(Long claimId) {
        Long foundItemId = claimRequestRepository.findFoundItemIdOf(claimId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        FoundItem item = foundItemRepository.findByIdForUpdate(foundItemId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        List<ClaimRequest> claims = claimRequestRepository.lockAllOfFoundItem(foundItemId);
        ClaimRequest claim = claims.stream().filter(c -> c.getId().equals(claimId)).findFirst()
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        return new Locked(item, claims, claim);
    }

    private static void requirePending(ClaimRequest claim) {
        if (claim.getStatus() != ClaimStatus.PENDING) {
            throw new BusinessException(ErrorCode.CLAIM_NOT_PENDING);
        }
    }

    /** 잠근 습득물, 그 습득물의 신청 전부(최신 값), 대상 신청 */
    private record Locked(FoundItem item, List<ClaimRequest> claims, ClaimRequest claim) {
        boolean hasPending() {
            return claims.stream().anyMatch(c -> c.getStatus() == ClaimStatus.PENDING);
        }
    }
}

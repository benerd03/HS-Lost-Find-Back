package kr.ac.hanseo.lostfound.demo;

import java.io.IOException;
import java.io.Reader;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVRecord;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import kr.ac.hanseo.lostfound.admin.AdminClaimService;
import kr.ac.hanseo.lostfound.catalog.Building;
import kr.ac.hanseo.lostfound.catalog.BuildingRepository;
import kr.ac.hanseo.lostfound.catalog.Category;
import kr.ac.hanseo.lostfound.catalog.CategoryRepository;
import kr.ac.hanseo.lostfound.claim.ClaimCreateRequest;
import kr.ac.hanseo.lostfound.claim.ClaimRequestRepository;
import kr.ac.hanseo.lostfound.claim.ClaimService;
import kr.ac.hanseo.lostfound.common.auth.Role;
import kr.ac.hanseo.lostfound.common.auth.SessionUser;
import kr.ac.hanseo.lostfound.common.config.AppProperties;
import kr.ac.hanseo.lostfound.common.file.ImageStorage;
import kr.ac.hanseo.lostfound.common.seed.SeedDataRunner;
import kr.ac.hanseo.lostfound.common.time.TimeProvider;
import kr.ac.hanseo.lostfound.common.tx.AfterTransaction;
import kr.ac.hanseo.lostfound.founditem.FoundItem;
import kr.ac.hanseo.lostfound.founditem.FoundItemRepository;
import kr.ac.hanseo.lostfound.handover.HandoverRepository;
import kr.ac.hanseo.lostfound.handover.HandoverService;
import kr.ac.hanseo.lostfound.lostitem.LostItemRepository;
import kr.ac.hanseo.lostfound.notification.NotificationRepository;
import kr.ac.hanseo.lostfound.user.Admin;
import kr.ac.hanseo.lostfound.user.AdminRepository;
import kr.ac.hanseo.lostfound.user.Student;
import kr.ac.hanseo.lostfound.user.StudentRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 시연용 샘플 데이터 (data/demo). 시연 시나리오는 docs/DEMO_SCENARIO.md.
 * - students.csv: 시연 학생 (없으면 만들고, 비밀번호는 test1234)
 * - found_items.csv: 습득물. 습득 일시는 "오늘 기준 며칠 전 + 시각"이라 언제 넣어도 최근 물건이 된다
 * - claims.csv: 미리 만들어 둘 신청. PENDING은 신청만, COMPLETED는 확정 → 받았어요까지 진행
 * 신청·확정·받았어요는 실제 서비스 코드를 그대로 거치므로 상태 전이와 알림이 실제와 같다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DemoDataService {

    public static final String DIR = "demo";
    public static final String PASSWORD = SeedDataRunner.TEST_PASSWORD;

    private final AppProperties properties;
    private final StudentRepository studentRepository;
    private final AdminRepository adminRepository;
    private final CategoryRepository categoryRepository;
    private final BuildingRepository buildingRepository;
    private final FoundItemRepository foundItemRepository;
    private final LostItemRepository lostItemRepository;
    private final ClaimRequestRepository claimRequestRepository;
    private final HandoverRepository handoverRepository;
    private final NotificationRepository notificationRepository;
    private final ClaimService claimService;
    private final AdminClaimService adminClaimService;
    private final HandoverService handoverService;
    private final ImageStorage imageStorage;
    private final PasswordEncoder passwordEncoder;
    private final TimeProvider timeProvider;

    public record DemoResult(int students, int foundItems, int claims) {
    }

    public boolean available() {
        return Files.exists(dir().resolve("found_items.csv"));
    }

    /** 습득물·분실 신고·신청·전달·알림을 모두 지우고 샘플 데이터를 다시 넣는다 (학생·관리자·건물은 남김) */
    @Transactional
    public DemoResult reset() {
        List<String> images = foundItemRepository.findAll().stream().map(FoundItem::getImagePath).toList();
        notificationRepository.deleteAllInBatch();
        handoverRepository.deleteAllInBatch();
        claimRequestRepository.deleteAllInBatch();
        lostItemRepository.deleteAllInBatch();
        foundItemRepository.deleteAllInBatch();
        AfterTransaction.onCommit(() -> images.forEach(imageStorage::delete));
        return load();
    }

    @Transactional
    public DemoResult load() {
        int students = loadStudents();
        Map<String, FoundItem> items = loadFoundItems();
        int claims = loadClaims(items);
        log.info("[demo] 시연 데이터: 학생 {}명 추가, 습득물 {}개, 신청 {}건", students, items.size(), claims);
        return new DemoResult(students, items.size(), claims);
    }

    private int loadStudents() {
        int added = 0;
        String hash = passwordEncoder.encode(PASSWORD);
        for (CSVRecord r : read("students.csv")) {
            String id = r.get("student_id");
            if (!studentRepository.existsById(id)) {
                studentRepository.save(new Student(id, hash, r.get("name"), r.get("department"), r.get("phone")));
                added++;
            }
        }
        return added;
    }

    private Map<String, FoundItem> loadFoundItems() {
        Map<String, Category> categories = new HashMap<>();
        categoryRepository.findAll().forEach(c -> categories.put(c.getName(), c));
        Map<String, Building> buildings = new HashMap<>();
        buildingRepository.findAll().forEach(b -> buildings.put(b.getCode(), b));
        LocalDateTime now = timeProvider.now();

        Map<String, FoundItem> items = new HashMap<>();
        List<String> stored = new ArrayList<>();
        AfterTransaction.onRollback(() -> stored.forEach(imageStorage::delete));
        // 목록이 최신 등록순이므로 CSV를 거꾸로 넣어, CSV 첫 줄(에어팟 프로)이 홈 "최근 등록된 습득물" 맨 앞에 오게 한다
        List<CSVRecord> rows = new ArrayList<>(read("found_items.csv"));
        java.util.Collections.reverse(rows);
        for (CSVRecord r : rows) {
            Category category = require(categories.get(r.get("category")), "category", r);
            Building building = require(buildings.get(r.get("building_code")), "building_code", r);
            Student finder = require(studentRepository.findById(r.get("finder_student_id")).orElse(null),
                    "finder_student_id", r);
            LocalDateTime foundAt = now.toLocalDate().minusDays(Long.parseLong(r.get("days_ago")))
                    .atTime(LocalTime.parse(r.get("time")));
            if (foundAt.isAfter(now)) {
                foundAt = now.minusMinutes(10);
            }
            String imageUrl = imageStorage.storeFile(dir().resolve("images").resolve(r.get("image")));
            stored.add(imageUrl);
            FoundItem item = foundItemRepository.save(new FoundItem(finder, category, r.get("item_name"), foundAt,
                    building, blankToNull(r.get("location_detail")), blankToNull(r.get("description")), imageUrl));
            items.put(r.get("key"), item);
        }
        foundItemRepository.flush();
        return items;
    }

    private int loadClaims(Map<String, FoundItem> items) {
        Path file = dir().resolve("claims.csv");
        if (!Files.exists(file)) {
            return 0;
        }
        Admin admin = adminRepository.findAll().stream().findFirst()
                .orElseThrow(() -> new IllegalStateException("관리자 계정이 없어 시연용 확정을 만들 수 없습니다"));
        SessionUser adminUser = new SessionUser(admin.getAdminId(), admin.getName(), Role.ADMIN, admin.getDepartment());
        int count = 0;
        for (CSVRecord r : read("claims.csv")) {
            FoundItem item = require(items.get(r.get("found_item_key")), "found_item_key", r);
            Student student = require(studentRepository.findById(r.get("student_id")).orElse(null), "student_id", r);
            SessionUser claimant = new SessionUser(student.getStudentId(), student.getName(), Role.STUDENT,
                    student.getDepartment());
            var claim = claimService.create(item.getId(), new ClaimCreateRequest(r.get("ownership_evidence"), null),
                    claimant);
            if ("COMPLETED".equalsIgnoreCase(r.get("result"))) {
                var approved = adminClaimService.approve(claim.claimId(), adminUser);
                handoverService.receive(approved.handover().handoverId(), claimant);
            }
            count++;
        }
        return count;
    }

    private List<CSVRecord> read(String fileName) {
        Path file = dir().resolve(fileName);
        try {
            String text = Files.readString(file, StandardCharsets.UTF_8).replace("﻿", "");
            CSVFormat format = CSVFormat.DEFAULT.builder().setHeader().setSkipHeaderRecord(true).setTrim(true)
                    .setIgnoreEmptyLines(true).get();
            try (Reader reader = new StringReader(text)) {
                return format.parse(reader).getRecords();
            }
        } catch (IOException e) {
            throw new IllegalStateException("시연 데이터 파일을 읽을 수 없습니다: " + file, e);
        }
    }

    private static <T> T require(T value, String column, CSVRecord r) {
        if (value == null) {
            throw new IllegalStateException("시연 데이터 " + (r.getRecordNumber() + 1) + "행: " + column + " 값을 찾을 수 없습니다 ("
                    + r.get(column) + ")");
        }
        return value;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private Path dir() {
        return Path.of(properties.dataDir(), DIR);
    }
}

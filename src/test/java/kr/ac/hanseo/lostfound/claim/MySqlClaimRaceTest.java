package kr.ac.hanseo.lostfound.claim;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import kr.ac.hanseo.lostfound.admin.AdminClaimService;
import kr.ac.hanseo.lostfound.catalog.BuildingRepository;
import kr.ac.hanseo.lostfound.catalog.CategoryRepository;
import kr.ac.hanseo.lostfound.common.auth.Role;
import kr.ac.hanseo.lostfound.common.auth.SessionUser;
import kr.ac.hanseo.lostfound.common.seed.SeedDataRunner;

/**
 * I10: 같은 습득물에 대한 확정·거절·취소·신청이 겹칠 때, 실제 MySQL(InnoDB, REPEATABLE READ)에서
 * 한 작업만 성공하고 DB가 일관된지 확인한다. H2는 READ COMMITTED라 이 문제가 드러나지 않는다.
 *
 * <p>MYSQL_TEST_URL(빈 lostfound 스키마, db/schema.sql 실행 직후)이 있을 때만 돈다.
 * MYSQL_TEST_USER, MYSQL_TEST_PASSWORD로 계정을 준다.
 *
 * <p>결정적 경합: 첫 작업을 바깥 트랜잭션 안에서 실행해 커밋 직전에 멈추고, 두 번째 작업을 실제 HTTP로 보내
 * InnoDB에서 습득물 행 잠금을 기다리는 것(LOCK WAIT)을 확인한 뒤 첫 작업을 커밋(또는 롤백)한다.
 * 두 번째 요청은 잠금을 기다리기 전에 이미 첫 조회를 했으므로, 고치기 전에는 커밋 전 스냅숏을 보고 판단한다.
 *
 * <p>로그에는 역할(A, B, 습득자)과 상태만 남긴다. 학번·이름·세션·소유 증빙·접속 정보는 남기지 않는다.
 */
@Tag("mysql")
@EnabledIfEnvironmentVariable(named = "MYSQL_TEST_URL", matches = ".+")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MySqlClaimRaceTest {

    private static final AtomicInteger SEQ = new AtomicInteger();
    /** 다시 돌려도 학번이 겹치지 않도록 실행마다 다른 시작값 (9자리) */
    private static final int ID_BASE = 800000000 + new java.util.Random().nextInt(90_000_000);
    private static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, 1};
    private static final int STRESS_ROUNDS = Integer.parseInt(
            System.getenv().getOrDefault("MYSQL_TEST_ROUNDS", "30"));

    @DynamicPropertySource
    static void mysql(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> System.getenv("MYSQL_TEST_URL"));
        registry.add("spring.datasource.username", () -> System.getenv().getOrDefault("MYSQL_TEST_USER", "root"));
        registry.add("spring.datasource.password", () -> System.getenv().getOrDefault("MYSQL_TEST_PASSWORD", ""));
        registry.add("spring.datasource.driver-class-name", () -> "com.mysql.cj.jdbc.Driver");
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> "20");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
        registry.add("spring.jpa.properties.hibernate.jdbc.time_zone", () -> "Asia/Seoul");
    }

    @LocalServerPort int port;
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper objectMapper;
    @Autowired CategoryRepository categoryRepository;
    @Autowired BuildingRepository buildingRepository;
    @Autowired AdminClaimService adminClaimService;
    @Autowired ClaimService claimService;
    @Autowired TransactionTemplate tx;
    @Autowired JdbcTemplate jdbc;

    private final List<String> report = new ArrayList<>();
    private ExecutorService pool;

    private Http admin;
    private Http admin2;
    private Http httpA;
    private Http httpB;
    private Http httpC;
    private MockHttpSession finderSession;
    private SessionUser adminUser;
    private SessionUser userA;
    private SessionUser userB;
    private String finderId;
    private String aId;
    private String bId;
    private String cId;
    private long category;
    private long building;

    @BeforeAll
    void environment() {
        pool = Executors.newCachedThreadPool();
        report.add("MySQL " + jdbc.queryForObject("select version()", String.class)
                + ", 격리 수준 " + jdbc.queryForObject("select @@global.transaction_isolation", String.class)
                + " (세션 " + jdbc.queryForObject("select @@transaction_isolation", String.class) + ")");
    }

    @AfterAll
    void printReport() {
        pool.shutdownNow();
        System.out.println("\n===== I10 MySQL 경합 결과 =====");
        report.forEach(System.out::println);
        System.out.println("================================\n");
    }

    @BeforeEach
    void users() throws Exception {
        finderId = newId();
        aId = newId();
        bId = newId();
        cId = newId();
        for (String id : List.of(finderId, aId, bId, cId)) {
            signup(id);
        }
        finderSession = (MockHttpSession) mvc.perform(
                        org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/auth/login")
                                .contentType("application/json")
                                .content(loginJson("STUDENT", finderId, "pass1234")))
                .andExpect(status().isOk()).andReturn().getRequest().getSession(false);
        admin = Http.login(this, "ADMIN", SeedDataRunner.ADMIN_ID, SeedDataRunner.ADMIN_PASSWORD);
        admin2 = Http.login(this, "ADMIN", SeedDataRunner.ADMIN_ID, SeedDataRunner.ADMIN_PASSWORD);
        httpA = Http.login(this, "STUDENT", aId, "pass1234");
        httpB = Http.login(this, "STUDENT", bId, "pass1234");
        httpC = Http.login(this, "STUDENT", cId, "pass1234");
        adminUser = new SessionUser(SeedDataRunner.ADMIN_ID, "관리자", Role.ADMIN, "학생지원팀");
        userA = new SessionUser(aId, "A", Role.STUDENT, "학과");
        userB = new SessionUser(bId, "B", Role.STUDENT, "학과");
        category = categoryRepository.findAllByOrderBySortOrderAscIdAsc().get(0).getId();
        building = buildingRepository.findByCode("H11").orElseThrow().getId();
    }

    // ---------- 결정적 경합 (첫 작업이 커밋 직전에 멈춘 동안 두 번째 요청이 잠금을 기다림) ----------

    @Test
    void 확정이_먼저_커밋되면_취소는_409() throws Exception {
        Fixture f = itemWithClaimsAB();
        Res second = race(() -> adminClaimService.approve(f.claimA, adminUser), () -> httpA.cancel(f.claimA), true);
        log("확정 먼저 → A 취소", "200", second, f);

        assertThat(second.status).isEqualTo(409);
        assertThat(second.code).isEqualTo("CLAIM_NOT_PENDING");
        assertState(f, "APPROVED", "REJECTED", "AWAITING_PICKUP", 1);
        assertThat(notifications(f)).isEqualTo(Map.of(
                "A", Map.of("CLAIM_APPROVED", 1), "B", Map.of("CLAIM_REJECTED", 1),
                "습득자", Map.of("CLAIM_RECEIVED", 2, "HANDOVER_STARTED", 1)));
    }

    @Test
    void 취소가_먼저_커밋되면_확정은_409() throws Exception {
        Fixture f = itemWithClaimsAB();
        Res second = race(() -> claimService.cancel(f.claimA, userA), () -> admin.approve(f.claimA), true);
        log("A 취소 먼저 → A 확정", "200", second, f);

        assertThat(second.status).isEqualTo(409);
        assertThat(second.code).isEqualTo("CLAIM_NOT_PENDING");
        assertState(f, "CANCELLED", "PENDING", "CLAIM_REQUESTED", 0);
        assertThat(notifications(f)).isEqualTo(Map.of("습득자", Map.of("CLAIM_RECEIVED", 2)));
    }

    @Test
    void 관리자_둘이_같은_습득물의_다른_신청을_확정하면_하나만_성공() throws Exception {
        Fixture f = itemWithClaimsAB();
        Res second = race(() -> adminClaimService.approve(f.claimA, adminUser), () -> admin2.approve(f.claimB), true);
        log("관리자1 A 확정 먼저 → 관리자2 B 확정", "200", second, f);

        assertThat(second.status).isEqualTo(409);
        assertThat(second.code).isEqualTo("OWNER_ALREADY_CONFIRMED");
        assertState(f, "APPROVED", "REJECTED", "AWAITING_PICKUP", 1);
        assertThat(notifications(f)).isEqualTo(Map.of(
                "A", Map.of("CLAIM_APPROVED", 1), "B", Map.of("CLAIM_REJECTED", 1),
                "습득자", Map.of("CLAIM_RECEIVED", 2, "HANDOVER_STARTED", 1)));
    }

    @Test
    void 거절이_먼저면_취소는_409() throws Exception {
        Fixture f = itemWithClaimsAB();
        Res second = race(() -> adminClaimService.reject(f.claimA, "증빙 부족", adminUser),
                () -> httpA.cancel(f.claimA), true);
        log("A 거절 먼저 → A 취소", "200", second, f);

        assertThat(second.status).isEqualTo(409);
        assertThat(second.code).isEqualTo("CLAIM_NOT_PENDING");
        assertState(f, "REJECTED", "PENDING", "CLAIM_REQUESTED", 0);
        assertThat(notifications(f)).isEqualTo(Map.of(
                "A", Map.of("CLAIM_REJECTED", 1), "습득자", Map.of("CLAIM_RECEIVED", 2)));
    }

    @Test
    void 취소가_먼저면_거절은_409() throws Exception {
        Fixture f = itemWithClaimsAB();
        Res second = race(() -> claimService.cancel(f.claimA, userA), () -> admin.reject(f.claimA), true);
        log("A 취소 먼저 → A 거절", "200", second, f);

        assertThat(second.status).isEqualTo(409);
        assertThat(second.code).isEqualTo("CLAIM_NOT_PENDING");
        assertState(f, "CANCELLED", "PENDING", "CLAIM_REQUESTED", 0);
        assertThat(notifications(f)).isEqualTo(Map.of("습득자", Map.of("CLAIM_RECEIVED", 2)));
    }

    @Test
    void A와_B가_동시에_취소하면_둘_다_성공하고_습득물은_보관중() throws Exception {
        Fixture f = itemWithClaimsAB();
        Res second = race(() -> claimService.cancel(f.claimA, userA), () -> httpB.cancel(f.claimB), true);
        log("A 취소 먼저 → B 취소", "200", second, f);

        assertThat(second.status).isEqualTo(200);
        assertState(f, "CANCELLED", "CANCELLED", "STORED", 0);
    }

    @Test
    void B가_남아_있을_때_A_취소와_B_거절이_겹치면_보관중으로() throws Exception {
        Fixture f = itemWithClaimsAB();
        Res second = race(() -> claimService.cancel(f.claimA, userA), () -> admin.reject(f.claimB), true);
        log("A 취소 먼저 → B 거절", "200", second, f);

        assertThat(second.status).isEqualTo(200);
        assertState(f, "CANCELLED", "REJECTED", "STORED", 0);
    }

    @Test
    void 자동거절_대상_B가_먼저_취소하면_B는_취소로_남고_거절알림_없음() throws Exception {
        Fixture f = itemWithClaimsAB();
        Res second = race(() -> claimService.cancel(f.claimB, userB), () -> admin.approve(f.claimA), true);
        log("B 취소 먼저 → A 확정", "200", second, f);

        assertThat(second.status).isEqualTo(200);
        assertThat(second.body.at("/data/rejectedClaimIds").size()).isZero();
        assertState(f, "APPROVED", "CANCELLED", "AWAITING_PICKUP", 1);
        assertThat(notifications(f)).isEqualTo(Map.of(
                "A", Map.of("CLAIM_APPROVED", 1),
                "습득자", Map.of("CLAIM_RECEIVED", 2, "HANDOVER_STARTED", 1)));
    }

    @Test
    void 확정이_먼저면_자동거절_대상_B의_취소는_409() throws Exception {
        Fixture f = itemWithClaimsAB();
        Res second = race(() -> adminClaimService.approve(f.claimA, adminUser), () -> httpB.cancel(f.claimB), true);
        log("A 확정 먼저 → B 취소", "200", second, f);

        assertThat(second.status).isEqualTo(409);
        assertThat(second.code).isEqualTo("CLAIM_NOT_PENDING");
        assertState(f, "APPROVED", "REJECTED", "AWAITING_PICKUP", 1);
    }

    @Test
    void 새_신청이_먼저_커밋되면_확정이_함께_자동거절() throws Exception {
        Fixture f = itemWithClaimsAB();
        long[] claimC = new long[1];
        Res second = race(() -> claimC[0] = claimService.create(f.item,
                        new ClaimCreateRequest("새 신청 증빙", null),
                        new SessionUser(cId, "C", Role.STUDENT, "학과")).claimId(),
                () -> admin.approve(f.claimA), true);
        f.claimC = claimC[0];
        log("C 신청 먼저 → A 확정", "201", second, f);

        assertThat(second.status).isEqualTo(200);
        assertThat(second.body.at("/data/rejectedClaimIds").size()).isEqualTo(2);
        assertState(f, "APPROVED", "REJECTED", "AWAITING_PICKUP", 1);
        assertThat(claimStatus(f.claimC)).isEqualTo("REJECTED");
    }

    @Test
    void 확정이_먼저면_새_신청은_409() throws Exception {
        Fixture f = itemWithClaimsAB();
        Res second = race(() -> adminClaimService.approve(f.claimA, adminUser), () -> httpC.claim(f.item), true);
        log("A 확정 먼저 → C 신청", "200", second, f);

        assertThat(second.status).isEqualTo(409);
        assertThat(second.code).isEqualTo("CLAIM_CLOSED");
        assertState(f, "APPROVED", "REJECTED", "AWAITING_PICKUP", 1);
    }

    // ---------- 강제 롤백: 첫 작업이 롤백되면 두 번째 작업이 원래 상태에서 성공 ----------

    @Test
    void 확정이_롤백되면_취소가_성공하고_확정의_흔적이_없다() throws Exception {
        Fixture f = itemWithClaimsAB();
        Res second = race(() -> adminClaimService.approve(f.claimA, adminUser), () -> httpA.cancel(f.claimA), false);
        log("A 확정 롤백 → A 취소", "롤백", second, f);

        assertThat(second.status).isEqualTo(200);
        assertState(f, "CANCELLED", "PENDING", "CLAIM_REQUESTED", 0);
        assertThat(notifications(f)).isEqualTo(Map.of("습득자", Map.of("CLAIM_RECEIVED", 2)));
    }

    @Test
    void 취소가_롤백되면_확정이_성공() throws Exception {
        Fixture f = itemWithClaimsAB();
        Res second = race(() -> claimService.cancel(f.claimA, userA), () -> admin.approve(f.claimA), false);
        log("A 취소 롤백 → A 확정", "롤백", second, f);

        assertThat(second.status).isEqualTo(200);
        assertState(f, "APPROVED", "REJECTED", "AWAITING_PICKUP", 1);
    }

    // ---------- 실제 동시 요청 반복 (HTTP 두 개를 같은 순간에 보냄) ----------

    @Test
    void 반복_확정과_취소를_동시에_보내면_항상_하나만_성공() throws Exception {
        Map<String, Integer> outcomes = new TreeMap<>();
        for (int i = 0; i < STRESS_ROUNDS; i++) {
            Fixture f = itemWithClaimsAB();
            List<Res> r = together(() -> admin.approve(f.claimA), () -> httpA.cancel(f.claimA));
            Res approve = r.get(0);
            Res cancel = r.get(1);
            String key = "확정 " + approve.label() + " / 취소 " + cancel.label();
            outcomes.merge(key, 1, Integer::sum);

            assertThat(List.of(approve.status, cancel.status)).containsExactlyInAnyOrder(200, 409);
            assertThat((approve.status == 409 ? approve : cancel).code).isEqualTo("CLAIM_NOT_PENDING");
            if (approve.status == 200) {
                assertState(f, "APPROVED", "REJECTED", "AWAITING_PICKUP", 1);
            } else {
                assertState(f, "CANCELLED", "PENDING", "CLAIM_REQUESTED", 0);
            }
        }
        report.add("[반복] 확정 vs 취소 " + STRESS_ROUNDS + "회: " + outcomes);
    }

    @Test
    void 반복_두_관리자가_다른_신청을_동시에_확정하면_항상_하나만_성공() throws Exception {
        Map<String, Integer> outcomes = new TreeMap<>();
        for (int i = 0; i < STRESS_ROUNDS; i++) {
            Fixture f = itemWithClaimsAB();
            List<Res> r = together(() -> admin.approve(f.claimA), () -> admin2.approve(f.claimB));
            outcomes.merge("A 확정 " + r.get(0).label() + " / B 확정 " + r.get(1).label(), 1, Integer::sum);

            assertThat(List.of(r.get(0).status, r.get(1).status)).containsExactlyInAnyOrder(200, 409);
            assertThat((r.get(0).status == 409 ? r.get(0) : r.get(1)).code).isEqualTo("OWNER_ALREADY_CONFIRMED");
            assertThat(count("select count(*) from claim_request where found_item_id = ? and approval_status = 'APPROVED'",
                    f.item)).isEqualTo(1);
            assertThat(handovers(f)).isEqualTo(1);
        }
        report.add("[반복] 관리자 둘 확정 " + STRESS_ROUNDS + "회: " + outcomes);
    }

    @Test
    void 반복_A_B_동시_취소() throws Exception {
        Map<String, Integer> outcomes = new TreeMap<>();
        for (int i = 0; i < STRESS_ROUNDS; i++) {
            Fixture f = itemWithClaimsAB();
            List<Res> r = together(() -> httpA.cancel(f.claimA), () -> httpB.cancel(f.claimB));
            outcomes.merge("A 취소 " + r.get(0).label() + " / B 취소 " + r.get(1).label(), 1, Integer::sum);

            assertThat(r.get(0).status).isEqualTo(200);
            assertThat(r.get(1).status).isEqualTo(200);
            assertState(f, "CANCELLED", "CANCELLED", "STORED", 0);
        }
        report.add("[반복] A·B 동시 취소 " + STRESS_ROUNDS + "회: " + outcomes);
    }

    @Test
    void 반복_거절과_취소() throws Exception {
        Map<String, Integer> outcomes = new TreeMap<>();
        for (int i = 0; i < STRESS_ROUNDS; i++) {
            Fixture f = itemWithClaimsAB();
            List<Res> r = together(() -> admin.reject(f.claimA), () -> httpA.cancel(f.claimA));
            outcomes.merge("거절 " + r.get(0).label() + " / 취소 " + r.get(1).label(), 1, Integer::sum);

            assertThat(List.of(r.get(0).status, r.get(1).status)).containsExactlyInAnyOrder(200, 409);
            String expectedA = r.get(0).status == 200 ? "REJECTED" : "CANCELLED";
            assertState(f, expectedA, "PENDING", "CLAIM_REQUESTED", 0);
        }
        report.add("[반복] 거절 vs 취소 " + STRESS_ROUNDS + "회: " + outcomes);
    }

    // ---------- 경합 도구 ----------

    /**
     * first를 바깥 트랜잭션에서 실행하고 커밋 전에 멈춘다. second(HTTP)를 보내 InnoDB가 LOCK WAIT를 보이면
     * commit이 true일 때 커밋, false일 때 롤백한다. second의 응답을 돌려준다.
     */
    private Res race(Runnable first, Supplier<Res> second, boolean commit) throws Exception {
        CountDownLatch firstDone = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Future<?> firstTask = pool.submit(() -> {
            try {
                tx.executeWithoutResult(status -> {
                    first.run();
                    firstDone.countDown();
                    await(release);
                    if (!commit) {
                        status.setRollbackOnly();
                    }
                });
            } finally {
                firstDone.countDown();
            }
        });
        assertThat(firstDone.await(20, TimeUnit.SECONDS)).isTrue();
        if (firstTask.isDone()) {
            firstTask.get(); // 첫 작업이 실패했으면 여기서 예외
        }
        int waitsBefore = lockWaits();
        CompletableFuture<Res> secondTask = CompletableFuture.supplyAsync(second, pool);
        long deadline = System.currentTimeMillis() + 10_000;
        while (lockWaits() <= waitsBefore && System.currentTimeMillis() < deadline && !secondTask.isDone()) {
            Thread.sleep(20);
        }
        assertThat(secondTask.isDone()).as("두 번째 요청이 습득물 잠금을 기다려야 한다").isFalse();
        assertThat(lockWaits()).as("습득물 행 잠금 대기").isGreaterThan(waitsBefore);
        release.countDown();
        firstTask.get(20, TimeUnit.SECONDS);
        return secondTask.get(20, TimeUnit.SECONDS);
    }

    @SafeVarargs
    private List<Res> together(Supplier<Res>... calls) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Res>> futures = new ArrayList<>();
        for (Supplier<Res> call : calls) {
            futures.add(pool.submit(() -> {
                start.await();
                return call.get();
            }));
        }
        start.countDown();
        List<Res> results = new ArrayList<>();
        for (Future<Res> f : futures) {
            results.add(f.get(30, TimeUnit.SECONDS));
        }
        return results;
    }

    private int lockWaits() {
        // 습득물 행 FOR UPDATE가 실행 중(잠금 대기)인 연결 수. PK 조회는 옵티마이저 단계(statistics)에서
        // 잠금을 기다려 innodb_trx에 LOCK WAIT로 안 보일 수 있어 processlist로 센다.
        return count("""
                select count(*) from information_schema.processlist
                where command = 'Query' and info like '%from found_item%for update%' and info not like '%processlist%'""");
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(30, TimeUnit.SECONDS)) {
                throw new IllegalStateException("release 대기 시간 초과");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    // ---------- 데이터 ----------

    private static final class Fixture {
        long item;
        long claimA;
        long claimB;
        long claimC;
    }

    private Fixture itemWithClaimsAB() throws Exception {
        Fixture f = new Fixture();
        String body = mvc.perform(multipart("/api/found-items")
                        .file(new MockMultipartFile("image", "p.png", "image/png", PNG))
                        .param("itemName", "경합 테스트 물건").param("categoryId", String.valueOf(category))
                        .param("buildingId", String.valueOf(building)).param("foundAt", "2026-11-20T10:00:00")
                        .session(finderSession))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        f.item = objectMapper.readTree(body).at("/data/foundItemId").asLong();
        Res a = httpA.claim(f.item);
        Res b = httpB.claim(f.item);
        assertThat(a.status).isEqualTo(201);
        assertThat(b.status).isEqualTo(201);
        f.claimA = a.body.at("/data/claimId").asLong();
        f.claimB = b.body.at("/data/claimId").asLong();
        return f;
    }

    private void assertState(Fixture f, String a, String b, String item, int handovers) {
        assertThat(claimStatus(f.claimA)).as("A 신청").isEqualTo(a);
        assertThat(claimStatus(f.claimB)).as("B 신청").isEqualTo(b);
        assertThat(itemStatus(f.item)).as("습득물").isEqualTo(item);
        assertThat(handovers(f)).as("전달").isEqualTo(handovers);
        int pending = count("select count(*) from claim_request where found_item_id = ? and approval_status = 'PENDING'",
                f.item);
        int approved = count("select count(*) from claim_request where found_item_id = ? and approval_status = 'APPROVED'",
                f.item);
        // 불변식: 주인 확정이면 PENDING 없음, 신청중이면 PENDING 있음, 보관중이면 PENDING·APPROVED 없음
        switch (item) {
            case "AWAITING_PICKUP" -> assertThat(pending).isZero();
            case "CLAIM_REQUESTED" -> assertThat(pending).isPositive();
            case "STORED" -> assertThat(pending + approved).isZero();
            default -> { }
        }
        assertThat(approved).isLessThanOrEqualTo(1);
    }

    private String claimStatus(long claimId) {
        return jdbc.queryForObject("select approval_status from claim_request where claim_id = ?", String.class, claimId);
    }

    private String itemStatus(long itemId) {
        return jdbc.queryForObject("select status from found_item where found_item_id = ?", String.class, itemId);
    }

    private int handovers(Fixture f) {
        return count("""
                select count(*) from handover h join claim_request c on c.claim_id = h.claim_id
                where c.found_item_id = ?""", f.item);
    }

    private int count(String sql, Object... args) {
        Integer n = jdbc.queryForObject(sql, Integer.class, args);
        return n == null ? 0 : n;
    }

    /** 역할별 알림 종류·개수 (이 습득물과 그 신청·전달에 연결된 것만) */
    private Map<String, Map<String, Integer>> notifications(Fixture f) {
        Map<String, String> roles = Map.of(finderId, "습득자", aId, "A", bId, "B", cId, "C");
        Map<String, Map<String, Integer>> result = new TreeMap<>();
        jdbc.query("""
                select n.student_id, n.type, count(*) cnt from notification n
                where (n.link_kind = 'FOUND_ITEM' and n.link_id = ?)
                   or (n.link_kind = 'CLAIM' and n.link_id in (select claim_id from claim_request where found_item_id = ?))
                   or (n.link_kind = 'HANDOVER' and n.link_id in (select h.handover_id from handover h
                        join claim_request c on c.claim_id = h.claim_id where c.found_item_id = ?))
                group by n.student_id, n.type""", rs -> {
            result.computeIfAbsent(roles.getOrDefault(rs.getString(1), "기타"), k -> new TreeMap<>())
                    .put(rs.getString(2), rs.getInt(3));
        }, f.item, f.item, f.item);
        return result;
    }

    private void log(String scenario, String first, Res second, Fixture f) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("첫 작업", first);
        line.put("두 번째", second.label());
        line.put("A", claimStatus(f.claimA));
        line.put("B", claimStatus(f.claimB));
        if (f.claimC != 0) {
            line.put("C", claimStatus(f.claimC));
        }
        line.put("습득물", itemStatus(f.item));
        line.put("전달", handovers(f));
        line.put("알림", notifications(f));
        report.add("[결정적] " + scenario + ": " + line);
    }

    private void signup(String id) throws Exception {
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/auth/signup")
                        .contentType("application/json").content("""
                                {"studentId":"%s","password":"pass1234","name":"경합%s","department":"학과","phone":"010-2222-3333"}"""
                                .formatted(id, id.substring(4))))
                .andExpect(status().isCreated());
    }

    private static String loginJson(String role, String id, String password) {
        return "{\"role\":\"%s\",\"loginId\":\"%s\",\"password\":\"%s\"}".formatted(role, id, password);
    }

    private static String newId() {
        return String.valueOf(ID_BASE + SEQ.incrementAndGet());
    }

    /** 실제 HTTP 응답: 상태 코드와 에러 코드 */
    record Res(int status, String code, JsonNode body) {
        String label() {
            return code == null ? String.valueOf(status) : status + " " + code;
        }
    }

    /** 세션 쿠키를 따로 갖는 HTTP 클라이언트 (쿠키는 기록하지 않는다) */
    static final class Http {
        private final MySqlClaimRaceTest t;
        private final HttpClient client;

        private Http(MySqlClaimRaceTest t) {
            this.t = t;
            this.client = HttpClient.newBuilder().cookieHandler(new CookieManager())
                    .connectTimeout(Duration.ofSeconds(5)).build();
        }

        static Http login(MySqlClaimRaceTest t, String role, String id, String password) {
            Http http = new Http(t);
            Res res = http.send("POST", "/api/auth/login", loginJson(role, id, password));
            assertThat(res.status).isEqualTo(200);
            return http;
        }

        Res approve(long claimId) {
            return send("POST", "/api/admin/claims/" + claimId + "/approve", null);
        }

        Res reject(long claimId) {
            return send("POST", "/api/admin/claims/" + claimId + "/reject", "{\"reason\":\"증빙 부족\"}");
        }

        Res cancel(long claimId) {
            return send("PATCH", "/api/claims/" + claimId + "/cancel", null);
        }

        Res claim(long itemId) {
            return send("POST", "/api/found-items/" + itemId + "/claims", "{\"ownershipEvidence\":\"경합 테스트 증빙\"}");
        }

        private Res send(String method, String path, String json) {
            try {
                HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://localhost:" + t.port + path))
                        .timeout(Duration.ofSeconds(30))
                        .header("Content-Type", "application/json")
                        .method(method, json == null ? HttpRequest.BodyPublishers.noBody()
                                : HttpRequest.BodyPublishers.ofString(json));
                HttpResponse<String> r = client.send(b.build(), HttpResponse.BodyHandlers.ofString());
                JsonNode body = t.objectMapper.readTree(r.body());
                String code = body.path("success").asBoolean(false) ? null : body.path("code").asText(null);
                return new Res(r.statusCode(), code, body);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
    }
}

package kr.ac.hanseo.lostfound.demo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.LocalDate;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import kr.ac.hanseo.lostfound.catalog.BuildingRepository;
import kr.ac.hanseo.lostfound.catalog.CategoryRepository;
import kr.ac.hanseo.lostfound.common.seed.SeedDataRunner;

/**
 * 시연 리허설: 실제 data/(건물 좌표, 보행 그래프, data/demo 샘플)로 서버를 켜고
 * docs/DEMO_SCENARIO.md의 순서대로 기획안 시연 성공 조건 8개를 따라간다.
 * 테스트마다 /api/admin/demo/reset으로 처음 상태에서 시작한다.
 */
@SpringBootTest
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestPropertySource(properties = {"app.data-dir=data", "app.demo-data-enabled=true"})
class DemoScenarioTest {

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper objectMapper;
    @Autowired CategoryRepository categoryRepository;
    @Autowired BuildingRepository buildingRepository;

    MockHttpSession admin;
    MockHttpSession studentA;
    MockHttpSession studentB;
    MockHttpSession finder;

    @BeforeEach
    void reset() throws Exception {
        admin = login("ADMIN", SeedDataRunner.ADMIN_ID, SeedDataRunner.ADMIN_PASSWORD);
        mvc.perform(post("/api/admin/demo/reset").session(admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.foundItems").value(14))
                .andExpect(jsonPath("$.data.claims").value(2));
        studentA = login("STUDENT", "202100001", "test1234");
        studentB = login("STUDENT", "202100002", "test1234");
        finder = login("STUDENT", "202109001", "test1234");
    }

    @Test
    void 처음_상태는_습득물_14개_대기신청_1건_수령완료_1건() throws Exception {
        mvc.perform(get("/api/admin/summary").session(admin))
                .andExpect(jsonPath("$.data.counts.STORED").value(12))
                .andExpect(jsonPath("$.data.counts.CLAIM_REQUESTED").value(1))
                .andExpect(jsonPath("$.data.counts.AWAITING_PICKUP").value(0))
                .andExpect(jsonPath("$.data.counts.CLAIMED").value(1))
                .andExpect(jsonPath("$.data.total").value(14));
        mvc.perform(get("/api/admin/claims").session(admin))
                .andExpect(jsonPath("$.data", hasSize(1)))
                .andExpect(jsonPath("$.data[0].item.itemName").value("장우산"))
                .andExpect(jsonPath("$.data[0].claims[0].student.name").value("박신청"));
        mvc.perform(get("/api/admin/handovers").param("status", "DONE").session(admin))
                .andExpect(jsonPath("$.data.items[0].item.itemName").value("노트북 충전기"));
        // 사진이 실제로 열린다
        String photo = objectMapper.readTree(mvc.perform(get("/api/found-items").session(studentA))
                .andReturn().getResponse().getContentAsString()).at("/data/items/0/imageUrl").asText();
        mvc.perform(get(photo)).andExpect(status().isOk());
    }

    @Test
    void 시연_전체_흐름() throws Exception {
        long airpods = findItemId("에어팟 프로");

        // 1. A가 분실 신고 → 미리 넣어 둔 에어팟 프로가 Top 3의 1위
        long electronics = categoryRepository.findAll().stream().filter(c -> c.getName().equals("전자기기"))
                .findFirst().orElseThrow().getId();
        long humanities = buildingRepository.findByCode("H11").orElseThrow().getId();
        String lostAt = LocalDate.now().minusDays(1) + "T13:00:00";
        String lost = mvc.perform(post("/api/lost-items").session(studentA).contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"itemName":"에어팟","categoryId":%d,"lostAt":"%s","buildingId":%d,"locationDetail":"2층 강의실"}"""
                                .formatted(electronics, lostAt, humanities)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.matches[0].itemName").value("에어팟 프로"))
                .andExpect(jsonPath("$.data.matches[0].score").value(90))
                .andExpect(jsonPath("$.data.matches", hasSize(3)))
                .andReturn().getResponse().getContentAsString();
        long lostItemId = objectMapper.readTree(lost).at("/data/lostItemId").asLong();

        // 2. 검색 조건 1·2·3개 → 3건, 2건, 1건
        long wallet = categoryRepository.findAll().stream().filter(c -> c.getName().equals("지갑·카드"))
                .findFirst().orElseThrow().getId();
        long library = buildingRepository.findByCode("H07").orElseThrow().getId();
        assertThat(searchCount("keyword", "지갑")).isEqualTo(3);
        assertThat(searchCount("keyword", "지갑", "categoryId", wallet)).isEqualTo(2);
        assertThat(searchCount("keyword", "지갑", "categoryId", wallet, "buildingId", library)).isEqualTo(1);

        // 3. A(분실 신고 연결)와 B가 같은 물건에 신청
        long claimA = claim(airpods, studentA, "케이스 안쪽에 고양이 스티커와 이니셜 HE", lostItemId);
        long claimB = claim(airpods, studentB, "흰색 에어팟 프로예요", null);

        // 4. 관리자가 A 확정 → B 자동 거절, 습득자와 A에게 전달 패널
        String approved = mvc.perform(post("/api/admin/claims/{id}/approve", claimA).session(admin))
                .andExpect(jsonPath("$.data.rejectedClaimIds[0]").value(claimB))
                .andExpect(jsonPath("$.data.closedLostItemId").value(lostItemId))
                .andReturn().getResponse().getContentAsString();
        long handoverId = objectMapper.readTree(approved).at("/data/handover/handoverId").asLong();
        mvc.perform(get("/api/me/summary").session(finder))
                .andExpect(jsonPath("$.data.activeHandoverId").value(handoverId));
        mvc.perform(get("/api/me/summary").session(studentA))
                .andExpect(jsonPath("$.data.activeHandoverId").value(handoverId));

        // 5. 습득자가 인문사회관에서 "이동 가능" → A 화면에 불이 켜짐
        ready(handoverId, finder, humanities).andExpect(jsonPath("$.data.finderReady").value(true));
        mvc.perform(get("/api/handovers/{id}", handoverId).session(studentA))
                .andExpect(jsonPath("$.data.finderReady").value(true));

        // 6. A가 연암도서관에서 "이동 가능" → 두 사람에게 같은 건물 (보행 그래프)
        String placed = ready(handoverId, studentA, library)
                .andExpect(jsonPath("$.data.status").value("PLACE_SET"))
                .andExpect(jsonPath("$.data.building.method").value("WALK_GRAPH"))
                .andReturn().getResponse().getContentAsString();
        String building = objectMapper.readTree(placed).at("/data/building/name").asText();
        mvc.perform(get("/api/handovers/{id}", handoverId).session(finder))
                .andExpect(jsonPath("$.data.building.name").value(building));

        // 7. A가 받았어요 → 마이페이지와 관리자 화면에 수령완료
        mvc.perform(post("/api/handovers/{id}/receive", handoverId).session(studentA))
                .andExpect(jsonPath("$.data.status").value("DONE"));
        mvc.perform(get("/api/me/claims").session(studentA))
                .andExpect(jsonPath("$.data[0].status").value("COMPLETED"));
        mvc.perform(get("/api/admin/summary").session(admin))
                .andExpect(jsonPath("$.data.counts.CLAIMED").value(2));

        // 8. 학생 계정으로 관리자 API → 403
        mvc.perform(get("/api/admin/summary").session(studentA)).andExpect(status().isForbidden());
    }

    @Test
    void 리셋하면_시연_중에_만든_데이터가_사라지고_처음_상태로_돌아간다() throws Exception {
        long airpods = findItemId("에어팟 프로");
        claim(airpods, studentA, "x", null);

        mvc.perform(post("/api/admin/demo/reset").session(admin)).andExpect(status().isOk());

        mvc.perform(get("/api/admin/summary").session(admin))
                .andExpect(jsonPath("$.data.counts.CLAIM_REQUESTED").value(1))
                .andExpect(jsonPath("$.data.total").value(14));
        mvc.perform(get("/api/me/claims").session(studentA)).andExpect(jsonPath("$.data", hasSize(0)));
        mvc.perform(post("/api/admin/demo/reset").session(studentA)).andExpect(status().isForbidden());
    }

    // ---------- 도우미 ----------

    private long findItemId(String name) throws Exception {
        String body = mvc.perform(get("/api/found-items").param("keyword", name).session(studentA))
                .andReturn().getResponse().getContentAsString();
        return objectMapper.readTree(body).at("/data/items/0/foundItemId").asLong();
    }

    private long searchCount(Object... params) throws Exception {
        var request = get("/api/found-items").session(studentB);
        for (int i = 0; i < params.length; i += 2) {
            request.param((String) params[i], String.valueOf(params[i + 1]));
        }
        JsonNode body = objectMapper.readTree(mvc.perform(request).andReturn().getResponse().getContentAsString());
        return body.at("/data/totalCount").asLong();
    }

    private long claim(long itemId, MockHttpSession session, String evidence, Long lostItemId) throws Exception {
        var node = objectMapper.createObjectNode().put("ownershipEvidence", evidence);
        if (lostItemId != null) {
            node.put("lostItemId", lostItemId);
        }
        String body = mvc.perform(post("/api/found-items/{id}/claims", itemId).session(session)
                        .contentType(MediaType.APPLICATION_JSON).content(node.toString()))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        return objectMapper.readTree(body).at("/data/claimId").asLong();
    }

    private org.springframework.test.web.servlet.ResultActions ready(long handoverId, MockHttpSession session,
            long buildingId) throws Exception {
        return mvc.perform(post("/api/handovers/{id}/ready", handoverId).session(session)
                .contentType(MediaType.APPLICATION_JSON).content("{\"buildingId\":" + buildingId + "}"));
    }

    private MockHttpSession login(String role, String loginId, String password) throws Exception {
        return (MockHttpSession) mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"%s\",\"loginId\":\"%s\",\"password\":\"%s\"}"
                                .formatted(role, loginId, password)))
                .andExpect(status().isOk())
                .andReturn().getRequest().getSession(false);
    }
}

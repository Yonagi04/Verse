package com.yonagi.verse.modules.llm.web;

import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.common.security.UserContextHolder;
import com.yonagi.verse.common.web.GlobalExceptionHandler;
import com.yonagi.verse.modules.llm.service.routing.LlmRoutingGroupService;
import com.yonagi.verse.modules.llm.web.dto.routing.LlmRouteGroupItemRespDTO;
import com.yonagi.verse.modules.llm.web.dto.routing.LlmRouteGroupListRespDTO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class LlmRoutingGroupControllerTest {

    private LlmRoutingGroupService groupService;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        groupService = mock(LlmRoutingGroupService.class);
        LlmRoutingGroupController controller = new LlmRoutingGroupController(groupService);
        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
        UserContextHolder.set(new UserContext().setUserId(1L).setCurrentTenantId(10L).setRole("ADMIN"));
    }

    @AfterEach
    void tearDown() {
        UserContextHolder.clear();
    }

    @Test
    void listCreateUpdateDeleteGroupsReturnExpectedContractsAndSerializeSnowflakeIds() throws Exception {
        LlmRouteGroupItemRespDTO item = new LlmRouteGroupItemRespDTO();
        item.setPolicyId(900719925474099312L);
        item.setRouteAlias("auto:coding");
        item.setSlug("coding");
        item.setDisplayName("研发代码旗舰池");
        item.setEnabled(true);
        item.setDefaultStrategy("QUALITY_FIRST");
        item.setVersion(1L);
        item.setUpdatedAt("2027-01-01T20:30:15");
        item.setActiveModelCount(1);
        item.setInvalidModelCount(0);
        item.setMembers(List.of());

        LlmRouteGroupListRespDTO list = new LlmRouteGroupListRespDTO();
        list.setEntitled(true);
        list.setGlobalEnabled(true);
        list.setRoutingMasterEnabled(true);
        list.setUsedCount(1);
        list.setMaxCount(5);
        list.setGroups(List.of(item));

        when(groupService.listGroups(1L, 10L)).thenReturn(list);
        mockMvc.perform(get("/api/v1/llm-routing/groups"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("0"))
                .andExpect(jsonPath("$.data.maxCount").value(5))
                .andExpect(jsonPath("$.data.groups[0].policyId").value("900719925474099312"))
                .andExpect(jsonPath("$.data.groups[0].routeAlias").value("auto:coding"))
                .andExpect(jsonPath("$.data.groups[0].updatedAt").value("2027-01-01T20:30:15"));

        // 空 serviceIds 被 Jakarta Validation 拦截
        mockMvc.perform(post("/api/v1/llm-routing/groups/create")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "slug": "coding",
                                  "displayName": "代码池",
                                  "enabled": true,
                                  "serviceIds": [],
                                  "defaultStrategy": "BALANCED",
                                  "sessionStickinessEnabled": true,
                                  "stickinessTtlSeconds": 1800,
                                  "maxFailoverAttempts": 3,
                                  "unpricedModelPolicy": "MEDIAN_FALLBACK"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("A000001"));

        when(groupService.createGroup(eq(1L), eq(10L), any())).thenReturn(item);
        mockMvc.perform(post("/api/v1/llm-routing/groups/create")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "slug": "coding",
                                  "displayName": "研发代码旗舰池",
                                  "enabled": true,
                                  "serviceIds": ["101"],
                                  "defaultStrategy": "QUALITY_FIRST",
                                  "minQualityTier": "L3_COMPLEX",
                                  "sessionStickinessEnabled": true,
                                  "stickinessTtlSeconds": 1800,
                                  "maxFailoverAttempts": 3,
                                  "unpricedModelPolicy": "MEDIAN_FALLBACK"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("0"))
                .andExpect(jsonPath("$.data.policyId").value("900719925474099312"));

        when(groupService.updateGroup(eq(1L), eq(10L), eq(900719925474099312L), any())).thenReturn(item);
        mockMvc.perform(post("/api/v1/llm-routing/groups/900719925474099312/update")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "displayName": "研发代码旗舰池",
                                  "enabled": true,
                                  "serviceIds": ["101"],
                                  "defaultStrategy": "QUALITY_FIRST",
                                  "sessionStickinessEnabled": true,
                                  "stickinessTtlSeconds": 1800,
                                  "maxFailoverAttempts": 3,
                                  "unpricedModelPolicy": "MEDIAN_FALLBACK",
                                  "expectedVersion": 1
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("0"))
                .andExpect(jsonPath("$.data.routeAlias").value("auto:coding"));

        when(groupService.deleteGroup(1L, 10L, 900719925474099312L)).thenReturn(Boolean.TRUE);
        mockMvc.perform(post("/api/v1/llm-routing/groups/900719925474099312/delete"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("0"))
                .andExpect(jsonPath("$.data").value(true));

        // 缺少认证态返回 A000210
        UserContextHolder.clear();
        mockMvc.perform(get("/api/v1/llm-routing/groups"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("A000210"));
    }
}

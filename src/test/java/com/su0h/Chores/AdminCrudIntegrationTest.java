package com.su0h.Chores;

import com.su0h.Chores.entities.Metadata;
import com.su0h.Chores.repositories.MetadataRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:cruddb;DB_CLOSE_DELAY=-1;MODE=PostgreSQL;NON_KEYWORDS=VALUE,KEY"
})
class AdminCrudIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private MetadataRepository metadataRepository;

    @Autowired
    private MetadataBootstrapInitializer metadataBootstrapInitializer;

    private String adminToken;

    @BeforeEach
    void obtainToken() throws Exception {
        MvcResult loginResult = mockMvc.perform(post("/api/v1.0/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"TestAdminPassword123!\"}"))
                .andExpect(status().isOk())
                .andReturn();
        adminToken = AuthIntegrationTest.extractJsonField(loginResult.getResponse().getContentAsString(), "accessToken");
    }

    @Test
    void fullCrudLifecycle_swap_safeDelete_andRealDbShiftUnshift() throws Exception {
        // Initial seeded assignments rotate cleanly without unique constraint collision
        mockMvc.perform(post("/api/v1.0/task-assignments/shift")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.taskAssignments", hasSize(3)));

        mockMvc.perform(post("/api/v1.0/task-assignments/unshift")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.taskAssignments[0].taskName").value("Hain"))
                .andExpect(jsonPath("$.taskAssignments[1].taskName").value("Ligpit"))
                .andExpect(jsonPath("$.taskAssignments[2].taskName").value("Hugas"));

        // Create duplicate person -> 409
        mockMvc.perform(post("/api/v1.0/admin/persons")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"alice\"}"))
                .andExpect(status().isConflict());

        // Create new person Dana & new chore Sweep
        MvcResult danaRes = mockMvc.perform(post("/api/v1.0/admin/persons")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"  Dana  \"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.name").value("Dana"))
                .andReturn();
        long danaId = extractLongField(danaRes.getResponse().getContentAsString(), "id");

        MvcResult sweepRes = mockMvc.perform(post("/api/v1.0/admin/tasks")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Sweep\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.name").value("Sweep"))
                .andExpect(jsonPath("$.sequence").value(3))
                .andReturn();
        long sweepId = extractLongField(sweepRes.getResponse().getContentAsString(), "id");

        // Pair Dana <-> Sweep
        MvcResult assignRes = mockMvc.perform(post("/api/v1.0/admin/task-assignments")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"personId\":" + danaId + ",\"taskId\":" + sweepId + "}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.personName").value("Dana"))
                .andExpect(jsonPath("$.taskName").value("Sweep"))
                .andReturn();
        long danaAssignmentId = extractLongField(assignRes.getResponse().getContentAsString(), "id");

        // Duplicate assignment for Dana -> 409
        mockMvc.perform(post("/api/v1.0/admin/task-assignments")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"personId\":" + danaId + ",\"taskId\":" + sweepId + "}"))
                .andExpect(status().isConflict());

        // Safe delete without unassign=true -> 409
        mockMvc.perform(delete("/api/v1.0/admin/persons/" + danaId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isConflict());

        mockMvc.perform(delete("/api/v1.0/admin/tasks/" + sweepId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isConflict());

        // List assignments & swap Alice's assignment with Dana's atomically
        MvcResult listRes = mockMvc.perform(get("/api/v1.0/admin/task-assignments")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.assignments", hasSize(4)))
                .andReturn();
        long firstAssignmentId = extractLongField(listRes.getResponse().getContentAsString(), "id");

        mockMvc.perform(post("/api/v1.0/admin/task-assignments/swap")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"assignmentIdA\":" + firstAssignmentId + ",\"assignmentIdB\":" + danaAssignmentId + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.assignments[0].taskName").value("Sweep"))
                .andExpect(jsonPath("$.assignments[3].taskName").value("Hain"));

        // Reorder task Sweep to sequence 0
        mockMvc.perform(put("/api/v1.0/admin/tasks/" + sweepId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Sweep Floors\",\"sequence\":0}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("Sweep Floors"))
                .andExpect(jsonPath("$.sequence").value(0));

        // Delete Dana with unassign=true -> 204
        mockMvc.perform(delete("/api/v1.0/admin/persons/" + danaId + "?unassign=true")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isNoContent());

        // After swapping Alice <-> Dana, deleting Dana unassigned Hain; Sweep Floors is still assigned to Alice -> 409 without unassign=true
        mockMvc.perform(delete("/api/v1.0/admin/tasks/" + sweepId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isConflict());

        // Delete Sweep Floors with unassign=true -> 204 and remaining tasks re-normalized 0..2
        mockMvc.perform(delete("/api/v1.0/admin/tasks/" + sweepId + "?unassign=true")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isNoContent());

        mockMvc.perform(get("/api/v1.0/admin/tasks")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(3)))
                .andExpect(jsonPath("$[0].sequence").value(0))
                .andExpect(jsonPath("$[1].sequence").value(1))
                .andExpect(jsonPath("$[2].sequence").value(2));
    }

    @Test
    void listAssignments_isReadOnlyAndMetadataBootstrapsCleanly() throws Exception {
        // Bootstrapped on startup and idempotent on re-run
        metadataRepository.deleteAll();
        assertEquals(0, metadataRepository.count());

        metadataBootstrapInitializer.run(new DefaultApplicationArguments());
        assertTrue(metadataRepository.existsById(Metadata.Key.LAST_MODIFIED.name()));
        assertTrue(metadataRepository.existsById(Metadata.Key.LAST_UNSHIFTED.name()));

        String seededTimestamp = metadataRepository.findById(Metadata.Key.LAST_MODIFIED.name())
                .orElseThrow()
                .getValue();
        metadataBootstrapInitializer.run(new DefaultApplicationArguments());
        assertEquals(seededTimestamp, metadataRepository.findById(Metadata.Key.LAST_MODIFIED.name())
                .orElseThrow()
                .getValue());

        // Calling listAssignments twice returns identical lastModified
        MvcResult first = mockMvc.perform(get("/api/v1.0/admin/task-assignments")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.lastModified").isNotEmpty())
                .andReturn();
        MvcResult second = mockMvc.perform(get("/api/v1.0/admin/task-assignments")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andReturn();
        String lm1 = AuthIntegrationTest.extractJsonField(first.getResponse().getContentAsString(), "lastModified");
        String lm2 = AuthIntegrationTest.extractJsonField(second.getResponse().getContentAsString(), "lastModified");
        assertEquals(lm1, lm2);

        // Removing LAST_MODIFIED row must NOT trigger a write inside read-only listAssignments
        metadataRepository.deleteById(Metadata.Key.LAST_MODIFIED.name());
        assertFalse(metadataRepository.existsById(Metadata.Key.LAST_MODIFIED.name()));

        mockMvc.perform(get("/api/v1.0/admin/task-assignments")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.lastModified").doesNotExist());

        assertFalse(metadataRepository.existsById(Metadata.Key.LAST_MODIFIED.name()));

        // Re-seed so subsequent tests see normal state
        metadataBootstrapInitializer.run(new DefaultApplicationArguments());
    }

    private static long extractLongField(String json, String fieldName) {
        Pattern p = Pattern.compile("\"" + Pattern.quote(fieldName) + "\"\\s*:\\s*(\\d+)");
        Matcher m = p.matcher(json);
        assertTrue(m.find(), "Expected numeric JSON field '" + fieldName + "' in " + json);
        return Long.parseLong(m.group(1));
    }
}

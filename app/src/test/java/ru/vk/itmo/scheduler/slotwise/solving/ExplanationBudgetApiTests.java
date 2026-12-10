package ru.vk.itmo.scheduler.slotwise.solving;

import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import ru.vk.itmo.scheduler.slotwise.ApiTestSupport;
import ru.vk.itmo.scheduler.slotwise.TestcontainersConfiguration;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = "slotwise.solving.explanation-budget-ms=0")
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class ExplanationBudgetApiTests {
    @Autowired
    MockMvc mvc;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    PasswordEncoder passwordEncoder;

    @Test
    void marksEveryUnassignedEventWhenTheBudgetRunsOutBeforeCheckingIt() throws Exception {
        var api = new ApiTestSupport(mvc, jdbc, passwordEncoder);
        var f = new SessionFixture(api, jdbc);
        var organizer = api.login(f.organizer);
        f.needsEquipment(f.consultation(true), "Проектор");
        f.needsEquipment(f.consultation(true), "Экран");

        var started = mvc.perform(post(f.path("solve")).cookie(organizer).with(api.xsrf())
                        .contentType(MediaType.APPLICATION_JSON).content("""
                                {"expectedInputVersion":0,"algorithm":"GREEDY","timeLimitSeconds":1,"seed":7}
                                """))
                .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();
        Number job = JsonPath.read(started, "$.id");
        Number variant = null;
        for (int attempt = 0; attempt < 200 && variant == null; attempt++) {
            var state = mvc.perform(get("/api/jobs/{id}", job).cookie(organizer)).andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString();
            assertThat(JsonPath.<String>read(state, "$.status")).isNotEqualTo("FAILED");
            variant = JsonPath.read(state, "$.resultId");
            if (variant == null) {
                Thread.sleep(50);
            }
        }
        assertThat(variant).isNotNull();

        var response = mvc.perform(get("/api/variants/{id}", variant).cookie(organizer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.metrics.unassignedEvents").value(2))
                .andReturn().getResponse().getContentAsString();
        for (int event = 0; event < 2; event++) {
            assertThat(JsonPath.<List<String>>read(response, "$.assignments[%d].issues[*].code".formatted(event)))
                    .containsExactlyInAnyOrder("NO_ROOM", "CPSAT_DIAGNOSTICS_INCOMPLETE");
        }
    }
}

package ru.vk.itmo.scheduler.slotwise.request;

import com.jayway.jsonpath.JsonPath;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import ru.vk.itmo.scheduler.slotwise.ApiTestSupport;
import ru.vk.itmo.scheduler.slotwise.TestcontainersConfiguration;
import ru.vk.itmo.scheduler.slotwise.solving.SessionFixture;

import java.time.Clock;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.mockito.Mockito.doReturn;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class ChangeRequestApiTests {
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired PasswordEncoder passwords;
    @MockitoSpyBean Clock clock;

    private ApiTestSupport api;
    private SessionFixture fixture;
    private Cookie owner;
    private Cookie student;

    @BeforeEach
    void prepare() throws Exception {
        doReturn(Instant.parse("2027-01-12T10:00:00Z")).when(clock).instant();
        api = new ApiTestSupport(mvc, jdbc, passwords);
        fixture = new SessionFixture(api, jdbc);
        owner = api.login(fixture.organizer);
        student = api.login(fixture.student);
    }

    @Test
    void acceptsOnceAndMakesUnavailabilityVisibleToReschedulingWithoutChangingPublication() throws Exception {
        long event = fixture.consultation(true);
        long variant = publishAt(event);
        String input = eventInput(event);
        send("/preview", student, input).andExpect(status().isOk())
                .andExpect(jsonPath("$.affectedEvents[0].eventId").value(event));

        long id = JsonPath.<Number>read(send("", student, input).andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("PENDING")).andReturn().getResponse().getContentAsString(), "$.id")
                .longValue();
        send("", student, input).andExpect(status().isOk()).andExpect(jsonPath("$.id").value(id));
        mvc.perform(get(fixture.path("change-requests")).cookie(api.login(fixture.otherStudent)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(0));
        decide(id, api.login(api.account("ORGANIZER")), "ACCEPTED").andExpect(status().isForbidden());

        decide(id, owner, "ACCEPTED").andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACCEPTED")).andExpect(jsonPath("$.version").value(1));
        decide(id, owner, "ACCEPTED").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CHANGE_REQUEST_CHANGED"));
        mvc.perform(get(fixture.path("change-requests")).cookie(student)).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].status").value("ACCEPTED"));
        assertThat(jdbc.queryForObject("""
                select response_status from slotwise.session_participant where planning_session_id = ? and account_id = ?
                """, String.class, fixture.session, fixture.student)).isNotEqualTo("SUBMITTED");
        assertThat(jdbc.queryForObject("""
                select count(*) from slotwise.busy_interval where planning_session_id = ? and account_id = ?
                  and importance = 'CRITICAL'
                """, Long.class, fixture.session, fixture.student)).isEqualTo(1L);
        mvc.perform(get("/api/variants/" + variant + "/reschedule/affected").cookie(owner))
                .andExpect(status().isOk()).andExpect(jsonPath("$.inputVersion").value(1))
                .andExpect(jsonPath("$.affectedEventIds", contains((int) event)));
        mvc.perform(get("/api/me/schedule").cookie(student).param("from", "2027-01-22T00:00:00Z")
                        .param("to", "2027-01-23T00:00:00Z"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.events[0].variantId").value(variant))
                .andExpect(jsonPath("$.events[0].startsAt").value("2027-01-22T14:00:00Z"));
    }

    @Test
    void rejectsPastEventsAndRejectionDoesNotModifyPlanningInputs() throws Exception {
        long event = fixture.consultation(true);
        publishAt(event);
        send("", api.login(fixture.otherStudent), eventInput(event)).andExpect(status().isNotFound());
        String interval = """
                {"startsAt":"2027-01-22T13:55:00Z","endsAt":"2027-01-22T14:15:00Z","reason":"Занятие"}
                """;
        long id = JsonPath.<Number>read(send("", student, interval).andExpect(status().isCreated())
                .andExpect(jsonPath("$.period.affectedEvents[0].eventId").value(event))
                .andReturn().getResponse().getContentAsString(), "$.id").longValue();
        decide(id, owner, "REJECTED").andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REJECTED"))
                .andExpect(jsonPath("$.decisionComment").value("Решение организатора"));
        assertThat(jdbc.queryForObject("select input_version from slotwise.planning_session where id = ?",
                Long.class, fixture.session)).isZero();
        doReturn(Instant.parse("2027-01-22T15:00:00Z")).when(clock).instant();
        send("", student, eventInput(event)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("EVENT_ALREADY_STARTED"));
    }

    private long publishAt(long event) throws Exception {
        long variant = fixture.draft(mvc, api, owner, 1);
        jdbc.update("""
                update slotwise.assignment set starts_at = '2027-01-22T14:00Z', ends_at = '2027-01-22T14:30Z'
                where schedule_variant_id = ? and event_id = ?
                """, variant, event);
        mvc.perform(post("/api/variants/" + variant + "/publish").cookie(owner).with(api.xsrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"expectedVersion":0,"confirmUnassigned":false,"confirmStaleData":false}
                                """)).andExpect(status().isOk());
        return variant;
    }

    private static String eventInput(long event) {
        return """
                {"eventId":%d,"reason":"Новая недоступность"}
                """.formatted(event);
    }

    private ResultActions send(String suffix, Cookie user, String body) throws Exception {
        return mvc.perform(post(fixture.path("change-requests") + suffix).cookie(user).with(api.xsrf())
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private ResultActions decide(long id, Cookie user, String decision) throws Exception {
        return mvc.perform(patch(fixture.path("change-requests/" + id)).cookie(user).with(api.xsrf())
                .contentType(MediaType.APPLICATION_JSON).content("""
                        {"status":"%s","expectedVersion":0,"comment":"Решение организатора"}
                        """.formatted(decision)));
    }
}

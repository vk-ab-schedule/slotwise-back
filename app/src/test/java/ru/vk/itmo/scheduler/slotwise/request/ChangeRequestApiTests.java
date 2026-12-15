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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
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
        jdbc.update("""
                insert into slotwise.busy_interval (planning_session_id, account_id, starts_at, ends_at, importance)
                values (?, ?, '2027-01-22T13:00:00Z', '2027-01-22T15:00:00Z', 'MEDIUM')
                """, fixture.session, fixture.student);
        String input = eventInput(event);
        send("/preview", student, input).andExpect(status().isOk())
                .andExpect(jsonPath("$.publishedVariantId").value(variant))
                .andExpect(jsonPath("$.affectedEvents[0].eventId").value(event));

        long id = JsonPath.<Number>read(submit(student, variant, input).andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("PENDING")).andReturn().getResponse().getContentAsString(), "$.id")
                .longValue();
        submit(student, variant, input).andExpect(status().isOk()).andExpect(jsonPath("$.id").value(id));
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
        mvc.perform(get(fixture.path("busy-intervals/me")).cookie(student))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.intervals[*].importance", contains("MEDIUM", "CRITICAL", "MEDIUM")))
                .andExpect(jsonPath("$.intervals[0].endsAt").value("2027-01-22T14:00:00Z"))
                .andExpect(jsonPath("$.intervals[1].startsAt").value("2027-01-22T14:00:00Z"))
                .andExpect(jsonPath("$.intervals[1].endsAt").value("2027-01-22T14:30:00Z"))
                .andExpect(jsonPath("$.intervals[2].startsAt").value("2027-01-22T14:30:00Z"));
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
        long variant = publishAt(event);
        submit(api.login(fixture.otherStudent), variant, eventInput(event)).andExpect(status().isNotFound());
        String interval = """
                {"startsAt":"2027-01-22T13:55:00Z","endsAt":"2027-01-22T14:15:00Z","reason":"Занятие"}
                """;
        long id = JsonPath.<Number>read(submit(student, variant, interval).andExpect(status().isCreated())
                .andExpect(jsonPath("$.period.affectedEvents[0].eventId").value(event))
                .andReturn().getResponse().getContentAsString(), "$.id").longValue();
        decide(id, owner, "REJECTED").andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REJECTED"))
                .andExpect(jsonPath("$.decisionComment").value("Решение организатора"));
        assertThat(jdbc.queryForObject("select input_version from slotwise.planning_session where id = ?",
                Long.class, fixture.session)).isZero();
        doReturn(Instant.parse("2027-01-22T15:00:00Z")).when(clock).instant();
        submit(student, variant, eventInput(event)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("EVENT_ALREADY_STARTED"));
    }

    @Test
    void requiresANewPreviewAfterRepublication() throws Exception {
        long event = fixture.consultation(true);
        long first = publishAt(event);
        String input = eventInput(event);
        send("/preview", student, input).andExpect(status().isOk())
                .andExpect(jsonPath("$.publishedVariantId").value(first))
                .andExpect(jsonPath("$.startsAt").value("2027-01-22T14:00:00Z"));
        send("", student, input).andExpect(status().isBadRequest());

        long second = publishAt(event, 2, "2027-01-22T16:00:00Z");
        submit(student, first, input).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PUBLICATION_CHANGED"));
        mvc.perform(get(fixture.path("change-requests")).cookie(student))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(0));
        send("/preview", student, input).andExpect(status().isOk())
                .andExpect(jsonPath("$.publishedVariantId").value(second))
                .andExpect(jsonPath("$.startsAt").value("2027-01-22T16:00:00Z"));
        submit(student, second, input).andExpect(status().isCreated())
                .andExpect(jsonPath("$.period.startsAt").value("2027-01-22T16:00:00Z"));
    }

    @Test
    void publishedAttendanceAllowsSubmissionAfterTheStudentWasReplaced() throws Exception {
        long event = fixture.consultation(true);
        long variant = publishAt(event);
        mvc.perform(put(fixture.path("events/" + event)).cookie(owner).with(api.xsrf())
                        .contentType(MediaType.APPLICATION_JSON).content("""
                                {"expectedVersion":0,"title":"Консультация","durationMinutes":30,"format":"ONSITE",
                                 "preparationDays":0,"commissionSize":0,"requiresChair":false,"equipmentIds":[],
                                 "participants":[{"accountId":%d,"role":"STUDENT"},{"accountId":%d,"role":"SUPERVISOR"}],
                                 "dependencies":[]}
                                """.formatted(fixture.otherStudent, fixture.teacher)))
                .andExpect(status().isOk());
        assertThat(jdbc.queryForObject("""
                select count(*) from slotwise.session_participant where planning_session_id = ? and account_id = ?
                """, Long.class, fixture.session, fixture.student)).isZero();
        send("/preview", student, eventInput(event)).andExpect(status().isOk())
                .andExpect(jsonPath("$.publishedVariantId").value(variant))
                .andExpect(jsonPath("$.affectedEvents[0].eventId").value(event));
        send("/preview", api.login(fixture.otherStudent), eventInput(event)).andExpect(status().isNotFound());

        long id = JsonPath.<Number>read(submit(student, variant, eventInput(event)).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString(), "$.id").longValue();
        String versionQuery = "select input_version from slotwise.planning_session where id = ?";
        Long versionBeforeDecision = jdbc.queryForObject(versionQuery, Long.class, fixture.session);
        decide(id, owner, "ACCEPTED").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REQUESTER_NOT_PARTICIPANT"));
        assertThat(jdbc.queryForObject(versionQuery, Long.class, fixture.session)).isEqualTo(versionBeforeDecision);
        assertThat(jdbc.queryForObject("""
                select count(*) from slotwise.session_participant where planning_session_id = ? and account_id = ?
                """, Long.class, fixture.session, fixture.student)).isZero();
        publishAt(event, 2, "2027-01-22T16:00:00Z");
        mvc.perform(get(fixture.path("change-requests")).cookie(student)).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].status").value("PENDING"));
        submit(student, variant, eventInput(event)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PUBLICATION_CHANGED"));
    }

    @Test
    void clipsAcceptedPeriodToWorkingWindows() throws Exception {
        long variant = publishAt(fixture.consultation(true));
        String interval = """
                {"startsAt":"2027-01-01T00:00:00Z","endsAt":"2027-02-01T00:00:00Z","reason":"Отъезд"}
                """;
        long id = JsonPath.<Number>read(submit(student, variant, interval).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString(), "$.id").longValue();
        decide(id, owner, "ACCEPTED").andExpect(status().isOk());

        mvc.perform(get(fixture.path("busy-intervals/me")).cookie(student))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.intervals.length()").value(5))
                .andExpect(jsonPath("$.intervals[0].startsAt").value("2027-01-18T09:00:00Z"))
                .andExpect(jsonPath("$.intervals[0].endsAt").value("2027-01-18T19:00:00Z"))
                .andExpect(jsonPath("$.intervals[4].endsAt").value("2027-01-22T19:00:00Z"));
    }

    @Test
    void rejectsNonPositivePathIds() throws Exception {
        mvc.perform(get("/api/sessions/0/change-requests").cookie(student))
                .andExpect(status().isBadRequest());
        decide(-1L, owner, "ACCEPTED").andExpect(status().isBadRequest());
    }

    private long publishAt(long event) throws Exception {
        return publishAt(event, 1, "2027-01-22T14:00:00Z");
    }

    private long publishAt(long event, long seed, String startsAt) throws Exception {
        long variant = fixture.draft(mvc, api, owner, seed);
        jdbc.update("""
                update slotwise.assignment set starts_at = ?::timestamptz,
                    ends_at = ?::timestamptz + interval '30 minutes'
                where schedule_variant_id = ? and event_id = ?
                """, startsAt, startsAt, variant, event);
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

    private ResultActions submit(Cookie user, long publication, String body) throws Exception {
        return send("", user, "{\"expectedPublishedVariantId\":" + publication + "," + body.stripLeading().substring(1));
    }

    private ResultActions decide(long id, Cookie user, String decision) throws Exception {
        return mvc.perform(patch(fixture.path("change-requests/" + id)).cookie(user).with(api.xsrf())
                .contentType(MediaType.APPLICATION_JSON).content("""
                        {"status":"%s","expectedVersion":0,"comment":"Решение организатора"}
                        """.formatted(decision)));
    }
}

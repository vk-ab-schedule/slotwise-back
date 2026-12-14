package ru.vk.itmo.scheduler.slotwise.eventtype;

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
import org.springframework.test.web.servlet.MockMvc;
import ru.vk.itmo.scheduler.slotwise.ApiTestSupport;
import ru.vk.itmo.scheduler.slotwise.TestcontainersConfiguration;
import ru.vk.itmo.scheduler.slotwise.solving.SessionFixture;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = "slotwise.solving.collection-scan-delay=PT24H")
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class EventTypeApiTests {
    private static final String PATH = "/api/event-types";

    @Autowired
    MockMvc mvc;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    PasswordEncoder passwords;

    private ApiTestSupport api;
    private Cookie admin;

    @BeforeEach
    void login() throws Exception {
        api = new ApiTestSupport(mvc, jdbc, passwords);
        admin = api.login(api.account("ADMIN"));
    }

    @Test
    void savesRelationsAndChecksVersionsForUpdateAndDelete() throws Exception {
        long predecessor = create(template());
        long equipment = jdbc.queryForObject(
                "insert into slotwise.equipment(name) values (?) returning id", Long.class, UUID.randomUUID().toString());
        String request = template().replace("\"equipmentIds\":[]", "\"equipmentIds\":[" + equipment + "]")
                .replace("\"dependencies\":[]", dependency(predecessor));
        long id = create(request);
        mvc.perform(get(PATH + "/{id}", id).cookie(admin))
                .andExpect(status().isOk()).andExpect(jsonPath("$.version").value(0))
                .andExpect(jsonPath("$.equipmentIds[0]").value(equipment))
                .andExpect(jsonPath("$.dependencies[0].predecessorTypeId").value(predecessor))
                .andExpect(jsonPath("$.dependencies[0].maxGapDays").value(2));
        mvc.perform(put(PATH + "/{id}", id).cookie(admin).with(api.xsrf()).contentType(MediaType.APPLICATION_JSON)
                        .content(versioned(template(), 0)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.version").value(1))
                .andExpect(jsonPath("$.equipmentIds").isEmpty()).andExpect(jsonPath("$.dependencies").isEmpty());
        mvc.perform(put(PATH + "/{id}", id).cookie(admin).with(api.xsrf()).contentType(MediaType.APPLICATION_JSON)
                        .content(versioned(request, 0)))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("STALE_EVENT_TYPE_VERSION"));
        mvc.perform(delete(PATH + "/{id}", id).cookie(admin).with(api.xsrf()).param("expectedVersion", "0"))
                .andExpect(status().isConflict());
        mvc.perform(delete(PATH + "/{id}", id).cookie(admin).with(api.xsrf()).param("expectedVersion", "1"))
                .andExpect(status().isNoContent());
        mvc.perform(get(PATH + "/{id}", id).cookie(admin)).andExpect(status().isNotFound());
    }

    @Test
    void rejectsUnknownReferencesAndCyclesWithTheirPath() throws Exception {
        long first = create(template());
        long second = create(template().replace("\"dependencies\":[]", dependency(first)));
        mvc.perform(put(PATH + "/{id}", first).cookie(admin).with(api.xsrf()).contentType(MediaType.APPLICATION_JSON)
                        .content(versioned(template().replace("\"dependencies\":[]", dependency(second)), 0)))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("EVENT_TYPE_DEPENDENCY_CYCLE"))
                .andExpect(jsonPath("$.cycle[0]").value(first)).andExpect(jsonPath("$.cycle[1]").value(second))
                .andExpect(jsonPath("$.cycle[2]").value(first));
        mvc.perform(post(PATH).cookie(admin).with(api.xsrf()).contentType(MediaType.APPLICATION_JSON)
                        .content(template().replace("\"dependencies\":[]", dependency(Long.MAX_VALUE))))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_EVENT_TYPE_DEPENDENCY"));
        mvc.perform(post(PATH).cookie(admin).with(api.xsrf()).contentType(MediaType.APPLICATION_JSON)
                        .content(template().replace("\"equipmentIds\":[]", "\"equipmentIds\":[" + Long.MAX_VALUE + "]")))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_EVENT_TYPE_EQUIPMENT"));
        mvc.perform(delete(PATH + "/{id}", first).cookie(admin).with(api.xsrf()).param("expectedVersion", "0"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("EVENT_TYPE_IN_USE"));
    }

    @Test
    void onlyAdminsCanWriteTemplates() throws Exception {
        long id = create(template());
        Cookie organizer = api.login(api.account("ORGANIZER"));
        mvc.perform(post(PATH).cookie(organizer).with(api.xsrf()).contentType(MediaType.APPLICATION_JSON).content(template()))
                .andExpect(status().isForbidden());
        mvc.perform(put(PATH + "/{id}", id).cookie(organizer).with(api.xsrf()).contentType(MediaType.APPLICATION_JSON)
                        .content(versioned(template(), 0))).andExpect(status().isForbidden());
        mvc.perform(delete(PATH + "/{id}", id).cookie(organizer).with(api.xsrf()).param("expectedVersion", "0"))
                .andExpect(status().isForbidden());
    }

    @Test
    void hidesUsedTemplateAndPreservesExistingEventDefaultsIncludingLegacyValues() throws Exception {
        long id = create(template());
        var session = new SessionFixture(api, jdbc);
        String createEvent = """
                {"expectedVersion":%d,"eventTypeId":%d,"studyGroupIds":[],"studentIds":[%d]}
                """;
        Cookie organizer = api.login(session.organizer);
        String created = mvc.perform(post(session.path("events")).cookie(organizer).with(api.xsrf())
                        .contentType(MediaType.APPLICATION_JSON).content(createEvent.formatted(0, id, session.student)))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        long version = JsonPath.<Number>read(created, "$.sessionVersion").longValue();
        long event = JsonPath.<Number>read(created, "$.events[0].id").longValue();
        long legacy = jdbc.queryForObject("""
                insert into slotwise.event (planning_session_id,event_type_id,title,duration_minutes,format)
                values (?,?,'Старое событие',20,'ONSITE') returning id
                """, Long.class, session.session, id);

        mvc.perform(delete(PATH + "/{id}", id).cookie(admin).with(api.xsrf()).param("expectedVersion", "0"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("EVENT_TYPE_IN_USE"));
        String replacement = template().replace("PER_STUDENT", "PER_GROUP").replace("\"active\":true", "\"active\":false")
                .replace("\"defaultDurationMinutes\":20", "\"defaultDurationMinutes\":30").replace("STUDENT", "SUPERVISOR");
        mvc.perform(put(PATH + "/{id}", id).cookie(admin).with(api.xsrf()).contentType(MediaType.APPLICATION_JSON)
                        .content(versioned(replacement, 0)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.active").value(false));
        for (long existing : new long[]{event, legacy}) {
            mvc.perform(get(session.path("events/{event}"), existing).cookie(organizer))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.granularity").value("PER_STUDENT"))
                    .andExpect(jsonPath("$.durationMinutes").value(20));
            assertThat(jdbc.queryForList("select participant_role from slotwise.event_required_role where event_id = ?",
                    String.class, existing)).containsExactly("STUDENT");
        }
        String name = JsonPath.read(replacement, "$.name");
        mvc.perform(get(PATH).cookie(organizer).param("active", "true").param("search", name))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items").isEmpty());
        mvc.perform(post(session.path("events")).cookie(organizer).with(api.xsrf()).contentType(MediaType.APPLICATION_JSON)
                        .content(createEvent.formatted(version, id, session.student)))
                .andExpect(status().isUnprocessableContent()).andExpect(jsonPath("$.code").value("INACTIVE_EVENT_TYPE"));
    }

    private long create(String request) throws Exception {
        String body = mvc.perform(post(PATH).cookie(admin).with(api.xsrf()).contentType(MediaType.APPLICATION_JSON)
                        .content(request)).andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        return JsonPath.<Number>read(body, "$.id").longValue();
    }

    private static String template() {
        return """
                {"name":"Тестовый шаблон %s","defaultDurationMinutes":20,"preparationDays":1,
                 "granularity":"PER_STUDENT","defaultFormat":"ONSITE","commissionSize":0,"requiresChair":false,
                 "active":true,"participantRoles":["STUDENT"],"equipmentIds":[],"dependencies":[]}
                """.formatted(UUID.randomUUID());
    }

    private static String dependency(long predecessor) {
        return "\"dependencies\":[{\"predecessorTypeId\":" + predecessor + ",\"minGapDays\":1,\"maxGapDays\":2}]";
    }

    private static String versioned(String template, long version) {
        return "{\"expectedVersion\":" + version + "," + template.substring(1);
    }
}

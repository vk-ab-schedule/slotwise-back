package ru.vk.itmo.scheduler.slotwise.university;

import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.jdbc.Sql;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;
import ru.vk.itmo.scheduler.slotwise.ApiTestSupport;
import ru.vk.itmo.scheduler.slotwise.TestcontainersConfiguration;
import ru.vk.itmo.scheduler.slotwise.schedule.VariantService;

import java.util.List;

import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
@Transactional
@Sql(statements = """
        insert into slotwise.account (id, email, first_name, last_name, password_hash, role, enabled)
        overriding system value values
            (42001, 'catalog-student@example.org', 'Иван', 'Кузнецов', 'secret', 'STUDENT', true),
            (42002, 'catalog-teacher@example.org', 'Мария', 'Романова', null, 'TEACHER', true),
            (42003, 'catalog-disabled@example.org', 'Илья', 'Кузнецов', null, 'STUDENT', false);
        insert into slotwise.study_group (id, external_id, name, active) overriding system value values
            (42001, 'catalog-group', 'ИТ-42', true), (42002, 'catalog-archived', 'ИТ-43', false);
        insert into slotwise.study_group_member (study_group_id, account_id) values (42001, 42001), (42001, 42003);
        insert into slotwise.discipline (id, name, active) overriding system value values
            (42001, 'Алгоритмы', true), (42002, 'Алгоритмы 2', false);
        insert into slotwise.equipment (id, name) overriding system value values (42001, 'Экран 42'), (42002, 'Камера 42');
        insert into slotwise.room (id, external_id, name, building, capacity, online, active) overriding system value values
            (42001, 'catalog-room', 'Аудитория 42', 'Главный', 30, false, true),
            (42002, 'catalog-online', 'Онлайн 42', null, null, true, true),
            (42003, 'catalog-archived-room', 'Аудитория 43', 'Главный', 20, false, false);
        insert into slotwise.room_equipment (room_id, equipment_id) values (42001, 42001), (42001, 42002);
        insert into slotwise.teaching (id, teacher_id, discipline_id, study_group_id) overriding system value values
            (42001, 42002, 42001, 42001), (42002, 42002, 42002, 42002);
        insert into slotwise.supervision (student_id, supervisor_id) values (42001, 42002), (42003, 42002);
        insert into slotwise.timetable_entry (id, room_id, account_id, starts_at, ends_at, description)
        overriding system value values
            (42001, null, 42002, '2027-06-15T09:00:00Z', '2027-06-15T10:00:00Z', 'Лекция 42'),
            (42002, 42001, null, '2027-06-15T10:00:00Z', '2027-06-15T11:00:00Z', null);
        """)
class UniversityCatalogApiTests {
    @Autowired
    private MockMvc mvc;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private VariantService variants;
    @Autowired
    private PasswordEncoder passwordEncoder;
    private ApiTestSupport api;

    @BeforeEach
    void configureApiClient() {
        api = new ApiTestSupport(mvc, jdbc, passwordEncoder);
    }

    @ParameterizedTest
    @CsvSource({
            "people,42001,role,STUDENT",
            "groups,42001,name,ИТ-42",
            "rooms,42001,externalId,catalog-room",
            "disciplines,42001,name,Алгоритмы",
            "equipment,42001,name,Экран 42",
            "teachings,42001,groupId,42001",
            "supervisions,42001/42002,supervisorId,42002",
            "timetable,42001,description,Лекция 42"
    })
    void organizerReadsExistingRecords(String resource, String id, String field, String value) throws Exception {
        mvc.perform(catalog(resource + "/" + id)).andExpect(status().isOk())
                .andExpect(jsonPath("$." + field).value(equalTo(value), String.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"people/999999", "groups/999999", "rooms/999999", "disciplines/999999",
            "equipment/999999", "teachings/999999", "supervisions/42001/999999", "timetable/999999"})
    void missingRecordsReturnProblemDetails(String path) throws Exception {
        mvc.perform(catalog(path)).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("UNIVERSITY_RECORD_NOT_FOUND"));
    }

    @Test
    void peopleSearchPaginatesAndOmitsCredentials() throws Exception {
        mvc.perform(catalog("people").param("search", "  КУЗНЕЦОВ ").param("role", "STUDENT")
                        .param("groupId", "42001").param("size", "1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(2))
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.page").value(0))
                .andExpect(jsonPath("$.size").value(1))
                .andExpect(jsonPath("$.items[0].email").doesNotHaveJsonPath())
                .andExpect(jsonPath("$.items[0].passwordHash").doesNotHaveJsonPath());
        mvc.perform(catalog("people").param("groupId", "42001").param("enabled", "false"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].id").value(42003));
        mvc.perform(catalog("people").param("search", "Кузнецов").param("page", "2147483647").param("size", "100"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items").isEmpty())
                .andExpect(jsonPath("$.total").value(2));
        mvc.perform(catalog("people").param("search", "%"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(0));
    }

    @Test
    void groupAndRoomFiltersPreserveAllRelatedIds() throws Exception {
        mvc.perform(catalog("groups").param("studentId", "42001").param("search", "catalog-group").param("active", "true"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].studentIds[0]").value(42001))
                .andExpect(jsonPath("$.items[0].studentIds[1]").value(42003));
        mvc.perform(catalog("rooms").param("equipmentId", "42002").param("minCapacity", "25")
                        .param("building", "главный").param("online", "false").param("active", "true"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].equipmentIds[0]").value(42001))
                .andExpect(jsonPath("$.items[0].equipmentIds[1]").value(42002));
        mvc.perform(catalog("rooms").param("online", "true").param("search", "Онлайн 42"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].capacity").value(nullValue()))
                .andExpect(jsonPath("$.items[0].equipmentIds").isEmpty());
    }

    @Test
    void namedCatalogsAndRelationsSupportSearchAndFilters() throws Exception {
        mvc.perform(catalog("disciplines").param("search", "АЛГОРИТМЫ").param("active", "false"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].id").value(42002));
        mvc.perform(catalog("equipment").param("search", "Камера 42"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].id").value(42002));
        mvc.perform(catalog("teachings").param("search", "Романова").param("teacherId", "42002")
                        .param("disciplineId", "42001").param("groupId", "42001"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].id").value(42001));
        mvc.perform(catalog("supervisions").param("search", "Иван Кузнецов")
                        .param("studentId", "42001").param("supervisorId", "42002"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].studentId").value(42001));
    }

    @Test
    void timetableReturnsOverlapsAndExcludesTouchingBoundaries() throws Exception {
        mvc.perform(catalog("timetable").param("accountId", "42002").param("search", "Лекция")
                        .param("startsAt", "2027-06-15T09:30:00Z").param("endsAt", "2027-06-15T10:00:00Z"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].startsAt").value("2027-06-15T09:00:00Z"))
                .andExpect(jsonPath("$.items[0].roomId").value(nullValue()));
        mvc.perform(catalog("timetable").param("roomId", "42001").param("endsAt", "2027-06-15T10:00:00Z"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(0));
    }

    @ParameterizedTest
    @ValueSource(strings = {"2027-06-15T09:00:00Z", "2027-06-15T10:00:00Z"})
    void timetableRejectsAnEmptyOrReversedRangeWithProblemDetails(String endsAt) throws Exception {
        mvc.perform(catalog("timetable").param("startsAt", "2027-06-15T10:00:00Z").param("endsAt", endsAt))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("INVALID_TIMETABLE_RANGE"));
    }

    @Test
    void readsRequireAnAdministratorOrOrganizer() throws Exception {
        mvc.perform(get("/api/university/groups")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/university/groups").with(user("teacher").roles("TEACHER")))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/university/groups/42001").with(user("student").roles("STUDENT")))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/university/groups/42001").with(user("admin").roles("ADMIN")))
                .andExpect(status().isOk());
    }

    @Test
    void administratorCreatesAGroupReadableThroughTheCatalog() throws Exception {
        var create = post("/api/admin/groups").contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"externalId":"manual-group","name":"Manual group","studentIds":[42001]}
                        """);
        mvc.perform(create.with(user("admin").roles("ADMIN")).with(api.xsrf()))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.version").value(0))
                .andExpect(jsonPath("$.studentIds[0]").value(42001));
        mvc.perform(catalog("groups").param("search", "manual-group"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].name").value("Manual group"));
    }

    @Test
    void catalogWritesRequireAnAdministratorAndCsrf() throws Exception {
        String body = """
                {"name":"Manual group","studentIds":[42001]}
                """;
        mvc.perform(post("/api/admin/groups").contentType(MediaType.APPLICATION_JSON).content(body).with(api.xsrf()))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/api/admin/groups").contentType(MediaType.APPLICATION_JSON).content(body)
                        .with(user("organizer").roles("ORGANIZER")).with(api.xsrf()))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/admin/groups").contentType(MediaType.APPLICATION_JSON).content(body)
                        .with(user("admin").roles("ADMIN")))
                .andExpect(status().isForbidden());
    }

    @ParameterizedTest
    @CsvSource(textBlock = """
            groups, '{"name":"New group","studentIds":[42001]}', '{"name":"Changed","studentIds":[42003],"active":false,"expectedVersion":0}'
            rooms, '{"name":"New room","online":false,"capacity":30,"equipmentIds":[42001]}', '{"name":"Changed","online":true,"equipmentIds":[42002],"active":false,"expectedVersion":0}'
            disciplines, '{"name":"New discipline"}', '{"name":"Changed","active":false,"expectedVersion":0}'
            equipment, '{"name":"New equipment"}', '{"name":"Changed"}'
            """)
    void administratorCreatesUpdatesAndDeletesStandaloneRecords(String resource, String createBody, String updateBody)
            throws Exception {
        var created = mvc.perform(admin(post("/api/admin/" + resource)).contentType(MediaType.APPLICATION_JSON)
                        .content(createBody))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        int id = JsonPath.read(created, "$.id");
        String item = resource + "/" + id;
        mvc.perform(admin(put("/api/admin/" + item)).contentType(MediaType.APPLICATION_JSON).content(updateBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("Changed"));
        var read = mvc.perform(catalog(item)).andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("Changed"));
        boolean versioned = !resource.equals("equipment");
        if (versioned) {
            read.andExpect(jsonPath("$.active").value(false)).andExpect(jsonPath("$.version").value(1));
        }
        if (resource.equals("groups")) {
            read.andExpect(jsonPath("$.studentIds[0]").value(42003));
        }
        if (resource.equals("rooms")) {
            read.andExpect(jsonPath("$.equipmentIds[0]").value(42002))
                    .andExpect(jsonPath("$.capacity").value(nullValue()));
        }
        var removal = admin(delete("/api/admin/" + item));
        if (versioned) {
            removal.param("expectedVersion", "1");
        }
        mvc.perform(removal).andExpect(status().isNoContent());
        mvc.perform(catalog(item)).andExpect(status().isNotFound());
    }

    @Test
    void validatesReferencesBeforeWritingAndReturnsVersionConflicts() throws Exception {
        mvc.perform(admin(post("/api/admin/groups")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Invalid group\",\"studentIds\":[42002]}"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("INVALID_UNIVERSITY_REFERENCE"));
        mvc.perform(admin(post("/api/admin/rooms")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Invalid room\",\"online\":false,\"capacity\":30,\"equipmentIds\":[99999]}"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("INVALID_UNIVERSITY_REFERENCE"));
        mvc.perform(admin(put("/api/admin/disciplines/42001")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Changed\",\"active\":true,\"expectedVersion\":1}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("STALE_UNIVERSITY_RECORD_VERSION"));
        mvc.perform(admin(delete("/api/admin/groups/42001")).param("expectedVersion", "1"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("STALE_UNIVERSITY_RECORD_VERSION"));
    }

    @Test
    void duplicateNamesReturnConflict() throws Exception {
        mvc.perform(admin(post("/api/admin/equipment")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Экран 42\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("UNIVERSITY_RECORD_CONFLICT"));
    }

    @Test
    void administratorCreatesAndDeletesTeachingAndSupervisionLinks() throws Exception {
        var teaching = mvc.perform(admin(post("/api/admin/teachings")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"teacherId\":42002,\"disciplineId\":42001,\"groupId\":42002}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        int teachingId = JsonPath.read(teaching, "$.id");
        mvc.perform(catalog("teachings/" + teachingId)).andExpect(status().isOk());
        mvc.perform(admin(delete("/api/admin/teachings/" + teachingId))).andExpect(status().isNoContent());
        mvc.perform(catalog("teachings/" + teachingId)).andExpect(status().isNotFound());

        jdbc.update("update slotwise.account set role = 'TEACHER' where id = 42003");
        mvc.perform(admin(post("/api/admin/supervisions")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"studentId\":42001,\"supervisorId\":42003}"))
                .andExpect(status().isCreated());
        mvc.perform(catalog("supervisions/42001/42003")).andExpect(status().isOk());
        mvc.perform(admin(delete("/api/admin/supervisions/42001/42003"))).andExpect(status().isNoContent());
        mvc.perform(catalog("supervisions/42001/42003")).andExpect(status().isNotFound());
    }

    @ParameterizedTest
    @ValueSource(strings = {"groups/42001?expectedVersion=0", "rooms/42001?expectedVersion=0",
            "disciplines/42001?expectedVersion=0", "equipment/42001", "teachings/42001", "supervisions/42001/42002"})
    void recordsReferencedByEventsCannotBeDeleted(String path) throws Exception {
        createPlanningFixtures();
        mvc.perform(admin(delete("/api/admin/" + path)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("UNIVERSITY_RECORD_IN_USE"));
    }

    @Test
    void changingASelectedGroupReconcilesMembersAndPreservesOtherSources() throws Exception {
        createPlanningFixtures();
        jdbc.execute("""
                insert into slotwise.account (id, email, first_name, last_name, role) overriding system value values
                    (42005, 'leaving@example.org', 'Old', 'Student', 'STUDENT'),
                    (42006, 'joining@example.org', 'New', 'Student', 'STUDENT'),
                    (42007, 'explicit@example.org', 'Selected', 'Student', 'STUDENT'),
                    (42008, 'other-group@example.org', 'Other', 'Student', 'STUDENT'),
                    (42009, 'commission@example.org', 'Commission', 'Teacher', 'TEACHER');
                insert into slotwise.study_group_member values
                    (42001, 42005), (42001, 42007), (42001, 42008), (42002, 42008);
                insert into slotwise.session_selected_group values (42001, 42002);
                insert into slotwise.session_selected_account values (42001, 42007);
                insert into slotwise.session_participant (planning_session_id, account_id) values
                    (42001, 42005), (42001, 42007), (42001, 42008), (42001, 42009), (42002, 42005);
                insert into slotwise.commission_candidate (planning_session_id, account_id) values (42001, 42009);
                """);

        mvc.perform(admin(put("/api/admin/groups/42001")).contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"externalId":"catalog-group","name":"ИТ-42","studentIds":[42003,42006],
                                 "active":true,"expectedVersion":0}
                                """))
                .andExpect(status().isOk());

        assertEquals(List.of(42001L, 42002L, 42006L, 42007L, 42008L, 42009L), sessionParticipants(42001));
        assertEquals(List.of(42005L), sessionParticipants(42002));
        assertEquals(1L, inputVersion(42001));
        assertEquals(0L, inputVersion(42002));
    }

    @ParameterizedTest
    @CsvSource({"false,false,409", "true,true,409", "true,false,204"})
    void deletionUsesTemplateRolesOnlyForLegacyEvents(boolean copiedTemplate, boolean requiresTeacher, int expectedStatus)
            throws Exception {
        createPlanningFixtures();
        jdbc.update("delete from slotwise.event_participant where event_id = 42001");
        jdbc.update("insert into slotwise.event_type_participant_role values (42001, 'DISCIPLINE_TEACHER')");
        if (copiedTemplate) {
            jdbc.update("update slotwise.event set granularity = 'PER_STUDENT' where id = 42002");
        }
        if (requiresTeacher) {
            jdbc.update("insert into slotwise.event_required_role values (42002, 'DISCIPLINE_TEACHER')");
        }

        mvc.perform(admin(delete("/api/admin/teachings/42001"))).andExpect(status().is(expectedStatus));
        mvc.perform(catalog("teachings/42001")).andExpect(status().is(expectedStatus == 409 ? 200 : 404));
    }

    private List<Long> sessionParticipants(long id) {
        return jdbc.queryForList("""
                select account_id from slotwise.session_participant where planning_session_id = ? order by account_id
                """, Long.class, id);
    }

    @Test
    void deactivationInvalidatesAffectedVariantsAndLeavesOtherSessionsCurrent() throws Exception {
        createPlanningFixtures();
        var request = "{\"externalId\":\"catalog-group\",\"name\":\"ИТ-42\",\"studentIds\":[42001,42003],"
                + "\"active\":false,\"expectedVersion\":0}";
        mvc.perform(admin(put("/api/admin/groups/42001")).contentType(MediaType.APPLICATION_JSON).content(request))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.active").value(false));
        mvc.perform(admin(put("/api/admin/groups/42001")).contentType(MediaType.APPLICATION_JSON)
                        .content(request.replace("\"expectedVersion\":0", "\"expectedVersion\":1")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(1));
        assertEquals(1L, inputVersion(42001));
        assertEquals(0L, inputVersion(42002));
        assertTrue(variants.list(42001, 42004, 0, 20).items().getFirst().staleData());
    }

    @Test
    void movingATimetableEntryInvalidatesSessionsForBothItsOldAndNewResource() throws Exception {
        createPlanningFixtures();
        assertEquals(0L, inputVersion(42001));
        assertEquals(0L, inputVersion(42002));
        assertEquals(0L, inputVersion(42003));
        String body = """
                {"externalId":"manual-busy","accountId":42002,"startsAt":"2027-06-15T07:00:00Z",
                 "endsAt":"2027-06-15T08:00:00Z","description":"Class"}
                """;
        var created = mvc.perform(admin(post("/api/admin/timetable")).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        int id = JsonPath.read(created, "$.id");
        assertEquals(1L, inputVersion(42001));
        String moved = body.replace("\"accountId\":42002", "\"roomId\":42003");
        mvc.perform(admin(put("/api/admin/timetable/" + id)).contentType(MediaType.APPLICATION_JSON).content(moved))
                .andExpect(status().isOk()).andExpect(jsonPath("$.roomId").value(42003));
        assertEquals(2L, inputVersion(42001));
        assertEquals(1L, inputVersion(42002));
        assertEquals(0L, inputVersion(42003));
        mvc.perform(admin(delete("/api/admin/timetable/" + id))).andExpect(status().isNoContent());
        assertEquals(2L, inputVersion(42002));
        mvc.perform(catalog("timetable/" + id)).andExpect(status().isNotFound());
    }

    @Test
    void timetableRejectsOnlineRoomsAndIntervalsWithoutDuration() throws Exception {
        var body = """
                {"roomId":42002,"startsAt":"2027-06-15T07:00:00Z","endsAt":"2027-06-15T08:00:00Z"}
                """;
        mvc.perform(admin(post("/api/admin/timetable")).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("ONLINE_ROOM_TIMETABLE"));
        mvc.perform(admin(post("/api/admin/timetable")).contentType(MediaType.APPLICATION_JSON)
                        .content(body.replace("08:00:00Z", "07:00:00Z")))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("INVALID_TIMETABLE_INTERVAL"));
    }

    private long inputVersion(long id) {
        return jdbc.queryForObject("select input_version from slotwise.planning_session where id = ?", Long.class, id);
    }

    private void createPlanningFixtures() {
        jdbc.execute("""
                insert into slotwise.account (id, email, first_name, last_name, role)
                    overriding system value values (42004, 'catalog-organizer@example.org', 'Catalog', 'Owner', 'ORGANIZER');
                insert into slotwise.planning_session (id, organizer_id, name, starts_at, ends_at,
                    collection_starts_at, collection_ends_at) overriding system value values
                    (42001, 42004, 'Used catalog', '2027-06-15 06:00Z', '2027-06-15 17:00Z', '2027-06-01', '2027-06-10'),
                    (42002, 42004, 'Other room', '2027-06-15 06:00Z', '2027-06-15 17:00Z', '2027-06-01', '2027-06-10'),
                    (42003, 42004, 'Other dates', '2027-06-16 06:00Z', '2027-06-16 17:00Z', '2027-06-01', '2027-06-10');
                insert into slotwise.session_selected_group values (42001, 42001);
                insert into slotwise.session_room values (42001, 42001), (42002, 42003), (42003, 42003);
                insert into slotwise.session_participant (planning_session_id, account_id)
                    values (42001, 42001), (42001, 42002), (42003, 42002);
                insert into slotwise.event_type (id, name, default_duration_minutes, granularity, default_format)
                    overriding system value values (42001, 'Catalog event type', 30, 'PER_STUDENT', 'ONSITE');
                insert into slotwise.event (id, planning_session_id, event_type_id, discipline_id, study_group_id,
                    title, duration_minutes, format) overriding system value values
                    (42001, 42001, 42001, 42001, 42001, 'Teaching course', 30, 'ONSITE'),
                    (42002, 42001, 42001, 42001, 42001, 'Defense', 30, 'ONSITE');
                insert into slotwise.event_equipment values (42001, 42001);
                insert into slotwise.event_participant values (42001, 42001, 42002, 'DISCIPLINE_TEACHER'),
                    (42001, 42002, 42001, 'STUDENT'), (42001, 42002, 42002, 'SUPERVISOR');
                insert into slotwise.input_snapshot (id, planning_session_id, input_version, problem)
                    overriding system value values (42001, 42001, 0, '{}');
                insert into slotwise.solver_job (id, planning_session_id, input_snapshot_id, algorithm, parameters, status)
                    overriding system value values (42001, 42001, 42001, 'GREEDY', '{"timeLimitSeconds":1,"seed":42}', 'COMPLETED');
                insert into slotwise.schedule_variant (id, planning_session_id, input_snapshot_id, solver_job_id,
                    solve_status, metrics) overriding system value values (42001, 42001, 42001, 42001, 'FEASIBLE',
                    '{"penalty":0,"hardViolations":0,"unassignedEvents":0,"gapsHours":0,
                      "commissionLoadRangeHours":0,"commissionLoadStandardDeviationHours":0,"undesirableEvents":0,
                      "teacherRoomChanges":0,"runtimeMillis":0,"bestBound":null,"gap":null,"solveStatus":"FEASIBLE",
                      "scoreComponents":[]}');
                """);
    }

    private MockHttpServletRequestBuilder admin(MockHttpServletRequestBuilder request) throws Exception {
        return request.with(user("admin").roles("ADMIN")).with(api.xsrf());
    }


    private static MockHttpServletRequestBuilder catalog(String path) {
        return get("/api/university/" + path).with(user("organizer").roles("ORGANIZER"));
    }
}

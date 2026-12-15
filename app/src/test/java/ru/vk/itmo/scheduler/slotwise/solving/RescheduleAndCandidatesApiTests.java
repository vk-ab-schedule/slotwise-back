package ru.vk.itmo.scheduler.slotwise.solving;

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

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.hasItem;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class RescheduleAndCandidatesApiTests {
    @Autowired
    MockMvc mvc;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    PasswordEncoder passwordEncoder;
    ApiTestSupport api;
    SessionFixture f;
    Cookie organizer;

    @BeforeEach
    void fixture() throws Exception {
        api = new ApiTestSupport(mvc, jdbc, passwordEncoder);
        f = new SessionFixture(api, jdbc);
        organizer = api.login(f.organizer);
    }

    @Test
    void listsFeasibleCandidatesRespectingClassesOtherEventsAndReturns404ForForeignVariant() throws Exception {
        long first = f.consultation(true);
        long secondTeacher = api.account("TEACHER");
        jdbc.update("insert into slotwise.session_participant(planning_session_id, account_id) values (?, ?)",
                f.session, secondTeacher);
        long second = f.event("Консультация с научным руководителем", 30, true);
        f.participant(second, f.otherStudent, "STUDENT");
        f.participant(second, secondTeacher, "SUPERVISOR");
        long variant = f.draft(mvc, api, organizer, 1);

        // Put `second` at Monday 10:00–10:30 in the only room, and block `f.teacher` Monday 09:00–10:00.
        jdbc.update("""
                update slotwise.assignment set starts_at = '2027-01-18T10:00Z', ends_at = '2027-01-18T10:30Z'
                where schedule_variant_id = ? and event_id = ?
                """, variant, second);
        f.classes(f.teacher, "2027-01-18T09:00Z", "2027-01-18T10:00Z");

        String body = mvc.perform(get("/api/variants/{id}/assignments/{eventId}/candidates", variant, first)
                        .cookie(organizer))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        List<Map<String, Object>> candidates = JsonPath.read(body, "$");
        assertThat(candidates).isNotEmpty();
        assertThat(candidates).noneMatch(c -> "2027-01-18T09:00:00Z".equals(c.get("startsAt")));
        assertThat(candidates).noneMatch(c -> "2027-01-18T10:00:00Z".equals(c.get("startsAt")));
        assertThat(candidates).anyMatch(c -> "2027-01-18T10:30:00Z".equals(c.get("startsAt"))
                && ((Number) c.get("roomId")).longValue() == f.room);

        mvc.perform(get("/api/variants/{id}/assignments/{eventId}/candidates", variant, Long.MAX_VALUE).cookie(organizer))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("ASSIGNMENT_NOT_FOUND"));
        Cookie stranger = api.login(api.account("ORGANIZER"));
        mvc.perform(get("/api/variants/{id}/assignments/{eventId}/candidates", variant, first).cookie(stranger))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("VARIANT_NOT_FOUND"));
    }

    @Test
    void partialRescheduleKeepsUnaffectedEventsUnchangedAndDoesNotPermanentlyLockThem() throws Exception {
        long affectedEvent = f.consultation(true);
        long otherTeacher = api.account("TEACHER");
        long lockedTeacher = api.account("TEACHER");
        jdbc.update("insert into slotwise.session_participant(planning_session_id, account_id) values (?, ?), (?, ?)",
                f.session, otherTeacher, f.session, lockedTeacher);
        long secondRoom = jdbc.queryForObject("insert into slotwise.room(name, capacity) values ('R-M7', 10) returning id",
                Long.class);
        jdbc.update("insert into slotwise.session_room values (?, ?)", f.session, secondRoom);

        long untouchedEvent = f.event("Консультация с научным руководителем", 30, true);
        f.participant(untouchedEvent, f.otherStudent, "STUDENT");
        f.participant(untouchedEvent, otherTeacher, "SUPERVISOR");
        long lockedEvent = f.event("Консультация с научным руководителем", 30, true);
        f.participant(lockedEvent, lockedTeacher, "SUPERVISOR");

        long baseVariant = f.draft(mvc, api, organizer, 1);
        // Place all three deterministically and lock only lockedEvent.
        jdbc.update("""
                update slotwise.assignment set starts_at = '2027-01-18T09:00Z', ends_at = '2027-01-18T09:30Z',
                    room_id = ?, locked = false where schedule_variant_id = ? and event_id = ?
                """, f.room, baseVariant, affectedEvent);
        jdbc.update("""
                update slotwise.assignment set starts_at = '2027-01-18T11:00Z', ends_at = '2027-01-18T11:30Z',
                    room_id = ?, locked = false where schedule_variant_id = ? and event_id = ?
                """, secondRoom, baseVariant, untouchedEvent);
        jdbc.update("""
                update slotwise.assignment set starts_at = '2027-01-18T13:00Z', ends_at = '2027-01-18T13:30Z',
                    room_id = ?, locked = true where schedule_variant_id = ? and event_id = ?
                """, secondRoom, baseVariant, lockedEvent);

        // Publish base variant to mirror UX-20 flow, then make f.teacher unavailable on Monday morning.
        mvc.perform(post("/api/variants/{id}/publish", baseVariant).cookie(organizer).with(api.xsrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedVersion\":0,\"confirmUnassigned\":false,\"confirmStaleData\":false}"))
                .andExpect(status().isOk());

        f.submitted(f.teacher);
        jdbc.update("""
                insert into slotwise.busy_interval(planning_session_id, account_id, starts_at, ends_at, importance)
                values (?, ?, '2027-01-18T09:00Z', '2027-01-18T10:30Z', 'CRITICAL')
                """, f.session, f.teacher);
        jdbc.update("update slotwise.planning_session set input_version = 1 where id = ?", f.session);

        // Preview affected events (UX-20 step 1).
        mvc.perform(get("/api/variants/{id}/reschedule/affected", baseVariant).cookie(organizer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.inputVersion").value(1))
                .andExpect(jsonPath("$.affectedEventIds", contains((int) affectedEvent)))
                .andExpect(jsonPath("$.pinnedEventIds", hasItem((int) untouchedEvent)))
                .andExpect(jsonPath("$.pinnedEventIds", hasItem((int) lockedEvent)))
                .andExpect(jsonPath("$.lockedConflicts").isEmpty())
                .andExpect(jsonPath("$.issues[0].code").value("PERSON_CRITICALLY_BUSY"));

        // Run partial reschedule with CP_SAT.
        String jobJson = mvc.perform(post("/api/variants/{id}/reschedule", baseVariant).cookie(organizer).with(api.xsrf())
                        .contentType(MediaType.APPLICATION_JSON).content("""
                                {"expectedInputVersion":1,"mode":"PARTIAL","algorithm":"CP_SAT",
                                 "timeLimitSeconds":5,"seed":7,"eventIds":[]}
                                """))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.baseVariantId").value(baseVariant))
                .andReturn().getResponse().getContentAsString();
        long jobId = JsonPath.<Number>read(jobJson, "$.id").longValue();
        long newVariant = awaitVariant(jobId);

        // Affected event moved out of Monday 09:00–10:30; untouched kept exact slot and is NOT locked; locked stayed locked.
        Map<String, Object> moved = assignmentRow(newVariant, affectedEvent);
        assertThat(moved).containsEntry("status", "ASSIGNED").containsEntry("locked", false);
        assertThat(((Timestamp) moved.get("starts_at")).toInstant())
                .isAfterOrEqualTo(Instant.parse("2027-01-18T10:30:00Z"));

        Map<String, Object> kept = assignmentRow(newVariant, untouchedEvent);
        assertThat(((Timestamp) kept.get("starts_at")).toInstant()).isEqualTo(Instant.parse("2027-01-18T11:00:00Z"));
        assertThat(kept).containsEntry("room_id", secondRoom).containsEntry("locked", false);

        Map<String, Object> stayedLocked = assignmentRow(newVariant, lockedEvent);
        assertThat(((Timestamp) stayedLocked.get("starts_at")).toInstant()).isEqualTo(Instant.parse("2027-01-18T13:00:00Z"));
        assertThat(stayedLocked).containsEntry("room_id", secondRoom).containsEntry("locked", true);

        // Base published variant stays published and untouched.
        assertThat(jdbc.queryForObject("select status from slotwise.schedule_variant where id = ?",
                String.class, baseVariant)).isEqualTo("PUBLISHED");
    }

    @Test
    void partialRescheduleRejectsConflictingLockedEventWithPinnedConflict() throws Exception {
        long event = f.consultation(true);
        long variant = f.draft(mvc, api, organizer, 1);
        jdbc.update("""
                update slotwise.assignment set starts_at = '2027-01-18T09:00Z', ends_at = '2027-01-18T09:30Z',
                    locked = true where schedule_variant_id = ? and event_id = ?
                """, variant, event);
        f.classes(f.teacher, "2027-01-18T09:00Z", "2027-01-18T10:00Z");
        jdbc.update("update slotwise.planning_session set input_version = 1 where id = ?", f.session);

        mvc.perform(get("/api/variants/{id}/reschedule/affected", variant).cookie(organizer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.lockedConflicts[0].code").value("PINNED_CONFLICT"))
                .andExpect(jsonPath("$.lockedConflicts[0].eventIds[0]").value(event));

        mvc.perform(post("/api/variants/{id}/reschedule", variant).cookie(organizer).with(api.xsrf())
                        .contentType(MediaType.APPLICATION_JSON).content("""
                                {"expectedInputVersion":1,"mode":"PARTIAL","algorithm":"GREEDY",
                                 "timeLimitSeconds":1,"seed":7,"eventIds":[]}
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PINNED_CONFLICT"))
                .andExpect(jsonPath("$.issues[0].eventIds[0]").value(event));
    }

    @Test
    void minChangesRescheduleShiftsBlockingEventWherePartialCannotAndReportsDiff() throws Exception {
        // Two events share one room; session narrowed to two 30-minute slots on Monday (09:00-10:00) + Tuesday 09:00-09:30.
        jdbc.update("""
                update slotwise.planning_session
                set starts_at = '2027-01-18T09:00Z', ends_at = '2027-01-19T09:30Z',
                    working_day_start = '09:00:00', working_day_end = '10:00:00'
                where id = ?
                """, f.session);
        long disruptedEvent = f.consultation(true);
        long blockingTeacher = api.account("TEACHER");
        jdbc.update("insert into slotwise.session_participant(planning_session_id, account_id) values (?, ?)",
                f.session, blockingTeacher);
        long blockingEvent = f.event("Консультация с научным руководителем", 30, true);
        f.participant(blockingEvent, f.otherStudent, "STUDENT");
        f.participant(blockingEvent, blockingTeacher, "SUPERVISOR");

        long baseVariant = f.draft(mvc, api, organizer, 1);
        // Base variant: disruptedEvent at Mon 09:00-09:30, blockingEvent at Mon 09:30-10:00 (both unlocked).
        jdbc.update("""
                update slotwise.assignment set starts_at = '2027-01-18T09:00Z', ends_at = '2027-01-18T09:30Z',
                    room_id = ?, locked = false where schedule_variant_id = ? and event_id = ?
                """, f.room, baseVariant, disruptedEvent);
        jdbc.update("""
                update slotwise.assignment set starts_at = '2027-01-18T09:30Z', ends_at = '2027-01-18T10:00Z',
                    room_id = ?, locked = false where schedule_variant_id = ? and event_id = ?
                """, f.room, baseVariant, blockingEvent);

        // Root variant without baseVariantId rejects diff without explicit ?base=.
        mvc.perform(get("/api/variants/{id}/diff", baseVariant).cookie(organizer))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BASE_VARIANT_REQUIRED"));

        // Make f.teacher busy Mon 09:00-09:30 AND all of Tuesday, so disruptedEvent can ONLY go to Mon 09:30-10:00
        // (currently occupied by blockingEvent, which is free on Tuesday 09:00-09:30!).
        f.submitted(f.teacher);
        jdbc.update("""
                insert into slotwise.busy_interval(planning_session_id, account_id, starts_at, ends_at, importance)
                values (?, ?, '2027-01-18T09:00Z', '2027-01-18T09:30Z', 'CRITICAL'),
                       (?, ?, '2027-01-19T09:00Z', '2027-01-19T09:30Z', 'CRITICAL')
                """, f.session, f.teacher, f.session, f.teacher);
        jdbc.update("update slotwise.planning_session set input_version = 1 where id = ?", f.session);

        // PARTIAL keeps blockingEvent pinned at Mon 09:30-10:00 -> disruptedEvent cannot be placed (U=1).
        String partialJobJson = mvc.perform(post("/api/variants/{id}/reschedule", baseVariant).cookie(organizer).with(api.xsrf())
                        .contentType(MediaType.APPLICATION_JSON).content("""
                                {"expectedInputVersion":1,"mode":"PARTIAL","algorithm":"CP_SAT",
                                 "timeLimitSeconds":5,"seed":7,"eventIds":[]}
                                """))
                .andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString();
        long partialVariant = awaitVariant(JsonPath.<Number>read(partialJobJson, "$.id").longValue());
        assertThat(assignmentRow(partialVariant, disruptedEvent)).containsEntry("status", "UNASSIGNED");

        // MIN_CHANGES unpins non-locked blockingEvent, moves it to Tue 09:00, and places disruptedEvent at Mon 09:30 (U=0).
        String minChangesJobJson = mvc.perform(post("/api/variants/{id}/reschedule", baseVariant).cookie(organizer).with(api.xsrf())
                        .contentType(MediaType.APPLICATION_JSON).content("""
                                {"expectedInputVersion":1,"mode":"MIN_CHANGES","algorithm":"CP_SAT",
                                 "timeLimitSeconds":5,"seed":7,"eventIds":[],"freezeUnaffectedDays":false}
                                """))
                .andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString();
        long minChangesVariant = awaitVariant(JsonPath.<Number>read(minChangesJobJson, "$.id").longValue());
        assertThat(assignmentRow(minChangesVariant, disruptedEvent)).containsEntry("status", "ASSIGNED");
        assertThat(((Timestamp) assignmentRow(minChangesVariant, disruptedEvent).get("starts_at")).toInstant())
                .isEqualTo(Instant.parse("2027-01-18T09:30:00Z"));
        assertThat(assignmentRow(minChangesVariant, blockingEvent)).containsEntry("status", "ASSIGNED");
        assertThat(((Timestamp) assignmentRow(minChangesVariant, blockingEvent).get("starts_at")).toInstant())
                .isIn(Instant.parse("2027-01-18T09:00:00Z"), Instant.parse("2027-01-19T09:00:00Z"));

        // Diff against default baseVariantId reports both events MOVED with TIME changed and all 4 affected people.
        mvc.perform(get("/api/variants/{id}/diff", minChangesVariant).cookie(organizer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.variantId").value(minChangesVariant))
                .andExpect(jsonPath("$.baseVariantId").value(baseVariant))
                .andExpect(jsonPath("$.summary.totalEvents").value(2))
                .andExpect(jsonPath("$.summary.movedEvents").value(2))
                .andExpect(jsonPath("$.summary.unchangedEvents").value(0))
                .andExpect(jsonPath("$.summary.affectedPeopleCount").value(4))
                .andExpect(jsonPath("$.events.length()").value(2))
                .andExpect(jsonPath("$.events[0].kind").value("MOVED"))
                .andExpect(jsonPath("$.events[0].changedFields", contains("TIME")))
                .andExpect(jsonPath("$.events[0].before.startsAt").value("2027-01-18T09:00:00Z"))
                .andExpect(jsonPath("$.events[0].after.startsAt").value("2027-01-18T09:30:00Z"));

        // Diff between minChangesVariant and partialVariant shows disruptedEvent newly ASSIGNED and blockingEvent MOVED.
        mvc.perform(get("/api/variants/{id}/diff", minChangesVariant).param("base", Long.toString(partialVariant))
                        .cookie(organizer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.summary.newlyAssignedEvents").value(1))
                .andExpect(jsonPath("$.summary.movedEvents").value(1))
                .andExpect(jsonPath("$.summary.unassignedDelta").value(-1));

        // Diff with self returns 0 changed events by default, and 2 UNCHANGED with includeUnchanged=true.
        mvc.perform(get("/api/variants/{id}/diff", minChangesVariant).param("base", Long.toString(minChangesVariant))
                        .cookie(organizer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.events").isEmpty())
                .andExpect(jsonPath("$.summary.unchangedEvents").value(2));
        mvc.perform(get("/api/variants/{id}/diff", minChangesVariant).param("base", Long.toString(minChangesVariant))
                        .param("includeUnchanged", "true").cookie(organizer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.events.length()").value(2))
                .andExpect(jsonPath("$.events[0].kind").value("UNCHANGED"));

        // Foreign organizer receives 404.
        Cookie stranger = api.login(api.account("ORGANIZER"));
        mvc.perform(get("/api/variants/{id}/diff", minChangesVariant).cookie(stranger))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("VARIANT_NOT_FOUND"));
    }

    @Test
    void minChangesWithFreezeUnaffectedDaysKeepsUnaffectedDayUnchanged() throws Exception {
        long day0Event = f.consultation(true);
        long day1Teacher = api.account("TEACHER");
        jdbc.update("insert into slotwise.session_participant(planning_session_id, account_id) values (?, ?)",
                f.session, day1Teacher);
        long day1Event = f.event("Консультация с научным руководителем", 30, true);
        f.participant(day1Event, f.otherStudent, "STUDENT");
        f.participant(day1Event, day1Teacher, "SUPERVISOR");

        long baseVariant = f.draft(mvc, api, organizer, 1);
        jdbc.update("""
                update slotwise.assignment set starts_at = '2027-01-18T09:00Z', ends_at = '2027-01-18T09:30Z',
                    room_id = ?, locked = false where schedule_variant_id = ? and event_id = ?
                """, f.room, baseVariant, day0Event);
        jdbc.update("""
                update slotwise.assignment set starts_at = '2027-01-19T11:00Z', ends_at = '2027-01-19T11:30Z',
                    room_id = ?, locked = false where schedule_variant_id = ? and event_id = ?
                """, f.room, baseVariant, day1Event);

        // Disrupt day0Event only; add low-importance busy time on day1Event's slot so an unfrozen solver might move it,
        // while freezeUnaffectedDays=true pins Tuesday (day 1) and keeps day1Event untouched (and unlocked in the draft).
        f.submitted(f.teacher);
        f.submitted(day1Teacher);
        jdbc.update("""
                insert into slotwise.busy_interval(planning_session_id, account_id, starts_at, ends_at, importance)
                values (?, ?, '2027-01-18T09:00Z', '2027-01-18T10:00Z', 'CRITICAL'),
                       (?, ?, '2027-01-19T11:00Z', '2027-01-19T11:30Z', 'MEDIUM')
                """, f.session, f.teacher, f.session, day1Teacher);
        jdbc.update("update slotwise.planning_session set input_version = 1 where id = ?", f.session);

        String jobJson = mvc.perform(post("/api/variants/{id}/reschedule", baseVariant).cookie(organizer).with(api.xsrf())
                        .contentType(MediaType.APPLICATION_JSON).content("""
                                {"expectedInputVersion":1,"mode":"MIN_CHANGES","algorithm":"CP_SAT",
                                 "timeLimitSeconds":5,"seed":7,"eventIds":[],"freezeUnaffectedDays":true}
                                """))
                .andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString();
        long newVariant = awaitVariant(JsonPath.<Number>read(jobJson, "$.id").longValue());

        Map<String, Object> day1Row = assignmentRow(newVariant, day1Event);
        assertThat(((Timestamp) day1Row.get("starts_at")).toInstant()).isEqualTo(Instant.parse("2027-01-19T11:00:00Z"));
        assertThat(day1Row).containsEntry("locked", false);
        mvc.perform(get("/api/variants/{id}/diff", newVariant).cookie(organizer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.summary.movedEvents").value(1))
                .andExpect(jsonPath("$.summary.unchangedEvents").value(1))
                .andExpect(jsonPath("$.events[0].eventId").value(day0Event));
    }

    @Test
    void diffReportsParticipantChangeWhenTimeRoomAndCommissionStayIdentical() throws Exception {
        long eventId = f.consultation(true);
        long publishedVariant = f.draft(mvc, api, organizer, 1);
        mvc.perform(post("/api/variants/{id}/publish", publishedVariant).cookie(organizer).with(api.xsrf())
                        .contentType(MediaType.APPLICATION_JSON).content("""
                                {"expectedVersion":0,"confirmUnassigned":false,"confirmStaleData":false}
                                """))
                .andExpect(status().isOk());

        // Replace student A with student B while leaving time, room and commission completely valid.
        jdbc.update("update slotwise.event_participant set account_id = ? where event_id = ? and account_id = ?",
                f.otherStudent, eventId, f.student);
        jdbc.update("update slotwise.planning_session set input_version = 1 where id = ?", f.session);

        String jobJson = mvc.perform(post("/api/variants/{id}/reschedule", publishedVariant).cookie(organizer).with(api.xsrf())
                        .contentType(MediaType.APPLICATION_JSON).content("""
                                {"expectedInputVersion":1,"mode":"MIN_CHANGES","algorithm":"CP_SAT",
                                 "timeLimitSeconds":5,"seed":7,"eventIds":[],"freezeUnaffectedDays":false}
                                """))
                .andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString();
        long updatedVariant = awaitVariant(JsonPath.<Number>read(jobJson, "$.id").longValue());

        mvc.perform(get("/api/variants/{id}/diff", updatedVariant).cookie(organizer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.summary.movedEvents").value(1))
                .andExpect(jsonPath("$.summary.unchangedEvents").value(0))
                .andExpect(jsonPath("$.summary.affectedPeopleCount").value(3))
                .andExpect(jsonPath("$.affectedAccountIds",
                        containsInAnyOrder((int) f.student, (int) f.otherStudent, (int) f.teacher)))
                .andExpect(jsonPath("$.events.length()").value(1))
                .andExpect(jsonPath("$.events[0].kind").value("MOVED"))
                .andExpect(jsonPath("$.events[0].changedFields", contains("PARTICIPANTS")))
                .andExpect(jsonPath("$.events[0].before.participants[*].accountId",
                        containsInAnyOrder((int) f.student, (int) f.teacher)))
                .andExpect(jsonPath("$.events[0].after.participants[*].accountId",
                        containsInAnyOrder((int) f.otherStudent, (int) f.teacher)));
    }

    private Map<String, Object> assignmentRow(long variantId, long eventId) {
        return jdbc.queryForMap("""
                select status, starts_at, room_id, locked from slotwise.assignment
                where schedule_variant_id = ? and event_id = ?
                """, variantId, eventId);
    }

    private long awaitVariant(long jobId) throws Exception {
        for (int attempt = 0; attempt < 300; attempt++) {
            String body = mvc.perform(get("/api/jobs/" + jobId).cookie(organizer))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString();
            String status = JsonPath.read(body, "$.status");
            if ("COMPLETED".equals(status)) {
                return JsonPath.<Number>read(body, "$.resultId").longValue();
            }
            if ("FAILED".equals(status)) {
                throw new AssertionError("Job failed: " + body);
            }
            Thread.sleep(100);
        }
        throw new AssertionError("Job " + jobId + " did not complete");
    }
}

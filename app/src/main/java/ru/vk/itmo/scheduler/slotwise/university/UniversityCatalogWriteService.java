package ru.vk.itmo.scheduler.slotwise.university;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.vk.itmo.scheduler.slotwise.common.ApiException;
import ru.vk.itmo.scheduler.slotwise.planning.SessionPreparationService;
import ru.vk.itmo.scheduler.slotwise.university.api.dto.CreateUniversityDisciplineRequest;
import ru.vk.itmo.scheduler.slotwise.university.api.dto.CreateUniversityGroupRequest;
import ru.vk.itmo.scheduler.slotwise.university.api.dto.CreateUniversityRoomRequest;
import ru.vk.itmo.scheduler.slotwise.university.api.dto.UniversityDisciplineResponse;
import ru.vk.itmo.scheduler.slotwise.university.api.dto.UniversityEquipmentRequest;
import ru.vk.itmo.scheduler.slotwise.university.api.dto.UniversityEquipmentResponse;
import ru.vk.itmo.scheduler.slotwise.university.api.dto.UniversityGroupResponse;
import ru.vk.itmo.scheduler.slotwise.university.api.dto.UniversityRoomResponse;
import ru.vk.itmo.scheduler.slotwise.university.api.dto.UniversitySupervisionRequest;
import ru.vk.itmo.scheduler.slotwise.university.api.dto.UniversitySupervisionResponse;
import ru.vk.itmo.scheduler.slotwise.university.api.dto.UniversityTeachingRequest;
import ru.vk.itmo.scheduler.slotwise.university.api.dto.UniversityTeachingResponse;
import ru.vk.itmo.scheduler.slotwise.university.api.dto.UniversityTimetableEntryRequest;
import ru.vk.itmo.scheduler.slotwise.university.api.dto.UniversityTimetableEntryResponse;
import ru.vk.itmo.scheduler.slotwise.university.api.dto.UpdateUniversityDisciplineRequest;
import ru.vk.itmo.scheduler.slotwise.university.api.dto.UpdateUniversityGroupRequest;
import ru.vk.itmo.scheduler.slotwise.university.api.dto.UpdateUniversityRoomRequest;

import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

@Service
@Transactional
public class UniversityCatalogWriteService {
    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate namedJdbc;
    private final UniversityCatalogService catalog;
    private final SessionPreparationService sessions;
    private final ImportStore store;

    public UniversityCatalogWriteService(JdbcTemplate jdbc, NamedParameterJdbcTemplate namedJdbc,
                                         UniversityCatalogService catalog, SessionPreparationService sessions) {
        this.jdbc = jdbc;
        this.namedJdbc = namedJdbc;
        this.catalog = catalog;
        this.sessions = sessions;
        this.store = new ImportStore(jdbc, namedJdbc);
    }

    public UniversityGroupResponse createGroup(CreateUniversityGroupRequest request) {
        store.lockCatalogTables();
        var students = studentIds(request.studentIds());
        long id = insert("""
                insert into slotwise.study_group (external_id, name) values (?, ?) returning id
                """, optionalText(request.externalId()), request.name().strip());
        addGroupMembers(id, students);
        return catalog.getGroup(id);
    }

    public UniversityGroupResponse updateGroup(long id, UpdateUniversityGroupRequest request) {
        store.lockCatalogTables();
        var previous = catalog.getGroup(id);
        checkVersion(request.expectedVersion(), previous.version());
        var students = studentIds(request.studentIds());
        var next = new UniversityGroupResponse(id, optionalText(request.externalId()), request.name().strip(),
                request.active(), previous.version(), students);
        if (previous.equals(next)) {
            return previous;
        }
        update("""
                update slotwise.study_group set external_id = ?, name = ?, active = ?, version = version + 1
                where id = ?
                """, next.externalId(), next.name(), next.active(), id);
        if (!previous.studentIds().equals(students)) {
            jdbc.update("delete from slotwise.study_group_member where study_group_id = ?", id);
            addGroupMembers(id, students);
            sessions.reconcileSelectedGroup(id);
        }
        store.invalidateSessions(Set.of(), Set.of(id), Set.of(), Set.of());
        return catalog.getGroup(id);
    }

    public void deleteGroup(long id, long expectedVersion) {
        store.lockCatalogTables();
        checkVersion(expectedVersion, catalog.getGroup(id).version());
        jdbc.update("delete from slotwise.study_group_member where study_group_id = ?", id);
        delete("delete from slotwise.study_group where id = ?", true, id);
    }

    public UniversityRoomResponse createRoom(CreateUniversityRoomRequest request) {
        store.lockCatalogTables();
        checkCapacity(request.online(), request.capacity());
        var equipment = equipmentIds(request.equipmentIds());
        long id = insert("""
                insert into slotwise.room (external_id, name, building, online, capacity)
                values (?, ?, ?, ?, ?) returning id
                """, optionalText(request.externalId()), request.name().strip(), optionalText(request.building()),
                request.online(), request.capacity());
        addRoomEquipment(id, equipment);
        return catalog.getRoom(id);
    }

    public UniversityRoomResponse updateRoom(long id, UpdateUniversityRoomRequest request) {
        store.lockCatalogTables();
        var previous = catalog.getRoom(id);
        checkVersion(request.expectedVersion(), previous.version());
        checkCapacity(request.online(), request.capacity());
        var equipment = equipmentIds(request.equipmentIds());
        var next = new UniversityRoomResponse(id, optionalText(request.externalId()), request.name().strip(),
                optionalText(request.building()), request.capacity(), request.online(), request.active(),
                previous.version(), equipment);
        if (previous.equals(next)) {
            return previous;
        }
        if (next.online() && !previous.online() && store.roomHasTimetable(id)) {
            throw conflict("ROOM_HAS_TIMETABLE", "У аудитории есть занятия. Сначала удалите их из расписания вуза");
        }
        update("""
                update slotwise.room set external_id = ?, name = ?, building = ?, online = ?, capacity = ?,
                    active = ?, version = version + 1 where id = ?
                """, next.externalId(), next.name(), next.building(), next.online(), next.capacity(), next.active(), id);
        if (!previous.equipmentIds().equals(equipment)) {
            jdbc.update("delete from slotwise.room_equipment where room_id = ?", id);
            addRoomEquipment(id, equipment);
        }
        store.invalidateSessions(Set.of(), Set.of(), Set.of(id), Set.of());
        return catalog.getRoom(id);
    }

    public void deleteRoom(long id, long expectedVersion) {
        store.lockCatalogTables();
        checkVersion(expectedVersion, catalog.getRoom(id).version());
        jdbc.update("delete from slotwise.room_equipment where room_id = ?", id);
        delete("delete from slotwise.room where id = ?", true, id);
    }

    public UniversityDisciplineResponse createDiscipline(CreateUniversityDisciplineRequest request) {
        store.lockCatalogTables();
        long id = insert("insert into slotwise.discipline (external_id, name) values (?, ?) returning id",
                optionalText(request.externalId()), request.name().strip());
        return catalog.getDiscipline(id);
    }

    public UniversityDisciplineResponse updateDiscipline(long id, UpdateUniversityDisciplineRequest request) {
        store.lockCatalogTables();
        var previous = catalog.getDiscipline(id);
        checkVersion(request.expectedVersion(), previous.version());
        var next = new UniversityDisciplineResponse(id, optionalText(request.externalId()), request.name().strip(),
                request.active(), previous.version());
        if (previous.equals(next)) {
            return previous;
        }
        update("""
                update slotwise.discipline set external_id = ?, name = ?, active = ?, version = version + 1
                where id = ?
                """, next.externalId(), next.name(), next.active(), id);
        store.invalidateSessions(Set.of(), Set.of(), Set.of(), Set.of(id));
        return catalog.getDiscipline(id);
    }

    public void deleteDiscipline(long id, long expectedVersion) {
        store.lockCatalogTables();
        checkVersion(expectedVersion, catalog.getDiscipline(id).version());
        delete("delete from slotwise.discipline where id = ?", true, id);
    }

    public UniversityEquipmentResponse createEquipment(UniversityEquipmentRequest request) {
        store.lockCatalogTables();
        long id = insert("insert into slotwise.equipment (name) values (?) returning id", request.name().strip());
        return catalog.getEquipment(id);
    }

    public UniversityEquipmentResponse updateEquipment(long id, UniversityEquipmentRequest request) {
        store.lockCatalogTables();
        var previous = catalog.getEquipment(id);
        String name = request.name().strip();
        if (previous.name().equals(name)) {
            return previous;
        }
        update("update slotwise.equipment set name = ? where id = ?", name, id);
        invalidateSessions(jdbc.queryForList("""
                select e.planning_session_id from slotwise.event_equipment ee
                join slotwise.event e on e.id = ee.event_id where ee.equipment_id = ?
                union
                select sr.planning_session_id from slotwise.room_equipment re
                join slotwise.session_room sr on sr.room_id = re.room_id where re.equipment_id = ?
                """, Long.class, id, id));
        return catalog.getEquipment(id);
    }

    public void deleteEquipment(long id) {
        store.lockCatalogTables();
        delete("delete from slotwise.equipment where id = ?", false, id);
    }

    public UniversityTeachingResponse createTeaching(UniversityTeachingRequest request) {
        store.lockCatalogTables();
        requireAccountRole(request.teacherId(), "TEACHER");
        catalog.getDiscipline(request.disciplineId());
        catalog.getGroup(request.groupId());
        long id = insert("""
                insert into slotwise.teaching (teacher_id, discipline_id, study_group_id)
                values (?, ?, ?) returning id
                """, request.teacherId(), request.disciplineId(), request.groupId());
        invalidateSessions(teachingSessions(request.groupId(), request.disciplineId()));
        return catalog.getTeaching(id);
    }

    public void deleteTeaching(long id) {
        store.lockCatalogTables();
        var link = catalog.getTeaching(id);
        if (exists("""
                select exists(select from slotwise.event e
                    join slotwise.event_participant p on p.event_id = e.id
                    where e.study_group_id = ? and e.discipline_id = ?
                      and p.account_id = ?
                      and (p.participant_role = 'DISCIPLINE_TEACHER'
                        or (p.participant_role = 'SUPERVISOR' and (
                            exists (select from slotwise.event_required_role er
                                    where er.event_id = e.id and er.participant_role = 'DISCIPLINE_TEACHER')
                            or (e.granularity is null and exists (
                                select from slotwise.event_type_participant_role tr
                                where tr.event_type_id = e.event_type_id
                                  and tr.participant_role = 'DISCIPLINE_TEACHER'))))))
                """, link.groupId(), link.disciplineId(), link.teacherId())) {
            throw inUse(false);
        }
        delete("delete from slotwise.teaching where id = ?", false, id);
        invalidateSessions(teachingSessions(link.groupId(), link.disciplineId()));
    }

    public UniversitySupervisionResponse createSupervision(UniversitySupervisionRequest request) {
        store.lockCatalogTables();
        requireAccountRole(request.studentId(), "STUDENT");
        requireAccountRole(request.supervisorId(), "TEACHER");
        update("insert into slotwise.supervision (student_id, supervisor_id) values (?, ?)",
                request.studentId(), request.supervisorId());
        invalidateSessions(studentEventSessions(request.studentId()));
        return catalog.getSupervision(request.studentId(), request.supervisorId());
    }

    public void deleteSupervision(long studentId, long supervisorId) {
        store.lockCatalogTables();
        catalog.getSupervision(studentId, supervisorId);
        if (exists("""
                select exists(select from slotwise.event_participant s
                    join slotwise.event_participant p on s.event_id = p.event_id
                    where s.account_id = ? and s.participant_role = 'STUDENT'
                      and p.account_id = ? and p.participant_role = 'SUPERVISOR')
                """, studentId, supervisorId)) {
            throw inUse(false);
        }
        delete("delete from slotwise.supervision where student_id = ? and supervisor_id = ?",
                false, studentId, supervisorId);
        invalidateSessions(studentEventSessions(studentId));
    }

    public UniversityTimetableEntryResponse createTimetableEntry(UniversityTimetableEntryRequest request) {
        store.lockCatalogTables();
        var entry = timetable(0, request);
        long id = insert("""
                insert into slotwise.timetable_entry (external_id, account_id, room_id, starts_at, ends_at, description)
                values (?, ?, ?, ?, ?, ?) returning id
                """, timetableFields(entry));
        invalidateSessions(timetableSessions(entry));
        return catalog.getTimetableEntry(id);
    }

    public UniversityTimetableEntryResponse updateTimetableEntry(long id, UniversityTimetableEntryRequest request) {
        store.lockCatalogTables();
        var previous = catalog.getTimetableEntry(id);
        var next = timetable(id, request);
        if (previous.equals(next)) {
            return previous;
        }
        update("""
                update slotwise.timetable_entry set external_id = ?, account_id = ?, room_id = ?,
                    starts_at = ?, ends_at = ?, description = ? where id = ?
                """, next.externalId(), next.accountId(), next.roomId(), next.startsAt().atOffset(ZoneOffset.UTC),
                next.endsAt().atOffset(ZoneOffset.UTC), next.description(), next.id());
        var affected = new HashSet<>(timetableSessions(previous));
        affected.addAll(timetableSessions(next));
        invalidateSessions(List.copyOf(affected));
        return catalog.getTimetableEntry(id);
    }

    public void deleteTimetableEntry(long id) {
        store.lockCatalogTables();
        var previous = catalog.getTimetableEntry(id);
        delete("delete from slotwise.timetable_entry where id = ?", false, id);
        invalidateSessions(timetableSessions(previous));
    }

    private UniversityTimetableEntryResponse timetable(long id, UniversityTimetableEntryRequest request) {
        Long account = request.accountId();
        Long room = request.roomId();
        if ((account == null) == (room == null)) {
            throw invalid("INVALID_TIMETABLE_TARGET", "Укажите либо пользователя, либо аудиторию");
        }
        Instant start = request.startsAt().truncatedTo(ChronoUnit.MICROS);
        Instant end = request.endsAt().truncatedTo(ChronoUnit.MICROS);
        if (!ImportService.validTimetableInterval(start, end)) {
            throw invalid("INVALID_TIMETABLE_INTERVAL", "Укажите корректные даты. Окончание должно быть позже начала");
        }
        if (room != null && catalog.getRoom(room).online()) {
            throw invalid("ONLINE_ROOM_TIMETABLE", "Занятия можно добавить только для очной аудитории");
        }
        if (account != null && !exists("select exists(select from slotwise.account where id = ?)", account)) {
            throw invalid("INVALID_UNIVERSITY_REFERENCE", "Пользователь не найден");
        }
        if (exists("""
                select exists(select from slotwise.timetable_entry
                    where account_id is not distinct from ? and room_id is not distinct from ?
                      and starts_at = ? and ends_at = ? and id <> ?)
                """, account, room, start.atOffset(ZoneOffset.UTC), end.atOffset(ZoneOffset.UTC), id)) {
            throw duplicate();
        }
        return new UniversityTimetableEntryResponse(id, optionalText(request.externalId()), account, room,
                start, end, optionalText(request.description()));
    }

    private static Object[] timetableFields(UniversityTimetableEntryResponse entry) {
        return new Object[]{entry.externalId(), entry.accountId(), entry.roomId(),
                entry.startsAt().atOffset(ZoneOffset.UTC), entry.endsAt().atOffset(ZoneOffset.UTC), entry.description()};
    }

    private List<Long> timetableSessions(UniversityTimetableEntryResponse entry) {
        return jdbc.queryForList("""
                select s.id from slotwise.planning_session s
                where s.starts_at < ? and s.ends_at > ?
                  and (exists (select from slotwise.session_participant p
                               where p.planning_session_id = s.id and p.account_id = ?)
                    or exists (select from slotwise.session_room r
                               where r.planning_session_id = s.id and r.room_id = ?))
                """, Long.class, entry.endsAt().atOffset(ZoneOffset.UTC), entry.startsAt().atOffset(ZoneOffset.UTC),
                entry.accountId(), entry.roomId());
    }

    private List<Long> teachingSessions(long group, long discipline) {
        return jdbc.queryForList("""
                select distinct planning_session_id from slotwise.event where study_group_id = ? and discipline_id = ?
                """, Long.class, group, discipline);
    }

    private List<Long> studentEventSessions(long student) {
        return jdbc.queryForList("""
                select distinct planning_session_id from slotwise.event_participant
                where account_id = ? and participant_role = 'STUDENT'
                """, Long.class, student);
    }

    private void invalidateSessions(List<Long> ids) {
        if (!ids.isEmpty()) {
            namedJdbc.update("""
                    update slotwise.planning_session set input_version = input_version + 1, version = version + 1
                    where id in (:ids)
                    """, Map.of("ids", ids));
        }
    }

    private List<Long> studentIds(List<Long> ids) {
        var students = ids.stream().distinct().sorted().toList();
        if (!students.isEmpty() && !namedJdbc.queryForList("""
                select id from slotwise.account where id in (:ids) and role = 'STUDENT' order by id
                """, Map.of("ids", students), Long.class).equals(students)) {
            throw invalid("INVALID_UNIVERSITY_REFERENCE", "Проверьте, что все участники группы существуют и являются студентами");
        }
        return students;
    }

    private List<Long> equipmentIds(List<Long> ids) {
        var equipment = ids.stream().distinct().sorted().toList();
        if (!equipment.isEmpty() && !namedJdbc.queryForList("""
                select id from slotwise.equipment where id in (:ids) order by id
                """, Map.of("ids", equipment), Long.class).equals(equipment)) {
            throw invalid("INVALID_UNIVERSITY_REFERENCE", "Проверьте, что всё оборудование есть в справочнике");
        }
        return equipment;
    }

    private void requireAccountRole(long id, String role) {
        if (!exists("select exists(select from slotwise.account where id = ? and role = ?)", id, role)) {
            throw invalid("INVALID_UNIVERSITY_REFERENCE", "Пользователь не найден или у него неподходящая роль");
        }
    }

    private void addGroupMembers(long id, List<Long> students) {
        jdbc.batchUpdate("insert into slotwise.study_group_member (study_group_id, account_id) values (?, ?)",
                students.stream().map(student -> new Object[]{id, student}).toList());
    }

    private void addRoomEquipment(long id, List<Long> equipment) {
        jdbc.batchUpdate("insert into slotwise.room_equipment (room_id, equipment_id) values (?, ?)",
                equipment.stream().map(item -> new Object[]{id, item}).toList());
    }

    private boolean exists(String sql, Object... args) {
        return Boolean.TRUE.equals(jdbc.queryForObject(sql, Boolean.class, args));
    }

    private long insert(String sql, Object... args) {
        try {
            return Objects.requireNonNull(jdbc.queryForObject(sql, Long.class, args));
        } catch (DuplicateKeyException exception) {
            throw duplicate();
        }
    }

    private void update(String sql, Object... args) {
        try {
            jdbc.update(sql, args);
        } catch (DuplicateKeyException exception) {
            throw duplicate();
        }
    }

    private void delete(String sql, boolean canDeactivate, Object... args) {
        try {
            if (jdbc.update(sql, args) == 0) {
                throw new ApiException(HttpStatus.NOT_FOUND, "UNIVERSITY_RECORD_NOT_FOUND", "Запись справочника не найдена");
            }
        } catch (DataIntegrityViolationException exception) {
            if (exception.getMostSpecificCause() instanceof SQLException sqlError
                    && "23503".equals(sqlError.getSQLState())) {
                throw inUse(canDeactivate);
            }
            throw exception;
        }
    }

    private static void checkVersion(long expected, long actual) {
        if (expected != actual) {
            throw conflict("STALE_UNIVERSITY_RECORD_VERSION", "Запись изменилась. Обновите данные и повторите запрос");
        }
    }

    private static void checkCapacity(boolean online, Integer capacity) {
        if (online && capacity != null || !online && (capacity == null || capacity < 1)) {
            throw invalid("INVALID_ROOM_CAPACITY", "Для очной аудитории укажите вместимость, для онлайн-аудитории оставьте её пустой");
        }
    }

    private static String optionalText(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }

    private static ApiException invalid(String code, String message) {
        return new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, code, message);
    }

    private static ApiException conflict(String code, String message) {
        return new ApiException(HttpStatus.CONFLICT, code, message);
    }

    private static ApiException duplicate() {
        return conflict("UNIVERSITY_RECORD_CONFLICT", "Такая запись справочника уже существует");
    }

    private static ApiException inUse(boolean canDeactivate) {
        String message = canDeactivate ? "Запись используется. Отключите её вместо удаления" : "Запись используется. Удаление невозможно";
        return conflict("UNIVERSITY_RECORD_IN_USE", message);
    }
}

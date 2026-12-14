package ru.vk.itmo.scheduler.slotwise.eventtype;

import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import ru.vk.itmo.scheduler.slotwise.common.ApiException;
import ru.vk.itmo.scheduler.slotwise.common.api.PageResponse;
import ru.vk.itmo.scheduler.slotwise.eventtype.api.dto.CreateEventTypeRequest;
import ru.vk.itmo.scheduler.slotwise.eventtype.api.dto.EventTypeDependency;
import ru.vk.itmo.scheduler.slotwise.eventtype.api.dto.EventTypeResponse;
import ru.vk.itmo.scheduler.slotwise.planning.PlanningException;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Service
@RequiredArgsConstructor
public class EventTypeCatalog {
    private final JdbcClient jdbc;

    private static final String SELECT = """
            select t.*,
                   array(select participant_role from slotwise.event_type_participant_role
                         where event_type_id=t.id order by participant_role) as roles,
                   array(select equipment_id from slotwise.event_type_equipment
                         where event_type_id=t.id order by equipment_id) as equipment
            from slotwise.event_type t
            """;

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public PageResponse<EventTypeResponse> list(String search, Boolean active, int page, int size) {
        String filters = """
                 where (:search = '' or strpos(lower(t.name), lower(:search)) > 0)
                   and (cast(:active as boolean) is null or t.active=:active)
                """;
        String query = search == null ? "" : search.strip();
        long total = jdbc.sql("select count(*) from slotwise.event_type t" + filters)
                .param("search", query).param("active", active).query(Long.class).single();
        var rows = jdbc.sql(SELECT + filters + " order by t.id limit :size offset :offset")
                .param("search", query).param("active", active).param("size", size).param("offset", (long) page * size)
                .query(EventTypeCatalog::template).list();
        return new PageResponse<>(rows.stream().map(this::response).toList(), total, page, size);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public EventTypeResponse get(long id) {
        return jdbc.sql(SELECT + " where t.id=:id").param("id", id)
                .query(EventTypeCatalog::template).optional().map(this::response).orElseThrow(EventTypeCatalog::notFound);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public EventTypeResponse getForCreation(long id) {
        // Read the template and its relations after waiting for any concurrent template update to commit.
        jdbc.sql("select id from slotwise.event_type where id=:id for share")
                .param("id", id).query(Long.class).optional().orElseThrow(EventTypeCatalog::notFound);
        return get(id);
    }

    @Transactional
    public EventTypeResponse create(CreateEventTypeRequest request) {
        lockCatalog();
        validate(request, null);
        long id = fields("""
                insert into slotwise.event_type (name,default_duration_minutes,granularity,preparation_days,
                    default_format,commission_size,requires_chair,active)
                values (:name,:duration,:granularity,:preparation,:format,:commission,:chair,:active)
                returning id
                """, request).query(Long.class).single();
        writeRelations(id, request);
        return get(id);
    }

    @Transactional
    public EventTypeResponse update(long id, long expectedVersion, CreateEventTypeRequest request) {
        lockCatalog();
        requireVersion(id, expectedVersion);
        validate(request, id);
        preserveLegacyDefaults(id);
        fields("""
                update slotwise.event_type set name=:name,default_duration_minutes=:duration,granularity=:granularity,
                    preparation_days=:preparation,default_format=:format,commission_size=:commission,
                    requires_chair=:chair,active=:active,version=version+1
                where id=:id
                """, request).param("id", id).update();
        clearRelations(id);
        writeRelations(id, request);
        return get(id);
    }

    @Transactional
    public void delete(long id, long expectedVersion) {
        lockCatalog();
        requireVersion(id, expectedVersion);
        if (jdbc.sql("""
                select exists(select from slotwise.event where event_type_id=:id)
                    or exists(select from slotwise.event_template_dependency where predecessor_type_id=:id)
                    or exists(select from slotwise.event_type_dependency where predecessor_type_id=:id)
                """).param("id", id).query(Boolean.class).single()) {
            throw new PlanningException(HttpStatus.CONFLICT, "EVENT_TYPE_IN_USE",
                    "Тип используется в событиях или зависимостях. Его можно скрыть из выбора");
        }
        clearRelations(id);
        jdbc.sql("delete from slotwise.event_type where id=:id").param("id", id).update();
    }

    private void lockCatalog() {
        // Serialize graph edits so concurrent changes cannot both pass cycle validation.
        jdbc.sql("lock table slotwise.event_type in share row exclusive mode").update();
    }

    private void requireVersion(long id, long expectedVersion) {
        long current = jdbc.sql("select version from slotwise.event_type where id=:id for update")
                .param("id", id).query(Long.class).optional().orElseThrow(EventTypeCatalog::notFound);
        if (current != expectedVersion) {
            throw new PlanningException(HttpStatus.CONFLICT, "STALE_EVENT_TYPE_VERSION",
                    "Тип события изменился. Обновите данные и повторите запрос");
        }
    }

    private void validate(CreateEventTypeRequest request, Long id) {
        if (jdbc.sql("""
                select exists(select from slotwise.event_type where name=:name and id is distinct from :id)
                """).param("name", request.name().strip()).param("id", id, Types.BIGINT)
                .query(Boolean.class).single()) {
            throw new PlanningException(HttpStatus.CONFLICT, "EVENT_TYPE_NAME_TAKEN", "Тип с таким названием уже есть");
        }
        if (new HashSet<>(request.participantRoles()).size() != request.participantRoles().size()) {
            throw invalid("DUPLICATE_EVENT_TYPE_ROLE", "Роли участников не должны повторяться");
        }
        if (!request.equipmentIds().isEmpty()) {
            var equipment = jdbc.sql("select id from slotwise.equipment where id in (:ids) order by id for key share")
                    .param("ids", request.equipmentIds()).query(Long.class).list();
            if (equipment.size() != request.equipmentIds().size()) {
                throw invalid("INVALID_EVENT_TYPE_EQUIPMENT", "Укажите существующее оборудование без повторов");
            }
        }
        var predecessors = request.dependencies().stream().map(EventTypeDependency::predecessorTypeId).toList();
        if (!predecessors.isEmpty()) {
            long found = jdbc.sql("select count(*) from slotwise.event_type where id in (:ids)")
                    .param("ids", predecessors).query(Long.class).single();
            if (found != predecessors.size()) {
                throw invalid("INVALID_EVENT_TYPE_DEPENDENCY", "Укажите существующие типы в зависимостях без повторов");
            }
            if (id != null) {
                requireAcyclic(id, new HashSet<>(predecessors));
            }
        }
    }

    private void requireAcyclic(long id, Set<Long> predecessors) {
        var successors = new HashMap<Long, List<Long>>();
        jdbc.sql("""
                select predecessor_type_id,successor_type_id from slotwise.event_type_dependency
                order by predecessor_type_id,successor_type_id
                """).query((rs, row) -> new Edge(rs.getLong(1), rs.getLong(2))).list()
                .forEach(edge -> successors.computeIfAbsent(edge.predecessor(), ignored -> new ArrayList<>())
                        .add(edge.successor()));
        var queue = new ArrayDeque<Long>();
        var previous = new HashMap<Long, Long>();
        queue.add(id);
        previous.put(id, id);
        while (!queue.isEmpty()) {
            long current = queue.removeFirst();
            if (predecessors.contains(current)) {
                var cycle = new ArrayList<Long>();
                for (long step = current; step != id; step = previous.get(step)) {
                    cycle.add(step);
                }
                cycle.add(id);
                Collections.reverse(cycle);
                cycle.add(id);
                throw new ApiException(HttpStatus.BAD_REQUEST, "EVENT_TYPE_DEPENDENCY_CYCLE",
                        "Зависимости типов событий образуют цикл", Map.of("cycle", cycle));
            }
            for (long successor : successors.getOrDefault(current, List.of())) {
                if (previous.putIfAbsent(successor, current) == null) {
                    queue.addLast(successor);
                }
            }
        }
    }

    private void preserveLegacyDefaults(long id) {
        jdbc.sql("""
                insert into slotwise.event_required_role (event_id,participant_role)
                select e.id,r.participant_role from slotwise.event e
                join slotwise.event_type_participant_role r on r.event_type_id=e.event_type_id
                where e.event_type_id=:id and e.granularity is null
                on conflict do nothing
                """).param("id", id).update();
        jdbc.sql("""
                update slotwise.event e set granularity=t.granularity from slotwise.event_type t
                where t.id=:id and e.event_type_id=t.id and e.granularity is null
                """).param("id", id).update();
    }

    private JdbcClient.StatementSpec fields(String sql, CreateEventTypeRequest request) {
        return jdbc.sql(sql).param("name", request.name().strip()).param("duration", request.defaultDurationMinutes())
                .param("granularity", request.granularity().name()).param("preparation", request.preparationDays())
                .param("format", request.defaultFormat().name()).param("commission", request.commissionSize())
                .param("chair", request.requiresChair()).param("active", request.active());
    }

    private void clearRelations(long id) {
        jdbc.sql("delete from slotwise.event_type_dependency where successor_type_id=:id").param("id", id).update();
        jdbc.sql("delete from slotwise.event_type_participant_role where event_type_id=:id").param("id", id).update();
        jdbc.sql("delete from slotwise.event_type_equipment where event_type_id=:id").param("id", id).update();
    }

    private void writeRelations(long id, CreateEventTypeRequest request) {
        for (var role : request.participantRoles()) {
            jdbc.sql("insert into slotwise.event_type_participant_role values (:id,:role)")
                    .param("id", id).param("role", role.name()).update();
        }
        for (long equipment : request.equipmentIds()) {
            jdbc.sql("insert into slotwise.event_type_equipment values (:id,:equipment)")
                    .param("id", id).param("equipment", equipment).update();
        }
        for (var dependency : request.dependencies()) {
            jdbc.sql("""
                    insert into slotwise.event_type_dependency
                        (successor_type_id,predecessor_type_id,min_gap_days,max_gap_days)
                    values (:id,:predecessor,:min,:max)
                    """).param("id", id).param("predecessor", dependency.predecessorTypeId())
                    .param("min", dependency.minGapDays()).param("max", dependency.maxGapDays()).update();
        }
    }

    private static PlanningException notFound() {
        return new PlanningException(HttpStatus.NOT_FOUND, "EVENT_TYPE_NOT_FOUND", "Тип события не найден");
    }

    private static PlanningException invalid(String code, String message) {
        return new PlanningException(HttpStatus.BAD_REQUEST, code, message);
    }

    private record Edge(long predecessor, long successor) {
    }

    private EventTypeResponse response(Template t) {
        var dependencies = jdbc.sql("""
                select predecessor_type_id,min_gap_days,max_gap_days from slotwise.event_type_dependency
                where successor_type_id=:id order by predecessor_type_id
                """).param("id", t.id()).query((rs, row) -> new EventTypeDependency(rs.getLong(1), rs.getInt(2),
                        rs.getObject(3, Integer.class))).list();
        return new EventTypeResponse(t.id(), t.name(), t.duration(), t.granularity(), t.preparationDays(), t.format(),
                t.commissionSize(), t.requiresChair(), t.active(), t.roles(), t.equipment(), dependencies, t.version());
    }

    private static Template template(ResultSet rs, int row) throws SQLException {
        var roles = Arrays.stream((String[]) rs.getArray("roles").getArray()).map(ParticipantRole::valueOf).toList();
        return new Template(rs.getLong("id"), rs.getString("name"), rs.getInt("default_duration_minutes"),
                EventGranularity.valueOf(rs.getString("granularity")), rs.getInt("preparation_days"),
                EventFormat.valueOf(rs.getString("default_format")), rs.getInt("commission_size"),
                rs.getBoolean("requires_chair"), rs.getBoolean("active"), roles,
                List.of((Long[]) rs.getArray("equipment").getArray()), rs.getLong("version"));
    }

    private record Template(long id, String name, int duration, EventGranularity granularity, int preparationDays,
                            EventFormat format, int commissionSize, boolean requiresChair, boolean active,
                            List<ParticipantRole> roles, List<Long> equipment, long version) {
    }
}

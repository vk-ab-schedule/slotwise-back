package ru.vk.itmo.scheduler.slotwise.request;

import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import ru.vk.itmo.scheduler.slotwise.common.ApiException;
import ru.vk.itmo.scheduler.slotwise.planning.CollectionStatus;
import ru.vk.itmo.scheduler.slotwise.planning.PlanningSessionEntity;
import ru.vk.itmo.scheduler.slotwise.planning.PlanningSessionRepository;
import ru.vk.itmo.scheduler.slotwise.request.api.ChangeRequestDecision;
import ru.vk.itmo.scheduler.slotwise.request.api.ChangeRequestInput;
import ru.vk.itmo.scheduler.slotwise.request.api.ChangeRequestPreview;
import ru.vk.itmo.scheduler.slotwise.request.api.ChangeRequestPreview.AffectedEvent;
import ru.vk.itmo.scheduler.slotwise.request.api.ChangeRequestResponse;
import ru.vk.itmo.scheduler.slotwise.request.api.ChangeRequestSubmission;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Objects;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
public class ChangeRequestService {
    private static final String REQUESTS = """
            select r.*, concat_ws(' ', a.last_name, a.first_name, a.patronymic) as requester_name
            from slotwise.change_request r
            join slotwise.account a on a.id = r.requester_id
            where r.planning_session_id = :session
            """;

    private final JdbcClient jdbc;
    private final PlanningSessionRepository sessions;
    private final Clock clock;

    public List<ChangeRequestResponse> list(long sessionId, long user, boolean organizer) {
        var session = session(sessionId, false);
        if (organizer) {
            requireOwner(session, user);
        }

        var query = jdbc.sql(REQUESTS + (organizer ? "" : " and r.requester_id = :user")
                        + " order by r.created_at desc, r.id desc")
                .param("session", sessionId);
        if (!organizer) {
            query.param("user", user);
        }
        var rows = query.query(ChangeRequestService::row).list();
        var publication = currentPublication(sessionId);
        var eventsByRequester = new HashMap<Long, List<AffectedEvent>>();
        if (!organizer && rows.isEmpty()) {
            requireAudience(sessionId, user, publishedEvents(sessionId, user, publication));
        }
        return rows.stream()
                .map(row -> row.response(eventsByRequester.computeIfAbsent(row.requesterId(),
                        requester -> publishedEvents(sessionId, requester, publication))))
                .toList();
    }

    public ChangeRequestPreview.Published preview(long sessionId, long user, ChangeRequestInput request) {
        Instant now = clock.instant();
        var session = session(sessionId, false);
        var publication = currentPublication(sessionId);
        var events = publishedEvents(sessionId, user, publication);
        requireAudience(sessionId, user, events);
        requireClosed(session, now);
        var period = target(events, request, now);
        return new ChangeRequestPreview.Published(publication, period.startsAt(), period.endsAt(), period.affectedEvents());
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Submission create(long sessionId, long user, ChangeRequestSubmission request) {
        // Serialize submissions, decisions, availability edits and publications for this session.
        var session = session(sessionId, true);
        Instant now = clock.instant();
        var publication = currentPublication(sessionId);
        var expected = request.expectedPublishedVariantId();
        var events = publishedEvents(sessionId, user, expected);
        requireAudience(sessionId, user, events);
        requireClosed(session, now);
        if (!Objects.equals(publication, expected)) {
            throw new ApiException(HttpStatus.CONFLICT, "PUBLICATION_CHANGED",
                    "Расписание изменилось. Проверьте затронутые события и подтвердите запрос заново.");
        }
        var target = target(events, request.target(), now);
        var duplicate = jdbc.sql(REQUESTS + """
                 and r.requester_id = :user and r.status = 'PENDING'
                 and r.starts_at = :start and r.ends_at = :end
                 order by r.id limit 1
                """).param("session", sessionId).param("user", user)
                .param("start", Timestamp.from(target.startsAt())).param("end", Timestamp.from(target.endsAt()))
                .query(ChangeRequestService::row).optional();
        if (duplicate.isPresent()) {
            return new Submission(duplicate.get().response(events), false);
        }
        long id = jdbc.sql("""
                insert into slotwise.change_request (planning_session_id, requester_id, event_id, starts_at, ends_at, reason)
                values (:session, :user, :event, :start, :end, :reason)
                returning id
                """).param("session", sessionId).param("user", user).param("event", request.eventId(), Types.BIGINT)
                .param("start", Timestamp.from(target.startsAt())).param("end", Timestamp.from(target.endsAt()))
                .param("reason", request.reason().strip()).query(Long.class).single();
        return new Submission(find(sessionId, id).response(events), true);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ChangeRequestResponse decide(long sessionId, long requestId, long user, ChangeRequestDecision decision) {
        var session = session(sessionId, true);
        requireOwner(session, user);
        var row = find(sessionId, requestId);
        if (row.version() != decision.expectedVersion() || row.status() != ChangeRequestStatus.PENDING) {
            throw new ApiException(HttpStatus.CONFLICT, "CHANGE_REQUEST_CHANGED",
                    "Запрос уже рассмотрен или изменился. Обновите список запросов.");
        }
        Instant now = clock.instant();
        if (decision.status() == ChangeRequestDecision.Decision.ACCEPTED) {
            if (!row.endsAt().isAfter(now)) {
                throw new ApiException(HttpStatus.CONFLICT, "CHANGE_REQUEST_EXPIRED", "Период запроса уже прошёл");
            }
            registerUnavailability(row);
            session.setInputVersion(Math.incrementExact(session.getInputVersion()));
        }
        jdbc.sql("""
                update slotwise.change_request
                set status = :status, decision_comment = :comment, decided_by = :user,
                    decided_at = :now, version = version + 1
                where id = :id
                """).param("status", decision.status().name()).param("comment", decision.comment().strip())
                .param("user", user).param("now", Timestamp.from(now)).param("id", requestId).update();
        return find(sessionId, requestId).response(publishedEvents(sessionId, row.requesterId(), currentPublication(sessionId)));
    }

    private void registerUnavailability(RequestRow row) {
        jdbc.sql("""
                insert into slotwise.busy_interval (planning_session_id, account_id, starts_at, ends_at, importance)
                select :session, :user, :start, :end, 'CRITICAL'
                where exists (select from slotwise.session_participant
                              where planning_session_id = :session and account_id = :user)
                  and not exists (
                    select from slotwise.busy_interval where planning_session_id = :session and account_id = :user
                      and starts_at = :start and ends_at = :end and importance = 'CRITICAL')
                """).param("session", row.sessionId()).param("user", row.requesterId())
                .param("start", Timestamp.from(row.startsAt())).param("end", Timestamp.from(row.endsAt())).update();
        jdbc.sql("""
                update slotwise.session_participant set calendar_revision = calendar_revision + 1
                where planning_session_id = :session and account_id = :user
                """).param("session", row.sessionId()).param("user", row.requesterId()).update();
    }

    private PlanningSessionEntity session(long id, boolean lock) {
        return (lock ? sessions.findForUpdate(id) : sessions.findById(id))
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "SESSION_NOT_FOUND", "Сессия не найдена"));
    }

    private static void requireOwner(PlanningSessionEntity session, long user) {
        if (session.getOrganizerId() != user) {
            throw new AccessDeniedException("Не владелец сессии");
        }
    }

    private void requireAudience(long sessionId, long user, List<AffectedEvent> published) {
        if (!published.isEmpty()) {
            return;
        }
        boolean member = jdbc.sql("""
                select exists(select from slotwise.session_participant
                    where planning_session_id = :session and account_id = :user)
                """).param("session", sessionId).param("user", user).query(Boolean.class).single();
        if (!member) {
            throw new AccessDeniedException("Не участник сессии");
        }
    }

    private Long currentPublication(long session) {
        return jdbc.sql("""
                select id from slotwise.schedule_variant
                where planning_session_id = :session and status = 'PUBLISHED'
                """).param("session", session).query(Long.class).optional().orElse(null);
    }

    private static void requireClosed(PlanningSessionEntity session, Instant now) {
        if (session.getCollectionStatus() != CollectionStatus.CLOSED && now.isBefore(session.getCollectionEndsAt())) {
            throw new ApiException(HttpStatus.CONFLICT, "COLLECTION_NOT_CLOSED", "Запросы на перенос доступны после закрытия сбора");
        }
    }

    private RequestRow find(long session, long id) {
        return jdbc.sql(REQUESTS + " and r.id = :id").param("session", session).param("id", id)
                .query(ChangeRequestService::row).optional()
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "CHANGE_REQUEST_NOT_FOUND", "Запрос не найден"));
    }

    private List<AffectedEvent> publishedEvents(long session, long user, Long variant) {
        if (variant == null) {
            return List.of();
        }
        return jdbc.sql("""
                select a.event_id, a.published_event->'assignment'->>'title' as title, a.starts_at, a.ends_at
                from slotwise.schedule_variant v
                join slotwise.assignment a on a.schedule_variant_id = v.id and a.status = 'ASSIGNED'
                where v.planning_session_id = :session and v.id = :variant
                  and v.status in ('PUBLISHED', 'SUPERSEDED')
                  and ((a.published_event->'assignment'->'participants') @>
                            jsonb_build_array(jsonb_build_object('accountId', cast(:user as bigint)))
                       or (a.published_event->'assignment'->'commissionMembers') @>
                            jsonb_build_array(jsonb_build_object('accountId', cast(:user as bigint))))
                order by a.starts_at, a.event_id
                """).param("session", session).param("user", user).param("variant", variant)
                .query((rs, row) -> new AffectedEvent(rs.getLong("event_id"), rs.getString("title"),
                        instant(rs, "starts_at"), instant(rs, "ends_at"))).list();
    }

    private static ChangeRequestPreview target(List<AffectedEvent> events, ChangeRequestInput input, Instant now) {
        if (input.eventId() != null) {
            var event = events.stream().filter(item -> item.eventId() == input.eventId()).findFirst()
                    .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "PUBLISHED_EVENT_NOT_FOUND",
                            "Назначение не найдено в вашем опубликованном расписании"));
            if (!event.startsAt().isAfter(now)) {
                throw new ApiException(HttpStatus.CONFLICT, "EVENT_ALREADY_STARTED", "Событие уже началось");
            }
            return period(events, event.startsAt(), event.endsAt());
        }
        var result = period(events.stream().filter(event -> event.startsAt().isAfter(now)).toList(),
                input.startsAt(), input.endsAt());
        if (result.affectedEvents().isEmpty()) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "NO_AFFECTED_EVENTS",
                    "В выбранном периоде нет ваших предстоящих опубликованных событий");
        }
        return result;
    }

    private static ChangeRequestPreview period(List<AffectedEvent> events, Instant start, Instant end) {
        return new ChangeRequestPreview(start, end, events.stream()
                .filter(event -> event.startsAt().isBefore(end) && event.endsAt().isAfter(start)).toList());
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        var timestamp = rs.getTimestamp(column);
        return timestamp == null ? null : timestamp.toInstant();
    }

    private static RequestRow row(ResultSet rs, int index) throws SQLException {
        return new RequestRow(rs.getLong("id"), rs.getLong("planning_session_id"), rs.getLong("requester_id"),
                rs.getString("requester_name"), rs.getObject("event_id", Long.class), rs.getString("reason"),
                ChangeRequestStatus.valueOf(rs.getString("status")), instant(rs, "starts_at"), instant(rs, "ends_at"),
                rs.getString("decision_comment"), instant(rs, "decided_at"), instant(rs, "created_at"), rs.getLong("version"));
    }

    public record Submission(ChangeRequestResponse request, boolean created) {
    }

    private record RequestRow(long id, long sessionId, long requesterId, String requesterName, Long eventId, String reason,
                              ChangeRequestStatus status, Instant startsAt, Instant endsAt, String decisionComment,
                              Instant decidedAt, Instant createdAt, long version) {
        ChangeRequestResponse response(List<AffectedEvent> events) {
            return new ChangeRequestResponse(id, sessionId, requesterId, requesterName, eventId, reason, status,
                    period(events, startsAt, endsAt), decisionComment, decidedAt, createdAt, version);
        }
    }
}

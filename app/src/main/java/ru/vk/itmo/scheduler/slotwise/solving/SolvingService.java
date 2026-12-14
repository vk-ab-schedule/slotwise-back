package ru.vk.itmo.scheduler.slotwise.solving;

import com.fasterxml.jackson.annotation.JsonAutoDetect.Visibility;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import ru.vk.itmo.scheduler.slotwise.common.ApiException;
import ru.vk.itmo.scheduler.slotwise.common.api.ApiIssue;
import ru.vk.itmo.scheduler.slotwise.common.api.IssueSeverity;
import ru.vk.itmo.scheduler.slotwise.domain.Assignment;
import ru.vk.itmo.scheduler.slotwise.domain.Event;
import ru.vk.itmo.scheduler.slotwise.domain.Problem;
import ru.vk.itmo.scheduler.slotwise.domain.TimeGrid;
import ru.vk.itmo.scheduler.slotwise.domain.precheck.PrecheckIssue;
import ru.vk.itmo.scheduler.slotwise.domain.precheck.Prechecks;
import ru.vk.itmo.scheduler.slotwise.domain.reschedule.MinChangesRescheduler;
import ru.vk.itmo.scheduler.slotwise.domain.reschedule.PartialRescheduler;
import ru.vk.itmo.scheduler.slotwise.domain.solver.SolveParams;
import ru.vk.itmo.scheduler.slotwise.domain.validation.Violation;
import ru.vk.itmo.scheduler.slotwise.planning.CollectionStatus;
import ru.vk.itmo.scheduler.slotwise.planning.PlanningSessionEntity;
import ru.vk.itmo.scheduler.slotwise.planning.PlanningSessionRepository;
import ru.vk.itmo.scheduler.slotwise.solving.api.dto.PrecheckRequest;
import ru.vk.itmo.scheduler.slotwise.solving.api.dto.PrecheckResponse;
import ru.vk.itmo.scheduler.slotwise.solving.api.dto.RescheduleAffectedResponse;
import ru.vk.itmo.scheduler.slotwise.solving.api.dto.RescheduleMode;
import ru.vk.itmo.scheduler.slotwise.solving.api.dto.RescheduleRequest;
import ru.vk.itmo.scheduler.slotwise.solving.api.dto.SolveRequest;
import ru.vk.itmo.scheduler.slotwise.solving.api.dto.SolverDescriptorResponse;
import ru.vk.itmo.scheduler.slotwise.solving.api.dto.SolverJobResponse;
import ru.vk.itmo.scheduler.slotwise.solving.api.dto.SolverParameters;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Prechecks and manual calculations of a session (UX-11). Only the organizer who owns the session may use them.
 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class SolvingService {
    private static final List<SolverDescriptorResponse> SOLVERS = List.of(
            new SolverDescriptorResponse(SolverAlgorithm.GREEDY, "Жадный алгоритм",
                    "Ставит события по очереди, от самых трудных: мгновенно, но оставляет больше окон", true, false),
            new SolverDescriptorResponse(SolverAlgorithm.CP_SAT, "CP-SAT",
                    "Ищет лучшее расписание в пределах лимита времени и оценивает, насколько можно улучшить штраф",
                    true, true),
            new SolverDescriptorResponse(SolverAlgorithm.TIMEFOLD, "Timefold",
                    "Улучшает расписание локальным поиском в пределах лимита времени", true, false));
    private static final List<SolverJobStatus> ACTIVE = List.of(SolverJobStatus.QUEUED, SolverJobStatus.RUNNING);
    // The snapshot records the input as the solver got it and is not read back, so the fields are written as they are.
    private static final JsonMapper SNAPSHOT = JsonMapper.builder()
            .changeDefaultVisibility(checker -> checker.withFieldVisibility(Visibility.ANY)
                    .withGetterVisibility(Visibility.NONE).withIsGetterVisibility(Visibility.NONE))
            .addMixIn(Problem.class, ProblemIndexes.class)
            .addMixIn(TimeGrid.class, TimeGridIndexes.class)
            .build();

    private final PlanningSessionRepository sessions;
    private final InputSnapshotRepository snapshots;
    private final SolverJobRepository jobs;
    private final ProblemLoader loader;
    private final SolverJobRunner runner;
    private final JsonMapper json;
    private final Clock clock;

    public List<SolverDescriptorResponse> solvers() {
        return SOLVERS;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public PrecheckResponse precheck(long sessionId, long user, PrecheckRequest request) {
        var session = ownSession(sessionId, user, request.expectedInputVersion(), false);
        List<ApiIssue> issues = new ArrayList<>(Prechecks.run(loader.load(session)).stream()
                .map(SolvingService::issue).toList());
        var incomplete = loader.incompleteEvents(sessionId);
        if (!incomplete.isEmpty()) {
            issues.add(new ApiIssue("INCOMPLETE_EVENTS", "Неполные события не участвуют в расчёте: "
                    + "у них не хватает обязательных участников", IssueSeverity.WARNING, incomplete, List.of(), List.of()));
        }
        var nonRespondents = loader.nonRespondents(sessionId);
        if (!nonRespondents.isEmpty()) {
            issues.add(new ApiIssue("NOT_RESPONDED", "Участники не отправили занятость: при расчёте они свободны "
                    + "в рабочие часы, кроме пар", IssueSeverity.WARNING, List.of(), nonRespondents, List.of()));
        }
        return new PrecheckResponse(sessionId, session.getInputVersion(),
                collectionOpen(session) || !nonRespondents.isEmpty(), nonRespondents, issues);
    }

    /**
     * Queues a manual calculation. Returns an active job first (UX-11), then reuses a matching completed job.
     */
    @Transactional
    public long enqueue(long sessionId, long user, SolveRequest request) {
        var session = ownSession(sessionId, user, request.expectedInputVersion(), true);
        if (!SolverJobRunner.available(request.algorithm())) {
            throw new ApiException(HttpStatus.CONFLICT, "SOLVER_UNAVAILABLE", "Этот алгоритм пока недоступен");
        }
        var active = jobs.findFirstByPlanningSessionIdAndStatusInOrderByIdDesc(sessionId, ACTIVE);
        if (active.isPresent()) {
            return active.get().getId();
        }
        return enqueue(session, user, request, false);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Long enqueueAfterCollectionClosed(PlanningSessionEntity session, SolveRequest request) {
        return enqueue(session, session.getOrganizerId(), request, true);
    }

    private Long enqueue(PlanningSessionEntity session, long user, SolveRequest request, boolean onCollectionClose) {
        long sessionId = session.getId();
        Long baseVariantId = request.baseVariantId();
        Long baseVariantVersion = baseVariantId == null ? null : loader.lockVariantVersion(baseVariantId, sessionId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "VARIANT_NOT_FOUND",
                        "Базовый вариант не найден в этой сессии"));
        var parameters = new JobParameters(request.timeLimitSeconds(), request.seed(), baseVariantId,
                baseVariantVersion, null, null, null);
        String parametersJson = json.writeValueAsString(parameters);
        var snapshot = snapshots.findByPlanningSessionIdAndInputVersion(sessionId, session.getInputVersion());
        var existing = snapshot.flatMap(value ->
                jobs.findReusableRequest(value.getId(), request.algorithm().name(), parametersJson));
        if (existing.isPresent()) {
            return existing.get().getId();
        }
        var input = loader.load(session);
        if (onCollectionClose && input.events().isEmpty()) {
            return null;
        }
        var problem = baseVariantId == null ? input : loader.withBaseline(input, baseVariantId, true);
        return queueJob(session, user, snapshot.orElse(null), input, problem,
                problem.pinned().stream().map(Assignment::eventId).collect(Collectors.toSet()),
                baseVariantId, request.algorithm(), parametersJson,
                new SolveParams(Duration.ofSeconds(request.timeLimitSeconds()), request.seed()));
    }

    /**
     * Lists events affected by current session data relative to a base variant and any conflicting locks (UX-20).
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public RescheduleAffectedResponse rescheduleAffected(long variantId, long user, List<Long> requestedEventIds) {
        long sessionId = ownedVariantSession(variantId, user);
        var session = sessions.findById(sessionId).orElseThrow();
        var input = loader.load(session);
        Set<Long> requested = validateRequestedEvents(input, requestedEventIds);
        var base = loader.loadBaseAssignments(input, variantId);
        var plan = PartialRescheduler.prepare(input, base.valid(), base.lockedEventIds(), requested);
        var issues = new ArrayList<>(base.invalidPlacementIssues());
        plan.violations().forEach(v -> issues.add(violationIssue(v.reason().name(), v)));
        var lockedConflicts = collectLockedConflicts(base, plan.lockedConflicts());
        return new RescheduleAffectedResponse(variantId, sessionId, session.getInputVersion(),
                plan.affectedEventIds(), plan.pinnedEventIds(), List.copyOf(issues), lockedConflicts);
    }

    /**
     * Queues a rescheduling calculation against an existing variant (M7/M9, UX-20): in PARTIAL mode unaffected
     * events are pinned; in MIN_CHANGES mode only explicitly locked events (and optionally unaffected days) are
     * pinned while S5 penalizes every change relative to the base variant. Only originally locked events remain
     * locked in the resulting draft.
     */
    @Transactional
    public long reschedule(long variantId, long user, RescheduleRequest request) {
        long sessionId = ownedVariantSession(variantId, user);
        var session = ownSession(sessionId, user, request.expectedInputVersion(), true);
        if (!SolverJobRunner.available(request.algorithm())) {
            throw new ApiException(HttpStatus.CONFLICT, "SOLVER_UNAVAILABLE", "Этот алгоритм пока недоступен");
        }
        var active = jobs.findFirstByPlanningSessionIdAndStatusInOrderByIdDesc(sessionId, ACTIVE);
        if (active.isPresent()) {
            return active.get().getId();
        }
        long baseVariantVersion = loader.lockVariantVersion(variantId, sessionId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "VARIANT_NOT_FOUND", "Вариант не найден"));
        var input = loader.load(session);
        Set<Long> requested = validateRequestedEvents(input, request.eventIds());
        var base = loader.loadBaseAssignments(input, variantId);
        boolean freezeDays = request.mode() == RescheduleMode.MIN_CHANGES && Boolean.TRUE.equals(request.freezeUnaffectedDays());
        Problem rescheduleProblem;
        List<Violation> planLockedConflicts;
        if (request.mode() == RescheduleMode.MIN_CHANGES) {
            var plan = MinChangesRescheduler.prepare(input, base.valid(), base.lockedEventIds(), requested, freezeDays);
            rescheduleProblem = plan.problem();
            planLockedConflicts = plan.lockedConflicts();
        } else {
            var plan = PartialRescheduler.prepare(input, base.valid(), base.lockedEventIds(), requested);
            rescheduleProblem = plan.problem();
            planLockedConflicts = plan.lockedConflicts();
        }
        var lockedConflicts = collectLockedConflicts(base, planLockedConflicts);
        if (!lockedConflicts.isEmpty()) {
            throw new ApiException(HttpStatus.CONFLICT, "PINNED_CONFLICT",
                    "Фиксация мешает перестроению: снимите фиксацию с конфликтных событий и повторите запрос",
                    Map.of("issues", lockedConflicts));
        }
        List<Long> sortedRequested = requested.isEmpty() ? null : requested.stream().sorted().toList();
        var parameters = new JobParameters(request.timeLimitSeconds(), request.seed(), variantId,
                baseVariantVersion, request.mode(), sortedRequested, freezeDays ? Boolean.TRUE : null);
        String parametersJson = json.writeValueAsString(parameters);
        var snapshot = snapshots.findByPlanningSessionIdAndInputVersion(sessionId, session.getInputVersion());
        var completed = snapshot.flatMap(value ->
                jobs.findReusableRequest(value.getId(), request.algorithm().name(), parametersJson));
        if (completed.isPresent()) {
            return completed.get().getId();
        }
        return queueJob(session, user, snapshot.orElse(null), input, rescheduleProblem, base.lockedEventIds(),
                variantId, request.algorithm(), parametersJson,
                new SolveParams(Duration.ofSeconds(request.timeLimitSeconds()), request.seed()));
    }

    private long queueJob(PlanningSessionEntity session, long user, InputSnapshotEntity existingSnapshot,
                          Problem input, Problem problem, Set<Long> lockedEventIds, Long baseVariantId,
                          SolverAlgorithm algorithm, String parametersJson, SolveParams solveParams) {
        long sessionId = session.getId();
        var nonRespondents = loader.nonRespondents(sessionId);
        boolean incompleteData = collectionOpen(session) || !nonRespondents.isEmpty();
        long snapshotId = existingSnapshot != null ? existingSnapshot.getId()
                : snapshots.save(InputSnapshotEntity.create(sessionId, session.getInputVersion(),
                        SNAPSHOT.writeValueAsString(new Snapshot(incompleteData, nonRespondents, input)))).getId();

        var job = new SolverJobEntity();
        job.setPlanningSessionId(sessionId);
        job.setInputSnapshotId(snapshotId);
        job.setIncompleteData(incompleteData);
        job.setAlgorithm(algorithm);
        job.setParameters(parametersJson);
        job.setStatus(SolverJobStatus.QUEUED);
        job.setRequestedBy(user);
        jobs.save(job);
        runner.submitAfterCommit(new SolverJobRunner.Run(job.getId(), sessionId, snapshotId,
                baseVariantId, algorithm, problem, lockedEventIds, solveParams));
        return job.getId();
    }

    private long ownedVariantSession(long variantId, long user) {
        return loader.findOwnedVariantSession(variantId, user)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "VARIANT_NOT_FOUND", "Вариант не найден"));
    }

    private static Set<Long> validateRequestedEvents(Problem input, List<Long> requestedEventIds) {
        if (requestedEventIds == null || requestedEventIds.isEmpty()) {
            return Set.of();
        }
        Set<Long> known = input.events().stream().map(Event::id).collect(Collectors.toSet());
        for (long id : requestedEventIds) {
            if (!known.contains(id)) {
                throw new ApiException(HttpStatus.NOT_FOUND, "EVENT_NOT_FOUND",
                        "Событие не найдено среди полных событий сессии");
            }
        }
        return Set.copyOf(requestedEventIds);
    }

    private static List<ApiIssue> collectLockedConflicts(ProblemLoader.BaseAssignments base,
                                                         List<Violation> planLockedConflicts) {
        var conflicts = new ArrayList<>(base.invalidLockIssues());
        planLockedConflicts.forEach(v -> conflicts.add(violationIssue("PINNED_CONFLICT", v)));
        return List.copyOf(conflicts);
    }

    private static ApiIssue violationIssue(String code, Violation violation) {
        return new ApiIssue(code, violation.message(), IssueSeverity.ERROR,
                violation.eventIds(), violation.personIds(), violation.roomIds());
    }

    public SolverJobResponse job(long id, long user) {
        return jobs.findById(id)
                .filter(job -> sessions.findById(job.getPlanningSessionId())
                        .map(session -> session.getOrganizerId() == user).orElse(false))
                .map(this::response)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "JOB_NOT_FOUND", "Задача расчёта не найдена"));
    }

    static ApiIssue issue(PrecheckIssue issue) {
        return new ApiIssue(issue.code().name(), issue.message(), IssueSeverity.valueOf(issue.severity().name()),
                issue.eventIds(), issue.personIds(), issue.roomIds());
    }

    private SolverJobResponse response(SolverJobEntity job) {
        var parameters = json.readValue(job.getParameters(), JobParameters.class);
        Double progress = null;
        SolverJobResponse.Quality quality = null;
        Integer queuePosition = null;
        SolverJobResponse.Failure error = null;
        Long resultId = null;
        SolveStatus solveStatus = null;
        switch (job.getStatus()) {
            case QUEUED -> queuePosition = runner.queuePosition(job.getId());
            case RUNNING -> {
                long elapsedMillis = Duration.between(job.getStartedAt(), clock.instant()).toMillis();
                long limitMillis = Duration.ofSeconds(parameters.timeLimitSeconds()).toMillis();
                progress = Math.clamp((double) elapsedMillis / limitMillis, 0.0, 1.0);
                var best = runner.progress(job.getId());
                if (best.isPresent()) {
                    var bound = best.get().penaltyBound();
                    quality = new SolverJobResponse.Quality(best.get().best().unassigned(), best.get().best().penalty(),
                            bound.isPresent() ? bound.getAsLong() : null);
                }
            }
            case COMPLETED -> {
                progress = 1.0;
                solveStatus = SolveStatus.NO_SOLUTION;
                if (job.getCompletedResult() != null) {
                    var result = json.readValue(job.getCompletedResult(), SolverJobEntity.CompletedResult.class);
                    solveStatus = result.solveStatus();
                    resultId = result.variantId();
                    quality = new SolverJobResponse.Quality(result.unassignedEvents(), result.penalty(), result.bestBound());
                }
            }
            case FAILED, CANCELLED -> error = new SolverJobResponse.Failure(job.getErrorMessage(),
                    "INTERRUPTED".equals(job.getErrorMessage())
                            ? "Расчёт прерван перезапуском сервера; запустите его снова"
                            : "Расчёт завершился технической ошибкой; запустите его снова");
        }
        long inputVersion = snapshots.findById(job.getInputSnapshotId()).orElseThrow().getInputVersion();
        return new SolverJobResponse(job.getId(), job.getPlanningSessionId(), job.getInputSnapshotId(), inputVersion,
                job.getAlgorithm(), new SolverParameters(parameters.timeLimitSeconds(), parameters.seed()),
                parameters.baseVariantId(), job.getStatus(), progress, quality, queuePosition, error, resultId,
                solveStatus, job.getCreatedAt(), job.getStartedAt(), job.getFinishedAt(), job.getVersion());
    }

    private PlanningSessionEntity ownSession(long id, long user, long expectedInputVersion, boolean lock) {
        var session = (lock ? sessions.findForUpdate(id) : sessions.findById(id)).orElseThrow(() ->
                new ApiException(HttpStatus.NOT_FOUND, "SESSION_NOT_FOUND", "Сессия не найдена"));
        if (session.getOrganizerId() != user) {
            throw new AccessDeniedException("Не владелец сессии");
        }
        if (session.getInputVersion() != expectedInputVersion) {
            throw new ApiException(HttpStatus.CONFLICT, "STALE_INPUT_VERSION",
                    "Данные сессии изменились; обновите их и повторите запрос");
        }
        return session;
    }

    private boolean collectionOpen(PlanningSessionEntity session) {
        return session.getCollectionStatus() != CollectionStatus.CLOSED
                && clock.instant().isBefore(session.getCollectionEndsAt());
    }

    /**
     * Content of {@code input_snapshot.problem}: the solver input and whether it was taken on incomplete data.
     */
    record Snapshot(boolean incompleteData, List<Long> nonRespondentIds, Problem problem) {
    }

    /**
     * Parameters stored with a job; equal parameters of the same input mean the same calculation.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record JobParameters(int timeLimitSeconds, long seed, Long baseVariantId, Long baseVariantVersion,
                         RescheduleMode rescheduleMode, List<Long> rescheduleEventIds, Boolean freezeUnaffectedDays) {
    }

    @JsonIgnoreProperties({"peopleById", "roomsById", "eventsById", "pinnedByEvent"})
    private interface ProblemIndexes {
    }

    @JsonIgnoreProperties("dayOfSlot")
    private interface TimeGridIndexes {
    }
}

package ru.vk.itmo.scheduler.slotwise.solving;

import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import ru.vk.itmo.scheduler.slotwise.common.api.ApiIssue;
import ru.vk.itmo.scheduler.slotwise.common.api.IssueSeverity;
import ru.vk.itmo.scheduler.slotwise.domain.Assignment;
import ru.vk.itmo.scheduler.slotwise.domain.Event;
import ru.vk.itmo.scheduler.slotwise.domain.Problem;
import ru.vk.itmo.scheduler.slotwise.domain.precheck.Prechecks;
import ru.vk.itmo.scheduler.slotwise.domain.solver.ProgressListener;
import ru.vk.itmo.scheduler.slotwise.domain.solver.SchedulingSolver;
import ru.vk.itmo.scheduler.slotwise.domain.solver.SolveParams;
import ru.vk.itmo.scheduler.slotwise.domain.solver.SolveResult;
import ru.vk.itmo.scheduler.slotwise.domain.validation.ScheduleValidator;
import ru.vk.itmo.scheduler.slotwise.planning.PlanningSessionRepository;
import ru.vk.itmo.scheduler.slotwise.schedule.VariantStore;
import ru.vk.itmo.scheduler.slotwise.schedule.api.dto.ScheduleMetrics;
import ru.vk.itmo.scheduler.slotwise.solver.cpsat.CpsatExplanation;
import ru.vk.itmo.scheduler.slotwise.solver.cpsat.CpsatSolver;
import ru.vk.itmo.scheduler.slotwise.solver.greedy.GreedySolver;
import ru.vk.itmo.scheduler.slotwise.solver.timefold.TimefoldSolver;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Runs queued calculations, at most {@code slotwise.solving.max-concurrent-jobs} at a time (1 by default):
 * CP-SAT takes every core, and the stand is shared. The queue lives in memory, so jobs left unfinished
 * by a restart are marked failed at startup and can be launched again.
 */
@Slf4j
@Component
public class SolverJobRunner {

    private static final Duration SESSION_RETRY_DELAY = Duration.ofMillis(250);
    private static final DateTimeFormatter SESSION_TIME = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm");

    private static final Map<SolverAlgorithm, Supplier<SchedulingSolver>> SOLVERS = Map.of(
            SolverAlgorithm.GREEDY, GreedySolver::new,
            SolverAlgorithm.CP_SAT, () -> new CpsatSolver(new GreedySolver()),
            SolverAlgorithm.TIMEFOLD, () -> new TimefoldSolver(new GreedySolver()));

    private final SolverJobRepository jobs;
    private final PlanningSessionRepository sessions;
    private final VariantStore variants;
    private final TransactionTemplate transaction;
    private final Clock clock;
    private final JsonMapper json;
    private final ScheduledExecutorService executor;
    private final Duration explanationBudget;
    private final ArrayDeque<Run> queue = new ArrayDeque<>();
    private final Map<Long, ProgressListener.Progress> progress = new ConcurrentHashMap<>();

    SolverJobRunner(SolverJobRepository jobs, PlanningSessionRepository sessions, VariantStore variants,
                    PlatformTransactionManager transactions, Clock clock, JsonMapper json, @Value("${slotwise.solving.max-concurrent-jobs:1}") int maxConcurrentJobs,
                    @Value("${slotwise.solving.explanation-budget-ms:2000}") long explanationBudgetMs) {
        this.jobs = jobs;
        this.sessions = sessions;
        this.variants = variants;
        this.transaction = new TransactionTemplate(transactions);
        this.clock = clock;
        this.json = json;
        this.explanationBudget = Duration.ofMillis(explanationBudgetMs);
        this.executor = Executors.newScheduledThreadPool(maxConcurrentJobs, Thread.ofPlatform().name("solver-", 1).factory());
    }

    /**
     * @param problem        the input with the pins and the baseline of the base variant, if any
     * @param lockedEventIds events persisted as locked in the resulting draft (may be narrower than {@code problem.pinned()} during partial rescheduling)
     */
    public record Run(long jobId, long sessionId, long snapshotId, Long baseVariantId, SolverAlgorithm algorithm,
                      Problem problem, Set<Long> lockedEventIds, SolveParams params) {
        public Run(long jobId, long sessionId, long snapshotId, Long baseVariantId, SolverAlgorithm algorithm,
                   Problem problem, SolveParams params) {
            this(jobId, sessionId, snapshotId, baseVariantId, algorithm, problem,
                    problem.pinned().stream().map(Assignment::eventId).collect(Collectors.toSet()), params);
        }
    }

    static boolean available(SolverAlgorithm algorithm) {
        return SOLVERS.containsKey(algorithm);
    }

    /**
     * Queues the run once the transaction that created the job commits.
     */
    public void submitAfterCommit(Run run) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                synchronized (queue) {
                    queue.addLast(run);
                    executor.execute(SolverJobRunner.this::executeNext);
                }
            }
        });
    }

    Integer queuePosition(long jobId) {
        synchronized (queue) {
            int position = 1;
            for (Run run : queue) {
                if (run.jobId() == jobId) {
                    return position;
                }
                position++;
            }
            return null;
        }
    }

    /**
     * The best schedule a running job has found so far.
     */
    public Optional<ProgressListener.Progress> progress(long jobId) {
        return Optional.ofNullable(progress.get(jobId));
    }

    @EventListener(ApplicationReadyEvent.class)
    public void failInterruptedJobs() {
        transaction.executeWithoutResult(status -> jobs.findByStatusIn(List.of(SolverJobStatus.QUEUED, SolverJobStatus.RUNNING))
                .forEach(job -> fail(job, "INTERRUPTED")));
    }

    @PreDestroy
    void stop() {
        executor.shutdownNow();
    }

    private void executeNext() {
        Run run;
        synchronized (queue) {
            run = queue.pollFirst();
        }
        if (run == null) {
            return;
        }
        try {
            var start = start(run);
            if (start == Start.WAITING) {
                synchronized (queue) {
                    queue.addLast(run);
                    executor.schedule(this::executeNext, SESSION_RETRY_DELAY.toMillis(), TimeUnit.MILLISECONDS);
                }
                return;
            }
            if (start == Start.DISCARDED) {
                return;
            }
            var result = solve(run);
            Map<Long, List<ApiIssue>> explanation = result.score().isPresent() ? explanations(run, result.assignments()) : Map.of();
            transaction.executeWithoutResult(status -> {
                var job = jobs.findById(run.jobId()).orElseThrow();
                if (result.score().isPresent()) {
                    // The result is not trusted: the common validator checks it and computes the metrics.
                    var validation = ScheduleValidator.validate(run.problem(), result.assignments());
                    if (!validation.feasible()) {
                        throw new IllegalStateException(run.algorithm() + " broke " + validation.violations().getFirst().reason());
                    }
                    var metrics = ScheduleMetrics.of(validation, run.problem().weights(),
                            SolveStatus.valueOf(result.status().name()), result.elapsed().toMillis(), result.penaltyBound());
                    long draftId = variants.saveDraft(new VariantStore.Draft(run.sessionId(), run.snapshotId(), run.jobId(),
                            run.baseVariantId(), run.problem(), result.assignments(), run.lockedEventIds(),
                            metrics, explanation));
                    job.setCompletedResult(json.writeValueAsString(new SolverJobEntity.CompletedResult(draftId,
                            metrics.solveStatus(), metrics.unassignedEvents(), metrics.penalty(),
                            result.penaltyBound().isPresent() ? result.penaltyBound().getAsLong() : null)));
                }
                job.setStatus(SolverJobStatus.COMPLETED);
                job.setFinishedAt(clock.instant());
            });
        } catch (RuntimeException | LinkageError e) {
            log.error("Solver job {} failed", run.jobId(), e);
            update(run.jobId(), job -> fail(job, "SOLVER_FAILED"));
        } finally {
            progress.remove(run.jobId());
        }
    }

    private enum Start {
        RUNNING, WAITING, DISCARDED
    }

    private Start start(Run run) {
        return transaction.execute(status -> {
            // Serialize starting jobs with enqueues for this session, including on another instance.
            sessions.findForUpdate(run.sessionId()).orElseThrow();
            var job = jobs.findById(run.jobId()).orElseThrow();
            if (job.getStatus() != SolverJobStatus.QUEUED) {
                return Start.DISCARDED;
            }
            if (jobs.existsByPlanningSessionIdAndStatus(run.sessionId(), SolverJobStatus.RUNNING)) {
                return Start.WAITING;
            }
            job.setStatus(SolverJobStatus.RUNNING);
            job.setStartedAt(clock.instant());
            return Start.RUNNING;
        });
    }

    SolveResult solve(Run run) {
        return SOLVERS.get(run.algorithm()).get()
                .solve(run.problem(), run.params(), best -> progress.put(run.jobId(), best));
    }

    private Map<Long, List<ApiIssue>> explanations(Run run, List<Assignment> assignments) {
        var problem = run.problem();
        var assigned = assignments.stream().map(Assignment::eventId).collect(Collectors.toSet());
        if (assigned.size() == problem.events().size()) {
            return Map.of();
        }
        var result = new HashMap<Long, List<ApiIssue>>();
        for (var issue : Prechecks.run(problem)) {
            issue.eventIds().stream().filter(eventId -> !assigned.contains(eventId))
                    .forEach(eventId -> result.computeIfAbsent(eventId, id -> new ArrayList<>())
                            .add(SolvingService.issue(issue)));
        }
        var unassigned = problem.events().stream().map(Event::id).filter(id -> !assigned.contains(id)).toList();
        addVerifiedSuggestions(run, assignments, unassigned, result);
        return result;
    }

    private void addVerifiedSuggestions(Run run, List<Assignment> assignments, List<Long> unassigned,
                                        Map<Long, List<ApiIssue>> issues) {
        if (explanationBudget.isZero() || explanationBudget.isNegative() || Thread.currentThread().isInterrupted()) {
            markIncomplete(unassigned, issues);
            return;
        }
        CpsatExplanation explainer;
        try {
            explainer = new CpsatExplanation();
        } catch (RuntimeException | LinkageError error) {
            log.warn("Could not initialize diagnostics for job {}", run.jobId(), error);
            markIncomplete(unassigned, issues);
            return;
        }
        // Keep the search budget separate from the one-time initialization of the native library.
        var problem = run.problem();
        long deadline = System.nanoTime() + explanationBudget.toNanos();
        for (int index = 0; index < unassigned.size(); index++) {
            long eventId = unassigned.get(index);
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                markIncomplete(unassigned.subList(index, unassigned.size()), issues);
                return;
            }
            try {
                var result = explainer.explain(problem, assignments, eventId, Duration.ofNanos(remaining));
                switch (result.status()) {
                    case BUDGET_EXHAUSTED -> {
                        markIncomplete(unassigned.subList(index, unassigned.size()), issues);
                        return;
                    }
                    case SUGGESTION_FOUND -> addIssue(issues, eventId,
                            suggestionIssue(problem, eventId, result.suggestion().orElseThrow()));
                    case PLACEABLE -> addIssue(issues, eventId, diagnosticIssue("PLACEMENT_AVAILABLE",
                            "Событие можно назначить без изменения остальных назначений", eventId));
                    case NO_SUGGESTION -> {
                        if (issues.getOrDefault(eventId, List.of()).isEmpty()) {
                            addIssue(issues, eventId, diagnosticIssue("NO_EXPLANATION",
                                    "Не удалось установить причину неназначения или найти подтверждённую подсказку", eventId));
                        }
                    }
                }
            } catch (RuntimeException | LinkageError error) {
                log.warn("Could not explain unassigned event {} in job {}", eventId, run.jobId(), error);
                markIncomplete(unassigned.subList(index, unassigned.size()), issues);
                return;
            }
        }
    }

    private static void markIncomplete(List<Long> eventIds, Map<Long, List<ApiIssue>> issues) {
        eventIds.forEach(eventId -> addIssue(issues, eventId, diagnosticIssue("DIAGNOSTICS_INCOMPLETE",
                "Диагностика события завершена не полностью. Причина неназначения может быть не установлена", eventId)));
    }

    private static void addIssue(Map<Long, List<ApiIssue>> issues, long eventId, ApiIssue issue) {
        issues.computeIfAbsent(eventId, unused -> new ArrayList<>()).add(issue);
    }

    private static ApiIssue diagnosticIssue(String code, String message, long eventId) {
        return new ApiIssue(VariantStore.PLACEMENT_DIAGNOSTIC_PREFIX + code, message, IssueSeverity.WARNING,
                List.of(eventId), List.of(), List.of());
    }

    private static ApiIssue suggestionIssue(Problem problem, long eventId, CpsatExplanation.Suggestion suggestion) {
        var event = problem.event(eventId);
        var grid = problem.grid();
        var time = SESSION_TIME.withZone(grid.zone());
        String start = time.format(grid.toInstant(suggestion.placement().start()));
        String changes = suggestion.adjustments().stream().map(adjustment -> switch (adjustment.change()) {
            case ADD_ROOM_EQUIPMENT ->
                    "добавить недостающее оборудование в аудиторию №%d".formatted(adjustment.subjectId());
            case PROVIDE_LARGER_ROOM -> "обеспечить для аудитории №%d вместимость не менее %d человек"
                    .formatted(adjustment.subjectId(), event.participants().size() + event.commission().size());
            case REVIEW_CRITICAL_BUSY_TIME -> {
                var interval = adjustment.affectedRange().orElseThrow();
                yield "согласовать с участником №%d освобождение интервала %s — %s"
                        .formatted(adjustment.subjectId(), time.format(grid.toInstant(interval.start())),
                                time.format(grid.toInstant(interval.end())));
            }
        }).collect(Collectors.joining(" и "));
        var people = suggestion.adjustments().stream()
                .filter(adjustment -> adjustment.change() == CpsatExplanation.Change.REVIEW_CRITICAL_BUSY_TIME)
                .map(CpsatExplanation.Adjustment::subjectId).distinct().toList();
        String code = suggestion.adjustments().size() == 1
                ? suggestion.adjustments().getFirst().change().name() : "COMBINED_RELAXATION";
        return new ApiIssue(VariantStore.PLACEMENT_DIAGNOSTIC_PREFIX + code,
                "Если %s, событие можно поставить %s".formatted(changes, start), IssueSeverity.WARNING,
                List.of(eventId), people, List.of(suggestion.placement().roomId()));
    }

    private void update(long jobId, Consumer<SolverJobEntity> change) {
        transaction.executeWithoutResult(status -> change.accept(jobs.findById(jobId).orElseThrow()));
    }

    private void fail(SolverJobEntity job, String code) {
        Instant now = clock.instant();
        if (job.getStartedAt() == null) {
            job.setStartedAt(now);
        }
        job.setStatus(SolverJobStatus.FAILED);
        job.setFinishedAt(now);
        job.setErrorMessage(code);
    }
}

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
import ru.vk.itmo.scheduler.slotwise.domain.Problem;
import ru.vk.itmo.scheduler.slotwise.domain.precheck.Prechecks;
import ru.vk.itmo.scheduler.slotwise.domain.solver.ProgressListener;
import ru.vk.itmo.scheduler.slotwise.domain.solver.SchedulingSolver;
import ru.vk.itmo.scheduler.slotwise.domain.solver.SolveParams;
import ru.vk.itmo.scheduler.slotwise.domain.solver.SolveResult;
import ru.vk.itmo.scheduler.slotwise.domain.validation.ScheduleValidator;
import ru.vk.itmo.scheduler.slotwise.schedule.VariantStore;
import ru.vk.itmo.scheduler.slotwise.schedule.api.dto.ScheduleMetrics;
import ru.vk.itmo.scheduler.slotwise.solver.cpsat.CpsatExplanation;
import ru.vk.itmo.scheduler.slotwise.solver.cpsat.CpsatSolver;
import ru.vk.itmo.scheduler.slotwise.solver.greedy.GreedySolver;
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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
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

    private static final Duration EXPLANATION_BUDGET = Duration.ofSeconds(2);
    private static final DateTimeFormatter SESSION_TIME = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm");

    private static final Map<SolverAlgorithm, Supplier<SchedulingSolver>> SOLVERS = Map.of(
            SolverAlgorithm.GREEDY, GreedySolver::new,
            SolverAlgorithm.CP_SAT, () -> new CpsatSolver(new GreedySolver()));

    private final SolverJobRepository jobs;
    private final VariantStore variants;
    private final TransactionTemplate transaction;
    private final Clock clock;
    private final JsonMapper json;
    private final ExecutorService executor;
    private final ArrayDeque<Run> queue = new ArrayDeque<>();
    private final Map<Long, ProgressListener.Progress> progress = new ConcurrentHashMap<>();

    SolverJobRunner(SolverJobRepository jobs, VariantStore variants, PlatformTransactionManager transactions, Clock clock,
                    JsonMapper json, @Value("${slotwise.solving.max-concurrent-jobs:1}") int maxConcurrentJobs) {
        this.jobs = jobs;
        this.variants = variants;
        this.transaction = new TransactionTemplate(transactions);
        this.clock = clock;
        this.json = json;
        this.executor = Executors.newFixedThreadPool(maxConcurrentJobs, Thread.ofPlatform().name("solver-", 1).factory());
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
            run = queue.removeFirst();
        }
        try {
            update(run.jobId(), job -> {
                job.setStatus(SolverJobStatus.RUNNING);
                job.setStartedAt(clock.instant());
            });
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
                            metrics, explanations(run.problem())));
                            run.baseVariantId(), run.problem(), result.assignments(),
                            run.problem().pinned().stream().map(Assignment::eventId).collect(Collectors.toSet()),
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

    SolveResult solve(Run run) {
        return SOLVERS.get(run.algorithm()).get()
                .solve(run.problem(), run.params(), best -> progress.put(run.jobId(), best));
    }

    private static Map<Long, List<ApiIssue>> explanations(Run run, List<Assignment> assignments) {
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
        if (run.algorithm() == SolverAlgorithm.CP_SAT) {
            addVerifiedSuggestions(run, assignments, assigned, result);
        }
        return result;
    }

    private static void addVerifiedSuggestions(Run run, List<Assignment> assignments, Set<Long> assigned,
                                               Map<Long, List<ApiIssue>> issues) {
        var problem = run.problem();
        long deadline = System.nanoTime() + EXPLANATION_BUDGET.toNanos();
        for (var event : problem.events()) {
            if (assigned.contains(event.id())) {
                continue;
            }
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                return;
            }
            try {
                var result = CpsatExplanation.explain(problem, assignments, event.id(), Duration.ofNanos(remaining));
                if (result.status() == CpsatExplanation.Status.BUDGET_EXHAUSTED) {
                    return;
                }
                if (result.suggestion().isPresent()) {
                    var issue = suggestionIssue(problem, event.id(), result.suggestion().get());
                    issues.computeIfAbsent(event.id(), id -> new ArrayList<>()).add(issue);
                } else if (result.status() == CpsatExplanation.Status.PLACEABLE) {
                    issues.computeIfAbsent(event.id(), id -> new ArrayList<>()).add(new ApiIssue(
                            VariantStore.PLACEMENT_DIAGNOSTIC_PREFIX + "PLACEMENT_AVAILABLE",
                            "Событие можно назначить без изменения остальных назначений",
                            IssueSeverity.WARNING, List.of(event.id()), List.of(), List.of()));
                }
            } catch (RuntimeException | LinkageError error) {
                log.warn("Could not explain unassigned event {} in job {}", event.id(), run.jobId(), error);
                return;
            }
        }
    }

    private static ApiIssue suggestionIssue(Problem problem, long eventId, CpsatExplanation.Suggestion suggestion) {
        var grid = problem.grid();
        var time = SESSION_TIME.withZone(grid.zone());
        String start = time.format(grid.toInstant(suggestion.placement().start()));
        String message = switch (suggestion.change()) {
            case ADD_ROOM_EQUIPMENT ->
                    "Если добавить недостающее оборудование в аудиторию №%d, событие можно поставить %s"
                            .formatted(suggestion.subjectId(), start);
            case PROVIDE_LARGER_ROOM ->
                    "Для слота %s нужна аудитория с тем же оборудованием и вместимостью не менее %d человек"
                            .formatted(start, problem.event(eventId).participants().size()
                                    + problem.event(eventId).commission().size());
            case REVIEW_CRITICAL_BUSY_TIME -> {
                var interval = suggestion.affectedRange().orElseThrow();
                yield "Если участник №%d сможет освободить интервал %s — %s, событие можно поставить %s"
                        .formatted(suggestion.subjectId(), time.format(grid.toInstant(interval.start())),
                                time.format(grid.toInstant(interval.end())), start);
            }
        };
        List<Long> people = suggestion.change() == CpsatExplanation.Change.REVIEW_CRITICAL_BUSY_TIME
                ? List.of(suggestion.subjectId()) : List.of();
        return new ApiIssue(VariantStore.PLACEMENT_DIAGNOSTIC_PREFIX + suggestion.change().name(), message, IssueSeverity.WARNING,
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

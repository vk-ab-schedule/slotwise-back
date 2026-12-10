package ru.vk.itmo.scheduler.slotwise.solver.timefold;

import ai.timefold.solver.core.api.score.director.ScoreDirector;
import ai.timefold.solver.core.api.solver.SolverFactory;
import ai.timefold.solver.core.config.constructionheuristic.ConstructionHeuristicPhaseConfig;
import ai.timefold.solver.core.config.constructionheuristic.placer.QueuedEntityPlacerConfig;
import ai.timefold.solver.core.config.heuristic.selector.entity.EntitySelectorConfig;
import ai.timefold.solver.core.config.heuristic.selector.move.composite.UnionMoveSelectorConfig;
import ai.timefold.solver.core.config.heuristic.selector.move.generic.ChangeMoveSelectorConfig;
import ai.timefold.solver.core.config.heuristic.selector.move.generic.SwapMoveSelectorConfig;
import ai.timefold.solver.core.config.heuristic.selector.value.ValueSelectorConfig;
import ai.timefold.solver.core.config.localsearch.LocalSearchPhaseConfig;
import ai.timefold.solver.core.config.localsearch.decider.acceptor.LocalSearchAcceptorConfig;
import ai.timefold.solver.core.config.localsearch.decider.forager.LocalSearchForagerConfig;
import ai.timefold.solver.core.config.solver.SolverConfig;
import ai.timefold.solver.core.config.solver.termination.TerminationConfig;
import ai.timefold.solver.core.impl.heuristic.selector.common.decorator.SelectionFilter;
import ru.vk.itmo.scheduler.slotwise.domain.Assignment;
import ru.vk.itmo.scheduler.slotwise.domain.Problem;
import ru.vk.itmo.scheduler.slotwise.domain.Score;
import ru.vk.itmo.scheduler.slotwise.domain.solver.ProgressListener;
import ru.vk.itmo.scheduler.slotwise.domain.solver.SchedulingSolver;
import ru.vk.itmo.scheduler.slotwise.domain.solver.SolveParams;
import ru.vk.itmo.scheduler.slotwise.domain.solver.SolveResult;
import ru.vk.itmo.scheduler.slotwise.domain.solver.SolveStatus;
import ru.vk.itmo.scheduler.slotwise.domain.validation.ScheduleValidator;
import ru.vk.itmo.scheduler.slotwise.solver.timefold.TimefoldSchedule.CommissionSeat;
import ru.vk.itmo.scheduler.slotwise.solver.timefold.TimefoldSchedule.Meeting;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.stream.Stream;

public final class TimefoldSolver implements SchedulingSolver {
    private final Optional<SchedulingSolver> warmStart;

    public TimefoldSolver() {
        warmStart = Optional.empty();
    }

    public TimefoldSolver(SchedulingSolver warmStart) {
        this.warmStart = Optional.of(warmStart);
    }

    @Override
    public String id() {
        return "timefold";
    }

    @Override
    public SolveResult solve(Problem problem, SolveParams params, ProgressListener progress) {
        long started = System.nanoTime();
        var run = new Run(problem, params, progress, started);
        if (!run.offer(problem.pinned())) {
            return SolveResult.noSolution(run.elapsed());
        }
        if (run.stopped() || run.perfect()) {
            return run.result();
        }
        if (!problem.baseline().isEmpty()) {
            run.offer(Stream.concat(problem.pinned().stream(), problem.baseline().stream()
                    .filter(assignment -> problem.pinned(assignment.eventId()).isEmpty())).toList());
            if (run.stopped() || run.perfect()) {
                return run.result();
            }
        }

        // Retain a feasible warm start even if search runs out of time while visiting infeasible moves.
        var warmStartBudget = run.remaining().dividedBy(5);
        if (warmStartBudget.isPositive()) {
            warmStart.ifPresent(initializer -> {
                var initial = initializer.solve(problem, new SolveParams(warmStartBudget, params.seed()),
                        ProgressListener.NONE);
                if (initial.score().isPresent()) {
                    run.offer(initial.assignments());
                }
            });
        }
        if (run.stopped() || run.perfect()) {
            return run.result();
        }

        var schedule = TimefoldSchedule.create(problem, run.assignments, run::stopped);
        if (run.stopped() || schedule.meetings.stream().allMatch(meeting -> meeting.fixed)) {
            return run.result();
        }

        // Timefold only accepts whole milliseconds for spent-limit termination.
        long remainingMillis = run.remaining().toMillis();
        if (remainingMillis <= 0) {
            return run.result();
        }
        var solver = SolverFactory.<TimefoldSchedule>create(
                config(params.seed()).withTerminationSpentLimit(Duration.ofMillis(remainingMillis)))
                .buildSolver();
        if (run.stopped()) {
            return run.result();
        }
        // Timefold checks thread interruption independently of best-solution events.
        solver.addEventListener(event -> run.offerSearchResult(event.getNewBestSolution()));
        run.offerSearchResult(solver.solve(schedule));
        return run.result();
    }

    static SolverConfig config(long seed) {
        var construction = new ConstructionHeuristicPhaseConfig().withEntityPlacerConfig(
                new QueuedEntityPlacerConfig()
                        .withEntitySelectorConfig(new EntitySelectorConfig(Meeting.class).withId("meeting"))
                        .withMoveSelectorConfigs(change(new EntitySelectorConfig().withMimicSelectorRef("meeting"), "start")));
        var search = new LocalSearchPhaseConfig()
                .withMoveSelectorConfig(new UnionMoveSelectorConfig().withMoveSelectors(
                        change(new EntitySelectorConfig(Meeting.class), "start"),
                        change(new EntitySelectorConfig(Meeting.class), "room"),
                        new SwapMoveSelectorConfig().withEntitySelectorConfig(new EntitySelectorConfig(Meeting.class)),
                        change(assignedSeatSelector(), "member"),
                        new SwapMoveSelectorConfig().withEntitySelectorConfig(assignedSeatSelector())))
                .withAcceptorConfig(new LocalSearchAcceptorConfig().withEntityTabuRatio(0.10))
                .withForagerConfig(new LocalSearchForagerConfig().withAcceptedCountLimit(32));
        return new SolverConfig()
                .withSolutionClass(TimefoldSchedule.class)
                .withEntityClasses(Meeting.class, CommissionSeat.class)
                .withConstraintProviderClass(ScheduleConstraints.class)
                .withRandomSeed(seed)
                .withMoveThreadCount("NONE")
                .withTerminationConfig(new TerminationConfig().withBestScoreLimit("0hard/0medium/0soft"))
                .withPhases(construction, search);
    }

    private static ChangeMoveSelectorConfig change(EntitySelectorConfig entities, String variable) {
        return new ChangeMoveSelectorConfig().withEntitySelectorConfig(entities)
                .withValueSelectorConfig(new ValueSelectorConfig(variable));
    }

    private static EntitySelectorConfig assignedSeatSelector() {
        return new EntitySelectorConfig(CommissionSeat.class).withFilterClass(AssignedSeatFilter.class);
    }

    public static final class AssignedSeatFilter implements SelectionFilter<TimefoldSchedule, CommissionSeat> {
        @Override
        public boolean accept(ScoreDirector<TimefoldSchedule> scoreDirector, CommissionSeat seat) {
            return seat.meeting.assigned();
        }
    }

    private static final class Run {
        private final Problem problem;
        private final SolveParams params;
        private final ProgressListener progress;
        private final long started;
        private List<Assignment> assignments;
        private Score score;

        Run(Problem problem, SolveParams params, ProgressListener progress, long started) {
            this.problem = problem;
            this.params = params;
            this.progress = progress;
            this.started = started;
        }

        void offerSearchResult(TimefoldSchedule best) {
            if (best.score != null && best.score.isFeasible() && !offer(best.assignments())) {
                throw new IllegalStateException("The schedule marked feasible by Timefold failed validation");
            }
        }

        boolean offer(List<Assignment> candidate) {
            var validation = ScheduleValidator.validate(problem, candidate);
            if (!validation.feasible()) {
                return false;
            }
            if (score == null || validation.score().isBetterThan(score)) {
                score = validation.score();
                assignments = candidate;
                progress.onProgress(new ProgressListener.Progress(elapsed(), score, OptionalLong.empty()));
            }
            return true;
        }

        boolean perfect() {
            return score.unassigned() == 0 && score.penalty() == 0;
        }

        boolean stopped() {
            return Thread.currentThread().isInterrupted() || !remaining().isPositive();
        }

        Duration remaining() {
            return params.timeLimit().minus(elapsed());
        }

        Duration elapsed() {
            return Duration.ofNanos(System.nanoTime() - started);
        }

        SolveResult result() {
            return new SolveResult(perfect() ? SolveStatus.OPTIMAL : SolveStatus.FEASIBLE,
                    assignments, Optional.of(score), OptionalLong.empty(), elapsed());
        }
    }
}

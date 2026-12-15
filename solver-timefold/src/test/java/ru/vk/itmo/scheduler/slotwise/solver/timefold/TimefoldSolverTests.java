package ru.vk.itmo.scheduler.slotwise.solver.timefold;

import ai.timefold.solver.core.api.score.buildin.hardmediumsoftlong.HardMediumSoftLongScore;
import ai.timefold.solver.core.api.solver.SolutionManager;
import ai.timefold.solver.core.api.solver.SolverFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import ru.vk.itmo.scheduler.slotwise.datagen.DatasetGenerator;
import ru.vk.itmo.scheduler.slotwise.datagen.DatasetProfile;
import ru.vk.itmo.scheduler.slotwise.datagen.benchmark.ExternalBenchmark;
import ru.vk.itmo.scheduler.slotwise.domain.Assignment;
import ru.vk.itmo.scheduler.slotwise.domain.Event;
import ru.vk.itmo.scheduler.slotwise.domain.Person;
import ru.vk.itmo.scheduler.slotwise.domain.Problem;
import ru.vk.itmo.scheduler.slotwise.domain.Room;
import ru.vk.itmo.scheduler.slotwise.domain.SlotRange;
import ru.vk.itmo.scheduler.slotwise.domain.TimeGrid;
import ru.vk.itmo.scheduler.slotwise.domain.Weights;
import ru.vk.itmo.scheduler.slotwise.domain.solver.ProgressListener;
import ru.vk.itmo.scheduler.slotwise.domain.solver.SolveParams;
import ru.vk.itmo.scheduler.slotwise.domain.solver.SolveStatus;
import ru.vk.itmo.scheduler.slotwise.domain.validation.ScheduleValidator;
import ru.vk.itmo.scheduler.slotwise.solver.greedy.GreedySolver;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class TimefoldSolverTests {
    private static final long SEED = 42;
    private static final SolveParams PARAMS = new SolveParams(Duration.ofSeconds(5), SEED);
    private final TimefoldSolver solver = new TimefoldSolver(new GreedySolver());

    @ParameterizedTest
    @EnumSource(value = DatasetProfile.class, names = {"S", "M", "TIGHT"})
    void returnsAValidatedScheduleAndReportsItsQuality(DatasetProfile profile) {
        var problem = DatasetGenerator.problem(profile, SEED);
        var updates = new ArrayList<ProgressListener.Progress>();

        var result = solver.solve(problem, PARAMS, updates::add);
        var validation = ScheduleValidator.validate(problem, result.assignments());

        assertThat(result.assignments()).hasSizeGreaterThan(problem.events().size() / 2);
        assertThat(validation.violations()).isEmpty();
        assertThat(result.score()).contains(validation.score());
        assertThat(result.penaltyBound()).isEmpty();
        assertThat(updates).last().extracting(ProgressListener.Progress::best).isEqualTo(validation.score());
    }

    @Test
    void scoreMatchesTheValidatorWithAWeightedBaseline() {
        var original = DatasetGenerator.problem(DatasetProfile.S, SEED);
        var plan = new GreedySolver().solve(original, PARAMS, ProgressListener.NONE).assignments();
        var problem = original.toBuilder().weights(new Weights(2, 3, 5, 7, 11))
                .baselineAssignment(plan.getFirst()).build();
        var model = TimefoldSchedule.create(problem, plan.subList(1, plan.size()), () -> false);
        var factory = SolverFactory.<TimefoldSchedule>create(TimefoldSolver.config(SEED));
        var score = SolutionManager.<TimefoldSchedule, HardMediumSoftLongScore>create(factory).update(model);
        var expected = ScheduleValidator.validate(problem, model.assignments());

        assertThat(expected.violations()).isEmpty();
        assertThat(score).isEqualTo(HardMediumSoftLongScore.of(0, -expected.score().unassigned(),
                -expected.score().penalty()));
    }

    @Test
    void localSearchImprovesTheSameStartingSolutionWithTheSameSeed() {
        var problem = smallProblem();
        var badStart = List.of(new Assignment(1, 0, 1, List.of()));
        var factory = SolverFactory.<TimefoldSchedule>create(TimefoldSolver.config(SEED)
                .withTerminationSpentLimit(PARAMS.timeLimit()));
        var first = factory.buildSolver().solve(TimefoldSchedule.create(problem, badStart, () -> false));
        var second = factory.buildSolver().solve(TimefoldSchedule.create(problem, badStart, () -> false));

        assertThat(first.score).isEqualTo(HardMediumSoftLongScore.ZERO);
        assertThat(first.assignments()).containsExactly(new Assignment(1, 1, 1, List.of()));
        assertThat(second.assignments()).isEqualTo(first.assignments());
    }

    @Test
    void preservesPinsAndRejectsConflictingPins() {
        var pin = new Assignment(1, 0, 1, List.of());
        var problem = smallProblem().toBuilder().pin(pin).build();
        var result = solver.solve(problem, PARAMS, ProgressListener.NONE);
        assertThat(result.assignments()).containsExactly(pin);

        var conflict = problem.toBuilder().event(event(2))
                .pin(new Assignment(2, 0, 1, List.of())).build();
        assertThat(solver.solve(conflict, PARAMS, ProgressListener.NONE).status()).isEqualTo(SolveStatus.NO_SOLUTION);
    }

    @Test
    void constructsAValidScheduleWithoutWarmStart() {
        var standalone = new TimefoldSolver();
        var problem = smallProblem().toBuilder().event(event(2))
                .weights(new Weights(1, 1, 0, 15, 30)).build();
        var first = standalone.solve(problem, PARAMS, ProgressListener.NONE);
        var second = standalone.solve(problem, PARAMS, ProgressListener.NONE);

        assertThat(first.status()).isEqualTo(SolveStatus.OPTIMAL);
        assertThat(first.assignments()).extracting(Assignment::start).containsExactlyInAnyOrder(0, 1);
        assertThat(second.assignments()).isEqualTo(first.assignments());
        assertThat(second.score()).isEqualTo(first.score());
    }

    @Test
    void weighsBaselineStabilityAgainstUndesirableTime() {
        var baseline = new Assignment(1, 0, 1, List.of());
        var problem = smallProblem().toBuilder().baselineAssignment(baseline).build();
        var standalone = new TimefoldSolver();

        var stable = standalone.solve(problem, new SolveParams(Duration.ofMillis(200), SEED), ProgressListener.NONE);
        var noMovePenalty = problem.toBuilder().weights(new Weights(1, 1, 1, 15, 0)).build();
        var moved = standalone.solve(noMovePenalty, PARAMS, ProgressListener.NONE);

        assertThat(stable.assignments()).containsExactly(baseline);
        assertThat(stable.score()).contains(ScheduleValidator.validate(problem, stable.assignments()).score());
        assertThat(moved.assignments()).containsExactly(new Assignment(1, 1, 1, List.of()));
        assertThat(moved.status()).isEqualTo(SolveStatus.OPTIMAL);
    }

    @Test
    void interruptionReturnsTheBestValidScheduleBeforeTheDeadline() throws Exception {
        var impossible = new Event(2, 1, Event.Scope.INDIVIDUAL, Event.Format.ONLINE, List.of(1L),
                new Event.CommissionRequirement(0, false), List.of(), List.of(), 0);
        var problem = smallProblem().toBuilder().event(impossible).build();
        var found = new CountDownLatch(1);
        var task = new FutureTask<>(() -> new TimefoldSolver().solve(problem,
                new SolveParams(Duration.ofSeconds(30), SEED), progress -> {
                    if (progress.best().unassigned() == 1) {
                        found.countDown();
                    }
                }));
        var worker = Thread.ofPlatform().daemon().start(task);
        try {
            assertThat(found.await(5, TimeUnit.SECONDS)).isTrue();
            worker.interrupt();
            var result = task.get(5, TimeUnit.SECONDS);
            assertThat(result.assignments()).containsExactly(new Assignment(1, 1, 1, List.of()));
            assertThat(result.status()).isEqualTo(SolveStatus.FEASIBLE);
        } finally {
            worker.interrupt();
        }
    }

    @Test
    void returnsTheValidatedFallbackWhenTheLimitIsExhausted() {
        var pin = new Assignment(1, 0, 1, List.of());
        var problem = smallProblem().toBuilder().pin(pin).event(event(2)).build();
        var result = solver.solve(problem, new SolveParams(Duration.ofNanos(1), SEED), ProgressListener.NONE);

        assertThat(result.status()).isEqualTo(SolveStatus.FEASIBLE);
        assertThat(result.assignments()).containsExactly(pin);
        assertThat(result.score()).contains(ScheduleValidator.validate(problem, List.of(pin)).score());
    }

    @ParameterizedTest
    @EnumSource(value = ExternalBenchmark.class, names = {"CBCTT_COMP01", "EXAM_SET12", "TDTT_TOY"})
    void solvesBundledExternalBenchmarksWithoutHardViolations(ExternalBenchmark benchmark) {
        var problem = benchmark.load();
        var result = solver.solve(problem, new SolveParams(Duration.ofSeconds(1), SEED), ProgressListener.NONE);
        var validation = ScheduleValidator.validate(problem, result.assignments());

        assertThat(validation.violations()).isEmpty();
        assertThat(result.score()).contains(validation.score());
        assertThat(result.assignments()).hasSizeGreaterThan(problem.events().size() / 2);
    }

    private static Problem smallProblem() {
        var grid = new TimeGrid(Instant.parse("2027-01-18T09:00:00Z"), ZoneOffset.UTC, 5, 2,
                List.of(new SlotRange(0, 2)));
        return Problem.builder().grid(grid).weights(Weights.DEFAULT)
                .person(new Person(1, Person.Role.TEACHER,
                        List.of(new Person.Busy(new SlotRange(0, 1), Person.Busy.Kind.LOW))))
                .room(new Room(1, 3, List.of(), List.of())).event(event(1)).build();
    }

    private static Event event(long id) {
        return new Event(id, 1, Event.Scope.INDIVIDUAL, Event.Format.ONSITE, List.of(1L),
                new Event.CommissionRequirement(0, false), List.of(), List.of(), 0);
    }
}

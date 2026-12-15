package ru.vk.itmo.scheduler.slotwise.solver.greedy;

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

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class GreedySolverTests {
    private final GreedySolver solver = new GreedySolver();
    private final SolveParams params = new SolveParams(Duration.ofSeconds(5), 42);

    @ParameterizedTest
    @EnumSource(value = DatasetProfile.class, names = {"S", "M"})
    void createsNonEmptyValidatedStartingSolution(DatasetProfile profile) {
        for (int seed : List.of(0, 42)) {
            var problem = DatasetGenerator.problem(profile, seed);
            var updates = new ArrayList<ProgressListener.Progress>();
            var result = solver.solve(problem, params, updates::add);
            var validation = ScheduleValidator.validate(problem, result.assignments());

            assertThat(result.status()).isEqualTo(SolveStatus.FEASIBLE);
            assertThat(result.assignments()).hasSizeGreaterThan(problem.events().size() / 2);
            assertThat(validation.violations()).isEmpty();
            assertThat(result.score()).contains(validation.score());
            assertThat(updates).isNotEmpty().last().extracting(ProgressListener.Progress::best)
                    .isEqualTo(validation.score());
        }
    }

    @Test
    void sameSeedProducesSameAssignmentsAndRetainsPins() {
        var problem = DatasetGenerator.problem(DatasetProfile.S, 42);
        var initial = solver.solve(problem, params, ProgressListener.NONE);
        Assignment pin = initial.assignments().getFirst();
        var pinned = problem.toBuilder().pin(pin).build();

        var first = solver.solve(pinned, params, ProgressListener.NONE);
        var second = solver.solve(pinned, params, ProgressListener.NONE);
        assertThat(first.assignments()).contains(pin).isEqualTo(second.assignments());
        assertThat(first.score()).isEqualTo(second.score());
        assertThat(ScheduleValidator.validate(pinned, first.assignments()).violations()).isEmpty();
    }

    @Test
    void impossiblePinReturnsNoSolution() {
        var problem = DatasetGenerator.problem(DatasetProfile.S, 42);
        var event = problem.events().getFirst();
        var room = problem.rooms().getFirst();
        var pinned = problem.toBuilder().pin(new Assignment(event.id(), 0, room.id(), List.of())).build();

        var result = solver.solve(pinned, params, ProgressListener.NONE);
        assertThat(result.status()).isEqualTo(SolveStatus.NO_SOLUTION);
        assertThat(result.assignments()).isEmpty();
    }

    @Test
    void prefersUnchangedBaselinePlacementWhenMovePenaltyExceedsSoftCost() {
        var grid = new TimeGrid(Instant.EPOCH, ZoneOffset.UTC, 5, 4, List.of(new SlotRange(0, 4)));
        var baseline = new Assignment(1, 0, 1, List.of());
        var problem = Problem.builder()
                .grid(grid)
                .room(new Room(1, 10, List.of(), List.of()))
                .person(new Person(1, Person.Role.STUDENT,
                        List.of(new Person.Busy(new SlotRange(0, 2), Person.Busy.Kind.LOW))))
                .event(new Event(1, 2, Event.Scope.INDIVIDUAL, Event.Format.ONSITE, List.of(1L),
                        Event.CommissionRequirement.NONE, List.of(), List.of(), 0))
                .baselineAssignment(baseline)
                .weights(new Weights(1, 1, 1, 15, 30))
                .build();

        var stay = solver.solve(problem, params, ProgressListener.NONE);
        assertThat(stay.assignments()).containsExactly(baseline);
        assertThat(stay.score()).contains(ScheduleValidator.validate(problem, stay.assignments()).score());

        var cheaperMove = problem.toBuilder().weights(new Weights(1, 1, 1, 15, 5)).build();
        var moved = solver.solve(cheaperMove, params, ProgressListener.NONE);
        assertThat(moved.assignments()).containsExactly(new Assignment(1, 2, 1, List.of()));
    }

    @ParameterizedTest
    @EnumSource(value = ExternalBenchmark.class, names = {"CBCTT_COMP01", "EXAM_SET12", "TDTT_TOY"})
    void solvesBundledExternalBenchmarksWithoutHardViolations(ExternalBenchmark benchmark) {
        var problem = benchmark.load();
        var result = solver.solve(problem, params, ProgressListener.NONE);
        var validation = ScheduleValidator.validate(problem, result.assignments());

        assertThat(validation.violations()).isEmpty();
        assertThat(result.score()).contains(validation.score());
        assertThat(result.assignments()).hasSizeGreaterThan(problem.events().size() / 2);
    }
}

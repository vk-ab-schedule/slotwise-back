package ru.vk.itmo.scheduler.slotwise.solver.cpsat;

import com.google.ortools.Loader;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import ru.vk.itmo.scheduler.slotwise.domain.Assignment;
import ru.vk.itmo.scheduler.slotwise.domain.Event;
import ru.vk.itmo.scheduler.slotwise.domain.Person;
import ru.vk.itmo.scheduler.slotwise.domain.Problem;
import ru.vk.itmo.scheduler.slotwise.domain.Room;
import ru.vk.itmo.scheduler.slotwise.domain.SlotRange;
import ru.vk.itmo.scheduler.slotwise.domain.TimeGrid;
import ru.vk.itmo.scheduler.slotwise.domain.Weights;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class CpsatExplanationTests {
    private static final Duration BUDGET = Duration.ofSeconds(3);
    private static final SlotRange WORKING_HOURS = new SlotRange(0, 6);

    @BeforeAll
    static void loadNativeLibraries() {
        Loader.loadNativeLibraries();
    }

    @Test
    void verifiesThatAddingEquipmentMakesTheEventPlaceable() {
        var input = problem(List.of()).event(event(1, List.of(7L))).build();

        var result = CpsatExplanation.explain(input, List.of(), 1, BUDGET);

        assertThat(result.status()).isEqualTo(CpsatExplanation.Status.SUGGESTION_FOUND);
        assertThat(result.suggestion()).get().satisfies(suggestion -> {
            assertThat(suggestion.change()).isEqualTo(CpsatExplanation.Change.ADD_ROOM_EQUIPMENT);
            assertThat(suggestion.subjectId()).isEqualTo(1);
            assertThat(suggestion.placement()).isEqualTo(new Assignment(1, 0, 1, List.of()));
        });
        assertThat(input.rooms().getFirst().equipment()).isEmpty();
    }

    @Test
    void verifiesThatReviewingPersonalAvailabilityOpensAWindow() {
        var input = problem(List.of(new Person.Busy(WORKING_HOURS, Person.Busy.Kind.CRITICAL)))
                .event(event(1, List.of())).build();

        var result = CpsatExplanation.explain(input, List.of(), 1, BUDGET);

        assertThat(result.suggestion()).get().satisfies(suggestion -> {
            assertThat(suggestion.change()).isEqualTo(CpsatExplanation.Change.REVIEW_CRITICAL_BUSY_TIME);
            assertThat(suggestion.subjectId()).isEqualTo(1);
            assertThat(suggestion.affectedRange()).contains(WORKING_HOURS);
        });
    }

    @Test
    void keepsOtherAssignmentsAndDoesNotSuggestChangingUniversityClasses() {
        var input = problem(List.of(new Person.Busy(WORKING_HOURS, Person.Busy.Kind.TIMETABLE)))
                .event(event(1, List.of(7L))).build();
        assertThat(CpsatExplanation.explain(input, List.of(), 1, BUDGET).status())
                .isEqualTo(CpsatExplanation.Status.NO_SUGGESTION);

        var occupied = problem(List.of()).event(event(1, List.of(7L))).event(event(2, List.of())).build();
        var fixed = new Assignment(2, 0, 1, List.of());
        assertThat(CpsatExplanation.explain(occupied, List.of(fixed), 1, BUDGET).status())
                .isEqualTo(CpsatExplanation.Status.NO_SUGGESTION);
    }

    @Test
    void distinguishesAFreePlacementFromAnExhaustedDeadline() {
        var input = problem(List.of()).event(event(1, List.of())).build();

        assertThat(CpsatExplanation.explain(input, List.of(), 1, BUDGET).status())
                .isEqualTo(CpsatExplanation.Status.PLACEABLE);
        assertThat(CpsatExplanation.explain(input, List.of(), 1, Duration.ZERO).status())
                .isEqualTo(CpsatExplanation.Status.BUDGET_EXHAUSTED);
    }

    private static Problem.ProblemBuilder problem(List<Person.Busy> busy) {
        return Problem.builder().grid(new TimeGrid(Instant.EPOCH, ZoneOffset.UTC, 5, 6, List.of(WORKING_HOURS)))
                .person(new Person(1, Person.Role.STUDENT, busy))
                .room(new Room(1, 10, List.of(), List.of()))
                .weights(Weights.DEFAULT);
    }

    private static Event event(long id, List<Long> equipment) {
        return new Event(id, 6, Event.Scope.INDIVIDUAL, Event.Format.ONSITE, List.of(1L),
                Event.CommissionRequirement.NONE, List.of(), equipment, 0);
    }
}

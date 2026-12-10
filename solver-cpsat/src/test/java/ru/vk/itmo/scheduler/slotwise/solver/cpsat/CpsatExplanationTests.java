package ru.vk.itmo.scheduler.slotwise.solver.cpsat;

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

    private final CpsatExplanation explainer = new CpsatExplanation();

    @Test
    void verifiesThatAddingEquipmentMakesTheEventPlaceable() {
        var input = problem(List.of()).event(event(1, List.of(7L))).build();

        var result = explainer.explain(input, List.of(), 1, BUDGET);

        assertThat(result.status()).isEqualTo(CpsatExplanation.Status.SUGGESTION_FOUND);
        assertThat(result.suggestion()).get().satisfies(suggestion -> {
            assertThat(suggestion.adjustments().getFirst().change()).isEqualTo(CpsatExplanation.Change.ADD_ROOM_EQUIPMENT);
            assertThat(suggestion.adjustments().getFirst().subjectId()).isEqualTo(1);
            assertThat(suggestion.placement()).isEqualTo(new Assignment(1, 0, 1, List.of()));
        });
        assertThat(input.rooms().getFirst().equipment()).isEmpty();
    }

    @Test
    void combinesCapacityAndEquipmentWhenNeitherChangeAloneIsEnough() {
        var input = problem(List.of()).clearRooms().room(new Room(1, 1, List.of(), List.of()))
                .person(new Person(2, Person.Role.TEACHER, List.of()))
                .event(new Event(1, 6, Event.Scope.INDIVIDUAL, Event.Format.ONSITE, List.of(1L, 2L),
                        Event.CommissionRequirement.NONE, List.of(), List.of(7L), 0))
                .build();

        var result = explainer.explain(input, List.of(), 1, BUDGET);

        assertThat(result.status()).isEqualTo(CpsatExplanation.Status.SUGGESTION_FOUND);
        var suggestion = result.suggestion().orElseThrow();
        assertThat(suggestion.adjustments()).extracting(CpsatExplanation.Adjustment::change)
                .containsExactlyInAnyOrder(CpsatExplanation.Change.ADD_ROOM_EQUIPMENT, CpsatExplanation.Change.PROVIDE_LARGER_ROOM);
        assertThat(suggestion.placement()).isEqualTo(new Assignment(1, 0, 1, List.of()));
        assertThat(input.rooms().getFirst().capacity()).isEqualTo(1);
        assertThat(input.rooms().getFirst().equipment()).isEmpty();
    }

    @Test
    void verifiesThatReviewingPersonalAvailabilityOpensAWindow() {
        var input = problem(List.of(new Person.Busy(WORKING_HOURS, Person.Busy.Kind.CRITICAL)))
                .event(event(1, List.of())).build();

        var result = explainer.explain(input, List.of(), 1, BUDGET);

        assertThat(result.suggestion()).get().satisfies(suggestion -> {
            assertThat(suggestion.adjustments().getFirst().change()).isEqualTo(CpsatExplanation.Change.REVIEW_CRITICAL_BUSY_TIME);
            assertThat(suggestion.adjustments().getFirst().subjectId()).isEqualTo(1);
            assertThat(suggestion.adjustments().getFirst().affectedRange()).contains(WORKING_HOURS);
        });
    }

    @Test
    void keepsOtherAssignmentsAndDoesNotSuggestChangingUniversityClasses() {
        var input = problem(List.of(new Person.Busy(WORKING_HOURS, Person.Busy.Kind.TIMETABLE)))
                .event(event(1, List.of(7L))).build();
        assertThat(explainer.explain(input, List.of(), 1, BUDGET).status())
                .isEqualTo(CpsatExplanation.Status.NO_SUGGESTION);

        var occupied = problem(List.of()).event(event(1, List.of(7L))).event(event(2, List.of())).build();
        var fixed = new Assignment(2, 0, 1, List.of());
        assertThat(explainer.explain(occupied, List.of(fixed), 1, BUDGET).status())
                .isEqualTo(CpsatExplanation.Status.NO_SUGGESTION);
    }

    @Test
    void distinguishesAFreePlacementFromAnExhaustedDeadline() {
        var input = problem(List.of()).event(event(1, List.of())).build();

        assertThat(explainer.explain(input, List.of(), 1, BUDGET).status())
                .isEqualTo(CpsatExplanation.Status.PLACEABLE);
        assertThat(explainer.explain(input, List.of(), 1, Duration.ZERO).status())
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

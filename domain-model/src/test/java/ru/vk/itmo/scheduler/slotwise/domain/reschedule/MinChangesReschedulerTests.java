package ru.vk.itmo.scheduler.slotwise.domain.reschedule;

import org.junit.jupiter.api.Test;
import ru.vk.itmo.scheduler.slotwise.domain.Assignment;
import ru.vk.itmo.scheduler.slotwise.domain.Event;
import ru.vk.itmo.scheduler.slotwise.domain.Person;
import ru.vk.itmo.scheduler.slotwise.domain.Problem;
import ru.vk.itmo.scheduler.slotwise.domain.Room;
import ru.vk.itmo.scheduler.slotwise.domain.SlotRange;
import ru.vk.itmo.scheduler.slotwise.domain.TimeGrid;
import ru.vk.itmo.scheduler.slotwise.domain.Weights;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class MinChangesReschedulerTests {

    @Test
    void pinsOnlyExplicitlyLockedEventsByDefaultAndKeepsFullBaselineForS5() {
        // Day 0: slots 0..4, Day 1: slots 288..292 (5-minute slots).
        Problem problem = twoDayProblem(List.of(
                new Person.Busy(new SlotRange(0, 2), Person.Busy.Kind.CRITICAL)));
        Assignment brokenDay0 = new Assignment(1, 0, 1, List.of());
        Assignment intactDay0 = new Assignment(2, 2, 1, List.of());
        Assignment intactDay1 = new Assignment(3, 288, 1, List.of());
        Assignment lockedDay1 = new Assignment(4, 290, 1, List.of());

        var plan = MinChangesRescheduler.prepare(
                problem,
                List.of(brokenDay0, intactDay0, intactDay1, lockedDay1),
                Set.of(4L),
                Set.of(),
                false);

        assertThat(plan.hasLockedConflicts()).isFalse();
        assertThat(plan.affectedEventIds()).containsExactly(1L);
        assertThat(plan.pinnedEventIds()).containsExactly(4L);
        assertThat(plan.frozenDays()).isEmpty();
        assertThat(plan.problem().pinned()).containsExactly(lockedDay1);
        assertThat(plan.problem().baseline()).containsExactly(brokenDay0, intactDay0, intactDay1, lockedDay1);
    }

    @Test
    void freezesUnaffectedDaysWhileKeepingEventsOnAffectedDayFreeToShift() {
        Problem problem = twoDayProblem(List.of(
                new Person.Busy(new SlotRange(0, 2), Person.Busy.Kind.CRITICAL)));
        Assignment brokenDay0 = new Assignment(1, 0, 1, List.of());
        Assignment intactDay0 = new Assignment(2, 2, 1, List.of());
        Assignment intactDay1 = new Assignment(3, 288, 1, List.of());
        Assignment lockedDay1 = new Assignment(4, 290, 1, List.of());

        var plan = MinChangesRescheduler.prepare(
                problem,
                List.of(brokenDay0, intactDay0, intactDay1, lockedDay1),
                Set.of(4L),
                Set.of(),
                true);

        assertThat(plan.hasLockedConflicts()).isFalse();
        assertThat(plan.affectedEventIds()).containsExactly(1L);
        assertThat(plan.frozenDays()).containsExactly(1);
        // Day 1 events (3 and 4) are pinned; day 0 events (1 and 2) stay free so event 2 can shift to fit event 1.
        assertThat(plan.pinnedEventIds()).containsExactly(3L, 4L);
        assertThat(plan.problem().baseline()).hasSize(4);
    }

    @Test
    void reportsLockedConflictWhenLockedEventIsBroken() {
        Problem problem = twoDayProblem(List.of(
                new Person.Busy(new SlotRange(0, 2), Person.Busy.Kind.CRITICAL)));
        Assignment brokenLocked = new Assignment(1, 0, 1, List.of());

        var plan = MinChangesRescheduler.prepare(problem, List.of(brokenLocked), Set.of(1L), Set.of(), false);

        assertThat(plan.hasLockedConflicts()).isTrue();
        assertThat(plan.lockedConflicts()).anyMatch(v -> v.eventIds().contains(1L));
    }

    @Test
    void unfreezesCandidateDaysForUnassignedAffectedEventSoSingleRoomCanShift() {
        // Day 0: slots 0..4, Day 1: slots 288..292, single room.
        // Event 1 sits in the middle of Day 0 [1, 3), leaving no contiguous 2-slot gap without shifting it.
        // Event 2 is unassigned and its participant is critically busy all of Day 1, so it can only fit on Day 0.
        // Event 3 sits on Day 1 and should stay frozen.
        TimeGrid grid = new TimeGrid(
                Instant.parse("2027-01-18T00:00:00Z"),
                ZoneOffset.UTC,
                5,
                292,
                List.of(new SlotRange(0, 4), new SlotRange(288, 292)));
        Problem problem = Problem.builder()
                .grid(grid)
                .room(new Room(1, 10, List.of(), List.of()))
                .person(new Person(1, Person.Role.TEACHER, List.of()))
                .person(new Person(2, Person.Role.TEACHER, List.of(
                        new Person.Busy(new SlotRange(288, 292), Person.Busy.Kind.CRITICAL))))
                .person(new Person(3, Person.Role.TEACHER, List.of()))
                .event(event(1, 1))
                .event(event(2, 2))
                .event(event(3, 3))
                .weights(Weights.DEFAULT)
                .build();
        Assignment middleOfDay0 = new Assignment(1, 1, 1, List.of());
        Assignment intactDay1 = new Assignment(3, 288, 1, List.of());

        var plan = MinChangesRescheduler.prepare(
                problem,
                List.of(middleOfDay0, intactDay1),
                Set.of(),
                Set.of(),
                true);

        assertThat(plan.affectedEventIds()).containsExactly(2L);
        assertThat(plan.frozenDays()).containsExactly(1);
        // Event 1 on Day 0 stays free so a solver can shift it to [0, 2) and place Event 2 at [2, 4).
        assertThat(plan.pinnedEventIds()).containsExactly(3L);
    }

    @Test
    void doesNotFreezeAnyDayWhenUnassignedEventCanBePlacedOnEveryBaseDay() {
        Problem problem = twoDayProblem(List.of());
        Assignment day0 = new Assignment(1, 0, 1, List.of());
        Assignment day1 = new Assignment(3, 288, 1, List.of());

        var plan = MinChangesRescheduler.prepare(problem, List.of(day0, day1), Set.of(), Set.of(), true);

        assertThat(plan.affectedEventIds()).containsExactly(2L, 4L);
        assertThat(plan.frozenDays()).isEmpty();
        assertThat(plan.pinnedEventIds()).isEmpty();
    }

    private static Problem twoDayProblem(List<Person.Busy> person1Busy) {
        TimeGrid grid = new TimeGrid(
                Instant.parse("2027-01-18T00:00:00Z"),
                ZoneOffset.UTC,
                5,
                292,
                List.of(new SlotRange(0, 4), new SlotRange(288, 292)));
        return Problem.builder()
                .grid(grid)
                .room(new Room(1, 10, List.of(), List.of()))
                .person(new Person(1, Person.Role.TEACHER, person1Busy))
                .person(new Person(2, Person.Role.TEACHER, List.of()))
                .person(new Person(3, Person.Role.TEACHER, List.of()))
                .person(new Person(4, Person.Role.TEACHER, List.of()))
                .event(event(1, 1))
                .event(event(2, 2))
                .event(event(3, 3))
                .event(event(4, 4))
                .weights(Weights.DEFAULT)
                .build();
    }

    private static Event event(long id, long personId) {
        return new Event(id, 2, Event.Scope.INDIVIDUAL, Event.Format.ONSITE, List.of(personId),
                Event.CommissionRequirement.NONE, List.of(), List.of(), 0);
    }
}

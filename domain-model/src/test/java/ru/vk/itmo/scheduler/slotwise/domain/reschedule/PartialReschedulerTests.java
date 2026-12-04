package ru.vk.itmo.scheduler.slotwise.domain.reschedule;

import org.junit.jupiter.api.Test;
import ru.vk.itmo.scheduler.slotwise.domain.Assignment;
import ru.vk.itmo.scheduler.slotwise.domain.Dependency;
import ru.vk.itmo.scheduler.slotwise.domain.Event;
import ru.vk.itmo.scheduler.slotwise.domain.Person;
import ru.vk.itmo.scheduler.slotwise.domain.Problem;
import ru.vk.itmo.scheduler.slotwise.domain.Room;
import ru.vk.itmo.scheduler.slotwise.domain.SlotRange;
import ru.vk.itmo.scheduler.slotwise.domain.TimeGrid;
import ru.vk.itmo.scheduler.slotwise.domain.Weights;
import ru.vk.itmo.scheduler.slotwise.domain.validation.ScheduleValidator;

import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.OptionalInt;
import java.util.Set;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

class PartialReschedulerTests {
    private static final int DAY = 288;
    private static final long T1 = 1, T2 = 2, S1 = 11, S2 = 12;
    private static final long R1 = 1, R2 = 2;
    private static final long E1 = 101, E2 = 102, E3 = 103;

    private static final TimeGrid GRID = new TimeGrid(Instant.parse("2027-06-14T00:00:00Z"), ZoneId.of("UTC"),
            5, 3 * DAY, IntStream.range(0, 3).mapToObj(d -> new SlotRange(slot(d, 9, 0), slot(d, 18, 0))).toList());

    @Test
    void pinsUnaffectedEventsAndUnpinsOnlyConflictingAndUnassignedEvents() {
        Event e1 = event(E1, S1, T1);
        Event e2 = event(E2, S2, T2);
        Event e3 = event(E3, S2, T1);
        // T1 becomes critically busy on day 0 10:00–11:00, breaking E1 only; E3 is unassigned; E2 is untouched.
        Problem current = Problem.builder()
                .grid(GRID)
                .people(List.of(
                        new Person(S1, Person.Role.STUDENT, List.of()),
                        new Person(S2, Person.Role.STUDENT, List.of()),
                        new Person(T1, Person.Role.TEACHER, List.of(
                                new Person.Busy(new SlotRange(slot(0, 10, 0), slot(0, 11, 0)), Person.Busy.Kind.CRITICAL))),
                        new Person(T2, Person.Role.TEACHER, List.of())))
                .rooms(List.of(new Room(R1, 10, List.of(), List.of()), new Room(R2, 10, List.of(), List.of())))
                .events(List.of(e1, e2, e3))
                .roomChangeBuffer(3)
                .weights(Weights.DEFAULT)
                .build();
        Assignment a1 = new Assignment(E1, slot(0, 10, 0), R1, List.of());
        Assignment a2 = new Assignment(E2, slot(0, 10, 0), R2, List.of());

        PartialRescheduler.Plan plan = PartialRescheduler.prepare(current, List.of(a1, a2), Set.of(), Set.of());

        assertThat(plan.hasLockedConflicts()).isFalse();
        assertThat(plan.affectedEventIds()).containsExactly(E1, E3);
        assertThat(plan.pinnedEventIds()).containsExactly(E2);
        assertThat(plan.problem().pinned()).containsExactly(a2);
        assertThat(plan.problem().baseline()).containsExactly(a1, a2);
        assertThat(ScheduleValidator.validate(plan.problem(), plan.problem().pinned()).feasible()).isTrue();
    }

    @Test
    void reportsLockedConflictWhenLockedEventBreaksHardConstraint() {
        Event e1 = event(E1, S1, T1);
        Problem current = Problem.builder()
                .grid(GRID)
                .people(List.of(
                        new Person(S1, Person.Role.STUDENT, List.of()),
                        new Person(T1, Person.Role.TEACHER, List.of(
                                new Person.Busy(new SlotRange(slot(0, 10, 0), slot(0, 11, 0)), Person.Busy.Kind.CRITICAL)))))
                .rooms(List.of(new Room(R1, 10, List.of(), List.of())))
                .events(List.of(e1))
                .roomChangeBuffer(3)
                .weights(Weights.DEFAULT)
                .build();
        Assignment a1 = new Assignment(E1, slot(0, 10, 0), R1, List.of());

        PartialRescheduler.Plan plan = PartialRescheduler.prepare(current, List.of(a1), Set.of(E1), Set.of());

        assertThat(plan.hasLockedConflicts()).isTrue();
        assertThat(plan.lockedConflicts()).singleElement().satisfies(v -> assertThat(v.eventIds()).containsExactly(E1));
    }

    @Test
    void keepsValidLockedEventPinnedWhenUnlockedEventConflictsWithIt() {
        Event e1 = event(E1, S1, T1);
        Event e2 = event(E2, S2, T2);
        // New dependency E1 -> E2 (min 1 day) is violated, but E1 is locked and valid on its own: only E2 moves.
        Problem current = Problem.builder()
                .grid(GRID)
                .people(List.of(
                        new Person(S1, Person.Role.STUDENT, List.of()),
                        new Person(S2, Person.Role.STUDENT, List.of()),
                        new Person(T1, Person.Role.TEACHER, List.of()),
                        new Person(T2, Person.Role.TEACHER, List.of())))
                .rooms(List.of(new Room(R1, 10, List.of(), List.of()), new Room(R2, 10, List.of(), List.of())))
                .events(List.of(e1, e2))
                .dependency(new Dependency(E1, E2, 1, OptionalInt.empty()))
                .roomChangeBuffer(3)
                .weights(Weights.DEFAULT)
                .build();
        Assignment a1 = new Assignment(E1, slot(0, 10, 0), R1, List.of());
        Assignment a2 = new Assignment(E2, slot(0, 10, 0), R2, List.of());

        PartialRescheduler.Plan plan = PartialRescheduler.prepare(current, List.of(a1, a2), Set.of(E1), Set.of());

        assertThat(plan.hasLockedConflicts()).isFalse();
        assertThat(plan.affectedEventIds()).containsExactly(E2);
        assertThat(plan.pinnedEventIds()).containsExactly(E1);
    }

    @Test
    void handlesRemovedRoomGracefullyByMarkingEventAffected() {
        Event e1 = event(E1, S1, T1);
        Event e2 = event(E2, S2, T2);
        // R2 was removed from session; E2 used R2.
        Problem current = Problem.builder()
                .grid(GRID)
                .people(List.of(
                        new Person(S1, Person.Role.STUDENT, List.of()),
                        new Person(S2, Person.Role.STUDENT, List.of()),
                        new Person(T1, Person.Role.TEACHER, List.of()),
                        new Person(T2, Person.Role.TEACHER, List.of())))
                .rooms(List.of(new Room(R1, 10, List.of(), List.of())))
                .events(List.of(e1, e2))
                .roomChangeBuffer(3)
                .weights(Weights.DEFAULT)
                .build();
        Assignment a1 = new Assignment(E1, slot(0, 10, 0), R1, List.of());
        Assignment a2 = new Assignment(E2, slot(0, 12, 0), R2, List.of());

        PartialRescheduler.Plan plan = PartialRescheduler.prepare(current, List.of(a1, a2), Set.of(), Set.of());

        assertThat(plan.hasLockedConflicts()).isFalse();
        assertThat(plan.affectedEventIds()).containsExactly(E2);
        assertThat(plan.pinnedEventIds()).containsExactly(E1);
        assertThat(plan.problem().baseline()).containsExactly(a1);
    }

    private static Event event(long id, long student, long teacher) {
        return new Event(id, 6, Event.Scope.INDIVIDUAL, Event.Format.ONSITE,
                List.of(student, teacher), Event.CommissionRequirement.NONE, List.of(), List.of(), 0);
    }

    private static int slot(int day, int hour, int minute) {
        return day * DAY + (hour * 60 + minute) / 5;
    }
}

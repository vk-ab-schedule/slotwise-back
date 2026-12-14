package ru.vk.itmo.scheduler.slotwise.domain.reschedule;

import org.junit.jupiter.api.Test;
import ru.vk.itmo.scheduler.slotwise.domain.Assignment;
import ru.vk.itmo.scheduler.slotwise.domain.CommissionCandidate;
import ru.vk.itmo.scheduler.slotwise.domain.Event;
import ru.vk.itmo.scheduler.slotwise.domain.Person;
import ru.vk.itmo.scheduler.slotwise.domain.Problem;
import ru.vk.itmo.scheduler.slotwise.domain.Room;
import ru.vk.itmo.scheduler.slotwise.domain.SlotRange;
import ru.vk.itmo.scheduler.slotwise.domain.TimeGrid;
import ru.vk.itmo.scheduler.slotwise.domain.Weights;
import ru.vk.itmo.scheduler.slotwise.domain.reschedule.ScheduleDiff.ChangeKind;
import ru.vk.itmo.scheduler.slotwise.domain.reschedule.ScheduleDiff.ChangedField;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.OptionalLong;

import static org.assertj.core.api.Assertions.assertThat;

class ScheduleDiffTests {

    @Test
    void classifiesMovedAssignedUnassignedAndUnchangedEventsWithAffectedPeople() {
        TimeGrid grid = new TimeGrid(Instant.EPOCH, ZoneOffset.UTC, 5, 12, List.of(new SlotRange(0, 12)));
        Problem problem = Problem.builder()
                .grid(grid)
                .room(new Room(1, 10, List.of(), List.of()))
                .room(new Room(2, 10, List.of(), List.of()))
                .person(new Person(1, Person.Role.STUDENT, List.of()))
                .person(new Person(2, Person.Role.STUDENT, List.of()))
                .person(new Person(3, Person.Role.STUDENT, List.of()))
                .person(new Person(4, Person.Role.STUDENT, List.of()))
                .person(new Person(10, Person.Role.TEACHER, List.of()))
                .person(new Person(11, Person.Role.TEACHER, List.of()))
                .commissionCandidate(new CommissionCandidate(10, true))
                .commissionCandidate(new CommissionCandidate(11, true))
                .event(new Event(1, 2, Event.Scope.INDIVIDUAL, Event.Format.ONSITE, List.of(1L),
                        new Event.CommissionRequirement(1, true), List.of(), List.of(), 0))
                .event(new Event(2, 2, Event.Scope.INDIVIDUAL, Event.Format.ONSITE, List.of(2L),
                        Event.CommissionRequirement.NONE, List.of(), List.of(), 0))
                .event(new Event(3, 2, Event.Scope.INDIVIDUAL, Event.Format.ONSITE, List.of(3L),
                        Event.CommissionRequirement.NONE, List.of(), List.of(), 0))
                .event(new Event(4, 2, Event.Scope.INDIVIDUAL, Event.Format.ONSITE, List.of(4L),
                        Event.CommissionRequirement.NONE, List.of(), List.of(), 0))
                .weights(Weights.DEFAULT)
                .build();

        List<Assignment> base = List.of(
                new Assignment(1, 0, 1, List.of(10L), OptionalLong.of(10L)),
                new Assignment(2, 2, 1, List.of()),
                new Assignment(4, 4, 1, List.of()));
        List<Assignment> target = List.of(
                new Assignment(1, 2, 2, List.of(11L), OptionalLong.of(11L)),
                new Assignment(3, 6, 1, List.of()),
                new Assignment(4, 4, 1, List.of()));

        ScheduleDiff.Result diff = ScheduleDiff.compare(problem, base, target);

        assertThat(diff.movedCount()).isEqualTo(1);
        assertThat(diff.assignedCount()).isEqualTo(1);
        assertThat(diff.unassignedCount()).isEqualTo(1);
        assertThat(diff.unchangedCount()).isEqualTo(1);
        assertThat(diff.changedEvents()).hasSize(3);
        // Event 1: student 1 + old commission 10 + new commission 11; Event 2: student 2; Event 3: student 3.
        assertThat(diff.affectedPersonIds()).containsExactly(1L, 2L, 3L, 10L, 11L);

        var moved = diff.changes().get(0);
        assertThat(moved.kind()).isEqualTo(ChangeKind.MOVED);
        assertThat(moved.changedFields()).containsExactly(
                ChangedField.TIME, ChangedField.ROOM, ChangedField.COMMISSION, ChangedField.CHAIR);
        assertThat(moved.affectedPersonIds()).containsExactly(1L, 10L, 11L);

        assertThat(diff.changes().get(1).kind()).isEqualTo(ChangeKind.UNASSIGNED);
        assertThat(diff.changes().get(2).kind()).isEqualTo(ChangeKind.ASSIGNED);
        assertThat(diff.changes().get(3).kind()).isEqualTo(ChangeKind.UNCHANGED);
    }
}

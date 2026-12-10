package ru.vk.itmo.scheduler.slotwise.domain.reschedule;

import org.junit.jupiter.api.Test;
import ru.vk.itmo.scheduler.slotwise.domain.Assignment;
import ru.vk.itmo.scheduler.slotwise.domain.CommissionCandidate;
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
import java.util.OptionalLong;
import java.util.Set;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

class PlacementCandidatesTests {
    private static final int DAY = 288;
    private static final long T1 = 1, T2 = 2, T3 = 3, T4 = 4, S1 = 11;
    private static final long PROJECTOR = 1;
    private static final long R1 = 1, R2 = 2, ONLINE = 9;
    private static final long E1 = 101, E2 = 102, E3 = 103;

    /** Three days, 9:00–12:00 (36 five-minute slots per day). */
    private static final TimeGrid GRID = new TimeGrid(Instant.parse("2027-06-14T00:00:00Z"), ZoneId.of("UTC"),
            5, 3 * DAY, IntStream.range(0, 3).mapToObj(d -> new SlotRange(slot(d, 9, 0), slot(d, 12, 0))).toList());

    @Test
    void everyCandidateMatchesScheduleValidatorExactly() {
        Event e1 = new Event(E1, 6, Event.Scope.INDIVIDUAL, Event.Format.ONSITE,
                List.of(S1, T1), Event.CommissionRequirement.NONE, List.of(), List.of(), 2);
        Event e2 = new Event(E2, 6, Event.Scope.INDIVIDUAL, Event.Format.ONSITE,
                List.of(S1, T1), Event.CommissionRequirement.NONE, List.of(), List.of(PROJECTOR), 2);
        Problem problem = baseProblem(List.of(e1, e2))
                .dependency(new Dependency(E1, E2, 2, OptionalInt.of(2)))
                .build();
        Assignment fixedE1 = new Assignment(E1, slot(0, 10, 0), R1, List.of());

        List<PlacementCandidates.Candidate> candidates = PlacementCandidates.find(problem, List.of(fixedE1), E2, null);

        // E2 needs projector (only R1) and must be exactly 2 days after E1 (day 2, 9:00..11:30).
        assertThat(candidates).isNotEmpty();
        assertThat(candidates).allMatch(c -> c.roomId() == R1 && GRID.dayOf(c.start()) == 2);
        for (PlacementCandidates.Candidate candidate : candidates) {
            var validation = ScheduleValidator.validate(problem, List.of(fixedE1,
                    new Assignment(E2, candidate.start(), candidate.roomId(), List.of())));
            assertThat(validation.violations()).isEmpty();
        }
        // Exhaustively verify no omitted (start, room) pair is feasible.
        Set<PlacementCandidates.Candidate> found = Set.copyOf(candidates);
        for (SlotRange period : GRID.workingPeriods()) {
            for (int start = period.start(); start <= period.end() - e2.duration(); start++) {
                for (Room room : problem.rooms()) {
                    var candidate = new PlacementCandidates.Candidate(start, room.id());
                    if (found.contains(candidate)) {
                        continue;
                    }
                    var validation = ScheduleValidator.validate(problem, List.of(fixedE1,
                            new Assignment(E2, start, room.id(), List.of())));
                    assertThat(validation.violations()).isNotEmpty();
                }
            }
        }
    }

    @Test
    void respectsRoomChangeBufferBetweenDifferentPhysicalRooms() {
        Event e1 = new Event(E1, 6, Event.Scope.INDIVIDUAL, Event.Format.ONSITE,
                List.of(S1, T1), Event.CommissionRequirement.NONE, List.of(), List.of(), 0);
        Event e2 = new Event(E2, 6, Event.Scope.INDIVIDUAL, Event.Format.ONSITE,
                List.of(T1), Event.CommissionRequirement.NONE, List.of(), List.of(), 0);
        Problem problem = baseProblem(List.of(e1, e2)).build();
        // Fixed E1 at day 0, 10:00–10:30 in R1; buffer is 15 min (3 slots).
        Assignment fixedE1 = new Assignment(E1, slot(0, 10, 0), R1, List.of());

        Set<PlacementCandidates.Candidate> candidates = Set.copyOf(
                PlacementCandidates.find(problem, List.of(fixedE1), E2, null));

        // Right after in same room R1 (10:30) is allowed, in different room R2 (10:30 or 10:40) is forbidden, 10:45 in R2 is allowed.
        assertThat(candidates).contains(new PlacementCandidates.Candidate(slot(0, 10, 30), R1));
        assertThat(candidates).doesNotContain(new PlacementCandidates.Candidate(slot(0, 10, 30), R2));
        assertThat(candidates).doesNotContain(new PlacementCandidates.Candidate(slot(0, 10, 40), R2));
        assertThat(candidates).contains(new PlacementCandidates.Candidate(slot(0, 10, 45), R2));
    }

    @Test
    void reusesExistingCommissionWhenPresentAndChecksPoolWhenAbsent() {
        Event defense = new Event(E1, 6, Event.Scope.INDIVIDUAL, Event.Format.ONSITE,
                List.of(S1, T1), new Event.CommissionRequirement(2, true), List.of(T1), List.of(), 0);
        Event blocker = new Event(E2, 6, Event.Scope.INDIVIDUAL, Event.Format.ONLINE,
                List.of(T2), Event.CommissionRequirement.NONE, List.of(), List.of(), 0);
        // T3 is busy at day 0 10:00–10:30, T2 is in blocker at day 0 10:00–10:30; T4 is free but cannot chair.
        Person t3Busy = new Person(T3, Person.Role.TEACHER, List.of(
                new Person.Busy(new SlotRange(slot(0, 10, 0), slot(0, 10, 30)), Person.Busy.Kind.CRITICAL)));
        Problem problem = Problem.builder()
                .grid(GRID)
                .people(List.of(
                        new Person(S1, Person.Role.STUDENT, List.of()),
                        new Person(T1, Person.Role.TEACHER, List.of()),
                        new Person(T2, Person.Role.TEACHER, List.of()),
                        t3Busy,
                        new Person(T4, Person.Role.TEACHER, List.of())))
                .rooms(List.of(new Room(R1, 10, List.of(PROJECTOR), List.of()),
                        new Room(ONLINE, null, List.of(), List.of(), true)))
                .commissionPool(List.of(
                        new CommissionCandidate(T2, true),
                        new CommissionCandidate(T3, true),
                        new CommissionCandidate(T4, false)))
                .events(List.of(defense, blocker))
                .roomChangeBuffer(3)
                .weights(Weights.DEFAULT)
                .build();
        Assignment fixedBlocker = new Assignment(E2, slot(0, 10, 0), ONLINE, List.of());

        // Without existing commission: at 10:00 neither chair (T2, T3) is free, so 10:00 is excluded.
        List<PlacementCandidates.Candidate> withoutCommission =
                PlacementCandidates.find(problem, List.of(fixedBlocker), E1, null);
        assertThat(withoutCommission).noneMatch(c -> c.start() == slot(0, 10, 0));
        assertThat(withoutCommission).anyMatch(c -> c.start() == slot(0, 10, 30));

        // With existing commission [T2, T4]: blocked whenever T2 is busy (10:00), free at 10:30.
        Assignment existing = new Assignment(E1, slot(1, 9, 0), R1, List.of(T2, T4), OptionalLong.of(T2));
        List<PlacementCandidates.Candidate> withExisting =
                PlacementCandidates.find(problem, List.of(fixedBlocker), E1, existing);
        assertThat(withExisting).noneMatch(c -> c.start() == slot(0, 10, 0));
        assertThat(withExisting).anyMatch(c -> c.start() == slot(0, 10, 30));
    }

    @Test
    void studentCriticalBusyIsSoftInGroupEventsAndHardInIndividualEvents() {
        Person busyStudent = new Person(S1, Person.Role.STUDENT, List.of(
                new Person.Busy(new SlotRange(slot(0, 9, 0), slot(0, 12, 0)), Person.Busy.Kind.CRITICAL)));
        Event individual = new Event(E1, 6, Event.Scope.INDIVIDUAL, Event.Format.ONLINE,
                List.of(S1, T1), Event.CommissionRequirement.NONE, List.of(), List.of(), 0);
        Event group = new Event(E2, 6, Event.Scope.GROUP, Event.Format.ONLINE,
                List.of(S1, T1), Event.CommissionRequirement.NONE, List.of(), List.of(), 0);
        Problem problem = Problem.builder()
                .grid(GRID)
                .people(List.of(busyStudent, new Person(T1, Person.Role.TEACHER, List.of())))
                .rooms(List.of(new Room(ONLINE, null, List.of(), List.of(), true)))
                .events(List.of(individual, group))
                .roomChangeBuffer(3)
                .weights(Weights.DEFAULT)
                .build();

        assertThat(PlacementCandidates.find(problem, List.of(), E1, null))
                .noneMatch(c -> GRID.dayOf(c.start()) == 0);
        assertThat(PlacementCandidates.find(problem, List.of(), E2, null))
                .anyMatch(c -> GRID.dayOf(c.start()) == 0);
    }

    private static Problem.ProblemBuilder baseProblem(List<Event> events) {
        return Problem.builder()
                .grid(GRID)
                .people(List.of(
                        new Person(S1, Person.Role.STUDENT, List.of()),
                        new Person(T1, Person.Role.TEACHER, List.of()),
                        new Person(T2, Person.Role.TEACHER, List.of())))
                .rooms(List.of(
                        new Room(R1, 10, List.of(PROJECTOR), List.of()),
                        new Room(R2, 10, List.of(), List.of()),
                        new Room(ONLINE, null, List.of(), List.of(), true)))
                .events(events)
                .roomChangeBuffer(3)
                .weights(Weights.DEFAULT);
    }

    private static int slot(int day, int hour, int minute) {
        return day * DAY + (hour * 60 + minute) / 5;
    }
}

package ru.vk.itmo.scheduler.slotwise.solver.timefold;

import ai.timefold.solver.core.api.domain.entity.PlanningEntity;
import ai.timefold.solver.core.api.domain.entity.PlanningPin;
import ai.timefold.solver.core.api.domain.lookup.PlanningId;
import ai.timefold.solver.core.api.domain.solution.PlanningEntityCollectionProperty;
import ai.timefold.solver.core.api.domain.solution.PlanningScore;
import ai.timefold.solver.core.api.domain.solution.PlanningSolution;
import ai.timefold.solver.core.api.domain.solution.ProblemFactCollectionProperty;
import ai.timefold.solver.core.api.domain.valuerange.ValueRangeProvider;
import ai.timefold.solver.core.api.domain.variable.PlanningVariable;
import ai.timefold.solver.core.api.score.buildin.hardmediumsoftlong.HardMediumSoftLongScore;
import ru.vk.itmo.scheduler.slotwise.domain.Assignment;
import ru.vk.itmo.scheduler.slotwise.domain.BusyRules;
import ru.vk.itmo.scheduler.slotwise.domain.CommissionCandidate;
import ru.vk.itmo.scheduler.slotwise.domain.Dependency;
import ru.vk.itmo.scheduler.slotwise.domain.Event;
import ru.vk.itmo.scheduler.slotwise.domain.Problem;
import ru.vk.itmo.scheduler.slotwise.domain.Room;
import ru.vk.itmo.scheduler.slotwise.domain.SlotRange;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/** One placement per event. Separate commission seats avoid enumerating every possible panel. */
@PlanningSolution
public class TimefoldSchedule {
    @PlanningEntityCollectionProperty
    List<Meeting> meetings;
    @PlanningEntityCollectionProperty
    List<CommissionSeat> seats;
    @ProblemFactCollectionProperty
    List<Dependency> dependencies;
    @ProblemFactCollectionProperty
    List<UnplaceableMeeting> unplaceable;
    @PlanningScore
    HardMediumSoftLongScore score;

    public TimefoldSchedule() {
    }

    static TimefoldSchedule create(Problem problem, List<Assignment> initialAssignments, BooleanSupplier stopped) {
        var schedule = new TimefoldSchedule();
        schedule.meetings = new ArrayList<>();
        schedule.seats = new ArrayList<>();
        schedule.dependencies = problem.dependencies();
        schedule.unplaceable = new ArrayList<>();
        Map<Long, Assignment> initial = index(initialAssignments);
        Map<Long, Assignment> baseline = index(problem.baseline());
        for (Event event : problem.events()) {
            if (stopped.getAsBoolean()) {
                return schedule;
            }
            var meeting = new Meeting(problem, event, initial.get(event.id()), baseline.get(event.id()));
            if (meeting.starts.isEmpty()) {
                schedule.unplaceable.add(new UnplaceableMeeting(event.id(), meeting.removalCost()));
                continue;
            }
            schedule.meetings.add(meeting);
            addSeats(schedule.seats, meeting, initial.get(event.id()));
        }
        return schedule;
    }

    List<Assignment> assignments() {
        var panels = seats.stream().collect(Collectors.groupingBy(CommissionSeat::eventId,
                Collectors.mapping(CommissionSeat::selected, Collectors.toList())));
        return meetings.stream().filter(Meeting::assigned)
                .map(meeting -> meeting.placement(panels.getOrDefault(meeting.eventId, List.of())).assignment())
                .toList();
    }

    private static Map<Long, Assignment> index(List<Assignment> assignments) {
        return assignments.stream().collect(Collectors.toMap(Assignment::eventId, Function.identity()));
    }

    private static void addSeats(List<CommissionSeat> seats, Meeting meeting, Assignment initial) {
        var members = initial == null ? List.<Long>of() : initial.commission();
        var chair = initial == null ? OptionalLong.empty() : initial.chair();
        if (chair.isPresent()) {
            members = new ArrayList<>(members);
            members.remove(Long.valueOf(chair.getAsLong()));
            members.addFirst(chair.getAsLong());
        }
        var eligible = meeting.eligible;
        var chairs = eligible.stream().filter(CommissionCandidate::canChair).map(CommissionCandidate::personId).toList();
        var candidates = eligible.stream().map(CommissionCandidate::personId).toList();
        var startingPanel = new ArrayList<Long>();
        for (int i = 0; i < meeting.event.commission().size(); i++) {
            boolean chairSeat = i == 0 && (meeting.event.commission().chairRequired() || meeting.fixed && chair.isPresent());
            var values = chairSeat ? chairs : candidates;
            long member = initial != null ? members.get(i) : values.stream()
                    .filter(id -> !startingPanel.contains(id)).findFirst().orElseThrow();
            startingPanel.add(member);
            seats.add(new CommissionSeat(seats.size(), meeting, values, member, chairSeat));
        }
    }

    @PlanningEntity
    public static class Meeting {
        @PlanningId
        long eventId;
        Problem problem;
        Event event;
        Assignment baseline;
        List<CommissionCandidate> eligible;
        @ValueRangeProvider(id = "starts")
        List<Integer> starts;
        @ValueRangeProvider(id = "rooms")
        List<Room> rooms;
        @PlanningVariable(valueRangeProviderRefs = "starts", allowsUnassigned = true)
        Integer start;
        @PlanningVariable(valueRangeProviderRefs = "rooms")
        Room room;
        @PlanningPin
        boolean fixed;

        public Meeting() {
        }

        Meeting(Problem problem, Event event, Assignment initial, Assignment baseline) {
            this.problem = problem;
            this.event = event;
            this.eventId = event.id();
            this.baseline = baseline;
            eligible = problem.commissionPool().stream()
                    .filter(candidate -> !event.participants().contains(candidate.personId())
                            && !event.commissionExcluded().contains(candidate.personId()))
                    .toList();
            rooms = problem.rooms().stream().filter(this::fits).toList();
            boolean hasPanel = eligible.size() >= event.commission().size()
                    && (!event.commission().chairRequired() || eligible.stream().anyMatch(CommissionCandidate::canChair));
            starts = hasPanel && !rooms.isEmpty() ? workingStarts() : List.of();
            fixed = problem.pinned(eventId).isPresent();
            start = initial == null ? null : initial.start();
            room = initial == null ? (rooms.isEmpty() ? null : rooms.getFirst()) : problem.room(initial.roomId());
        }

        private boolean fits(Room candidate) {
            return event.format() == Event.Format.ONLINE ? candidate.online()
                    : !candidate.online() && candidate.capacity() >= (long) event.participants().size() + event.commission().size()
                    && candidate.equipment().containsAll(event.equipment());
        }

        private List<Integer> workingStarts() {
            var blocked = new BitSet();
            for (long id : event.participants()) {
                var person = problem.person(id);
                for (var busy : person.busy()) {
                    if (BusyRules.isHard(person.role(), busy.kind(), event.scope())) {
                        blocked.set(busy.range().start(), busy.range().end());
                    }
                }
            }
            return problem.grid().workingPeriods().stream()
                    .flatMapToInt(period -> IntStream.rangeClosed(period.start(), period.end() - event.duration()))
                    .filter(slot -> {
                        int firstBusy = blocked.nextSetBit(slot);
                        return firstBusy < 0 || firstBusy >= slot + event.duration();
                    })
                    .boxed().toList();
        }

        boolean assigned() {
            return start != null;
        }

        long removalCost() {
            return baseline == null ? 0 : problem.weights().movedEvents();
        }

        Placement placement(List<Selection> selections) {
            var panel = selections.stream().map(Selection::member).sorted().distinct().toList();
            var chair = selections.stream().filter(Selection::chair).mapToLong(Selection::member).findFirst();
            if (!fixed && chair.isEmpty() && baseline != null && baseline.chair().isPresent()
                    && panel.contains(baseline.chair().getAsLong())) {
                chair = baseline.chair();
            }
            return new Placement(problem, event, baseline, room, SlotRange.ofLength(start, event.duration()),
                    problem.grid().dayOf(start), panel, chair, selections.size() - panel.size());
        }
    }

    @PlanningEntity
    public static class CommissionSeat {
        @PlanningId
        long id;
        Meeting meeting;
        @ValueRangeProvider(id = "candidates")
        List<Long> candidates;
        @PlanningVariable(valueRangeProviderRefs = "candidates")
        Long member;
        boolean chair;
        @PlanningPin
        boolean fixed;

        public CommissionSeat() {
        }

        CommissionSeat(long id, Meeting meeting, List<Long> candidates, long member, boolean chair) {
            this.id = id;
            this.meeting = meeting;
            this.candidates = candidates;
            this.member = member;
            this.chair = chair;
            this.fixed = meeting.fixed;
        }

        long eventId() {
            return meeting.eventId;
        }

        Selection selected() {
            return new Selection(Objects.requireNonNull(member), chair);
        }
    }

    record Selection(long member, boolean chair) {
    }

    record UnplaceableMeeting(long eventId, long removalCost) {
    }

    record Placement(Problem problem, Event event, Assignment baseline, Room room, SlotRange range, int day,
                     List<Long> panel, OptionalLong chair, int duplicateMembers) {
        long eventId() {
            return event.id();
        }

        Assignment assignment() {
            return new Assignment(eventId(), range.start(), room.id(), panel, chair);
        }
    }
}

package ru.vk.itmo.scheduler.slotwise.solver.cpsat;

import com.google.ortools.Loader;
import com.google.ortools.sat.CpSolver;
import ru.vk.itmo.scheduler.slotwise.domain.Assignment;
import ru.vk.itmo.scheduler.slotwise.domain.BusyRules;
import ru.vk.itmo.scheduler.slotwise.domain.Event;
import ru.vk.itmo.scheduler.slotwise.domain.Person;
import ru.vk.itmo.scheduler.slotwise.domain.Problem;
import ru.vk.itmo.scheduler.slotwise.domain.Room;
import ru.vk.itmo.scheduler.slotwise.domain.SlotRange;
import ru.vk.itmo.scheduler.slotwise.domain.validation.ScheduleValidator;
import ru.vk.itmo.scheduler.slotwise.solver.cpsat.exception.BudgetExhaustedException;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.function.UnaryOperator;

/** Checks a single omitted event with all other assignments fixed to the selected variant. */
public final class CpsatExplanation {
    public enum Status {
        PLACEABLE, SUGGESTION_FOUND, NO_SUGGESTION, BUDGET_EXHAUSTED
    }

    public enum Change {
        ADD_ROOM_EQUIPMENT, PROVIDE_LARGER_ROOM, REVIEW_CRITICAL_BUSY_TIME
    }

    public record Adjustment(Change change, long subjectId, Optional<SlotRange> affectedRange) {
    }

    public record Suggestion(List<Adjustment> adjustments, Assignment placement) {
        public Suggestion {
            adjustments = List.copyOf(adjustments);
        }
    }

    public record Result(Status status, Optional<Suggestion> suggestion) {
        private Result(Status status) {
            this(status, Optional.empty());
        }
    }

    private record Trial(Adjustment adjustment, UnaryOperator<Problem> apply) {
    }

    public CpsatExplanation() {
        Loader.loadNativeLibraries();
    }

    public Result explain(Problem problem, List<Assignment> fixed, long eventId, Duration budget) {
        long deadline = System.nanoTime() + budget.toNanos();
        try {
            remaining(deadline);
            var target = problem.event(eventId);
            var input = restrictToFixedAssignments(problem, fixed, target);
            if (placement(input, target.id(), deadline).isPresent()) {
                return new Result(Status.PLACEABLE);
            }
            var trials = trials(input, target);
            // Exhaust each smaller cardinality before looking for a larger combination.
            for (int size = 1; size <= trials.size(); size++) {
                var selection = new int[size];
                for (int index = 0; index < size; index++) {
                    selection[index] = index;
                }
                do {
                    remaining(deadline);
                    var adjusted = input;
                    var changes = new ArrayList<Adjustment>(size);
                    for (int index : selection) {
                        remaining(deadline);
                        var trial = trials.get(index);
                        adjusted = trial.apply().apply(adjusted);
                        changes.add(trial.adjustment());
                    }
                    var confirmed = placement(adjusted, eventId, deadline);
                    if (confirmed.isPresent()) {
                        return new Result(Status.SUGGESTION_FOUND,
                                Optional.of(new Suggestion(changes, confirmed.orElseThrow())));
                    }
                } while (advance(selection, trials.size()));
            }
            return new Result(Status.NO_SUGGESTION);
        } catch (BudgetExhaustedException exhausted) {
            return new Result(Status.BUDGET_EXHAUSTED);
        }
    }

    private static boolean advance(int[] selection, int trialCount) {
        for (int index = selection.length - 1; index >= 0; index--) {
            if (selection[index] < trialCount - selection.length + index) {
                selection[index]++;
                for (int next = index + 1; next < selection.length; next++) {
                    selection[next] = selection[next - 1] + 1;
                }
                return true;
            }
        }
        return false;
    }

    private static Problem restrictToFixedAssignments(Problem problem, List<Assignment> fixed, Event target) {
        var pins = fixed.stream().filter(assignment -> assignment.eventId() != target.id()).toList();
        var eventIds = new HashSet<Long>();
        eventIds.add(target.id());
        pins.forEach(assignment -> eventIds.add(assignment.eventId()));
        return problem.toBuilder().clearEvents()
                .events(problem.events().stream().filter(event -> eventIds.contains(event.id())).toList())
                .clearDependencies().dependencies(problem.dependencies().stream()
                        .filter(dependency -> eventIds.contains(dependency.before()) && eventIds.contains(dependency.after()))
                        .toList())
                .clearPinned().pinned(pins).clearBaseline().build();
    }

    private static Optional<Assignment> placement(Problem input, long eventId, long deadline) {
        remaining(deadline);
        var model = new CpsatModel(input, () -> remaining(deadline));
        model.model.addEquality(model.events.get(eventId).assigned, 1);
        var solver = new CpSolver();
        solver.getParameters().setNumWorkers(1).setCpModelProbingLevel(0)
                .setMaxTimeInSeconds(remaining(deadline) / (double) TimeUnit.SECONDS.toNanos(1));
        var status = solver.solve(model.model);
        remaining(deadline);
        return switch (status) {
            case OPTIMAL, FEASIBLE -> {
                var assignments = model.assignments(solver::value);
                if (!ScheduleValidator.validate(input, assignments).feasible()) {
                    throw new IllegalStateException("CP-SAT returned an invalid diagnostic placement");
                }
                yield assignments.stream().filter(assignment -> assignment.eventId() == eventId).findFirst();
            }
            case INFEASIBLE -> Optional.empty();
            case UNKNOWN -> throw new BudgetExhaustedException("The diagnostic search did not finish within its budget");
            default -> throw new IllegalStateException("Invalid CP-SAT diagnostic model: " + solver.solutionInfo());
        };
    }

    private static List<Trial> trials(Problem input, Event target) {
        var trials = new ArrayList<Trial>();
        int seats = Math.addExact(target.participants().size(), target.commission().size());
        if (target.format() != Event.Format.ONLINE) {
            for (var room : input.rooms()) {
                if (room.online()) {
                    continue;
                }
                if (!room.equipment().containsAll(target.equipment())) {
                    var adjustment = new Adjustment(Change.ADD_ROOM_EQUIPMENT, room.id(), Optional.empty());
                    trials.add(new Trial(adjustment, problem -> updateRoom(problem, room.id(), current -> {
                        var equipment = new HashSet<>(current.equipment());
                        equipment.addAll(target.equipment());
                        return new Room(current.id(), current.capacity(), List.copyOf(equipment), current.busy());
                    })));
                }
                if (room.capacity() < seats) {
                    var adjustment = new Adjustment(Change.PROVIDE_LARGER_ROOM, room.id(), Optional.empty());
                    trials.add(new Trial(adjustment, problem -> updateRoom(problem, room.id(), current ->
                            new Room(current.id(), seats, current.equipment(), current.busy()))));
                }
            }
        }
        for (long personId : target.participants()) {
            var person = input.person(personId);
            for (var busy : person.busy().stream().distinct().toList()) {
                if (busy.kind() == Person.Busy.Kind.CRITICAL && BusyRules.isHard(person.role(), busy.kind(), target.scope())) {
                    var adjustment = new Adjustment(Change.REVIEW_CRITICAL_BUSY_TIME, personId, Optional.of(busy.range()));
                    trials.add(new Trial(adjustment, problem -> freePersonalTime(problem, personId, busy)));
                }
            }
        }
        return trials;
    }

    private static Problem updateRoom(Problem input, long roomId, UnaryOperator<Room> update) {
        return input.toBuilder().clearRooms().rooms(input.rooms().stream()
                .map(room -> room.id() == roomId ? update.apply(room) : room).toList()).build();
    }

    private static Problem freePersonalTime(Problem input, long personId, Person.Busy interval) {
        var person = input.person(personId);
        var busy = person.busy().stream().filter(existing -> !existing.equals(interval)).toList();
        var available = new Person(person.id(), person.role(), busy);
        return input.toBuilder().clearPeople().people(input.people().stream()
                .map(existing -> existing.id() == person.id() ? available : existing).toList()).build();
    }

    private static long remaining(long deadline) {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0 || Thread.currentThread().isInterrupted()) {
            throw new BudgetExhaustedException("The diagnostic time budget was exhausted");
        }
        return remaining;
    }
}

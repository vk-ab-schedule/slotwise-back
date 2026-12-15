package ru.vk.itmo.scheduler.slotwise.datagen.benchmark;

import lombok.NonNull;
import ru.vk.itmo.scheduler.slotwise.domain.CommissionCandidate;
import ru.vk.itmo.scheduler.slotwise.domain.Event;
import ru.vk.itmo.scheduler.slotwise.domain.Person;
import ru.vk.itmo.scheduler.slotwise.domain.Problem;
import ru.vk.itmo.scheduler.slotwise.domain.Room;
import ru.vk.itmo.scheduler.slotwise.domain.SlotRange;
import ru.vk.itmo.scheduler.slotwise.domain.TimeGrid;
import ru.vk.itmo.scheduler.slotwise.domain.Weights;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Converts a Thesis Defense Timetabling (TDTT, Battistutta et al., 2019, {@code .dzn}) instance
 * into a SlotWise {@link Problem}.
 *
 * <p>Each candidate defense becomes an individual onsite event with the candidate and their supervisor
 * as mandatory participants, and a commission drawn from the faculty pool (H6) with a Level-1 full
 * professor required as chair. Non-simultaneous sessions occupy separate day blocks of
 * {@code MaxCandidates} slots each so per-session capacity and faculty unavailability (H4) map 1-to-1.
 *
 * <p>When an instance contains simultaneous sessions (such as {@code tdtt-toy}), simultaneous sessions
 * share a day block with one dedicated room per session; supervisor unavailability for a specific
 * simultaneous session is enforced via room equipment exclusion tags (H5), while asymmetric
 * unavailability of commission members across simultaneous sessions is relaxed to the intersection of
 * the block because {@link Person.Busy} in SlotWise is time-based rather than room-based.
 */
public final class TdttBenchmarkParser {
    private static final LocalDate FIRST_DAY = LocalDate.of(2026, 6, 1);
    private static final int SLOT_MINUTES = 60;
    private static final int SLOTS_PER_DAY = 24;
    private static final Pattern NUMBER = Pattern.compile("\\d+");
    private static final Pattern SET_LITERAL = Pattern.compile("\\{([^}]*)}");

    private TdttBenchmarkParser() {
    }

    public static Problem parse(@NonNull Path path) throws IOException {
        return parse(Files.readString(path, StandardCharsets.UTF_8));
    }

    public static Problem parse(@NonNull String content) {
        int sessions = parseIntField(content, "Sessions");
        int facultyMembers = parseIntField(content, "FacultyMembers");
        int candidates = parseIntField(content, "Candidates");
        int maxCandidates = parseIntField(content, "MaxCandidates");
        List<int[]> levelLimits = parse2dIntArray(content, "LimitMembersForLevel");
        List<int[]> simultaneousPairs = parse2dIntArray(content, "SimultaneousSessions");
        List<Integer> academicLevels = parseIntArray(content, "AcademicLevel");
        List<Set<Integer>> unavailability = parseSetArray(content, "Unavailability");
        List<Integer> supervisors = parseIntArray(content, "Supervisor");

        if (sessions <= 0 || facultyMembers <= 0 || candidates <= 0 || maxCandidates <= 0 || maxCandidates > SLOTS_PER_DAY) {
            throw new IllegalArgumentException("Invalid TDTT dimensions: sessions=" + sessions
                    + ", faculty=" + facultyMembers + ", candidates=" + candidates + ", maxCandidates=" + maxCandidates);
        }
        if (academicLevels.size() != facultyMembers || unavailability.size() != facultyMembers) {
            throw new IllegalArgumentException("TDTT faculty array lengths do not match FacultyMembers=" + facultyMembers);
        }
        if (supervisors.size() != candidates) {
            throw new IllegalArgumentException("TDTT Supervisor length does not match Candidates=" + candidates);
        }

        // Last row of LimitMembersForLevel gives [minTotal, maxTotal] committee size (including the supervisor).
        int minTotalCommittee = levelLimits.isEmpty() ? 3 : levelLimits.getLast()[0];
        int commissionSize = Math.max(1, minTotalCommittee - 1);

        List<List<Integer>> blocks = buildSessionBlocks(sessions, simultaneousPairs);
        int blockCount = blocks.size();
        int slotCount = (blockCount - 1) * SLOTS_PER_DAY + maxCandidates;
        List<SlotRange> workingPeriods = new ArrayList<>(blockCount);
        for (int b = 0; b < blockCount; b++) {
            workingPeriods.add(SlotRange.ofLength(b * SLOTS_PER_DAY, maxCandidates));
        }
        Instant origin = FIRST_DAY.atStartOfDay(ZoneOffset.UTC).toInstant();
        TimeGrid grid = new TimeGrid(origin, ZoneOffset.UTC, SLOT_MINUTES, slotCount, workingPeriods);

        boolean hasSimultaneous = blocks.stream().anyMatch(block -> block.size() > 1);
        int roomCapacity = commissionSize + 2;
        List<Room> rooms;
        int[] blockOfSession = new int[sessions + 1];
        Set<Integer> simultaneousSessions = new LinkedHashSet<>();
        for (int b = 0; b < blockCount; b++) {
            List<Integer> block = blocks.get(b);
            for (int session : block) {
                blockOfSession[session] = b;
            }
            if (block.size() > 1) {
                simultaneousSessions.addAll(block);
            }
        }
        if (!hasSimultaneous) {
            rooms = List.of(new Room(1L, roomCapacity, List.of(), List.of(), false));
        } else {
            // Give each session its own room (open only in its block) so supervisor unavailability for a
            // specific simultaneous session can be enforced via exclusion equipment tags (every room except s
            // carries tag s; an event whose supervisor is unavailable in session s requires tag s).
            rooms = new ArrayList<>(sessions);
            for (int s = 1; s <= sessions; s++) {
                List<SlotRange> roomBusy = new ArrayList<>(blockCount - 1);
                for (int b = 0; b < blockCount; b++) {
                    if (b != blockOfSession[s]) {
                        roomBusy.add(workingPeriods.get(b));
                    }
                }
                List<Long> equipment = new ArrayList<>(simultaneousSessions.size());
                for (int simSession : simultaneousSessions) {
                    if (simSession != s) {
                        equipment.add((long) simSession);
                    }
                }
                rooms.add(new Room(s, roomCapacity, equipment, roomBusy, false));
            }
        }

        List<Person> people = new ArrayList<>(facultyMembers + candidates);
        List<CommissionCandidate> commissionPool = new ArrayList<>(facultyMembers);
        for (int f = 0; f < facultyMembers; f++) {
            long teacherId = f + 1L;
            Set<Integer> unavSessions = unavailability.get(f);
            List<Person.Busy> busy = new ArrayList<>();
            for (int b = 0; b < blockCount; b++) {
                // Exact for non-simultaneous blocks (size 1). For simultaneous blocks, time-based Person.Busy
                // can only block the whole block when the faculty member is unavailable in every session of it;
                // per-session supervisor unavailability in simultaneous blocks is enforced via room tags below.
                if (unavSessions.containsAll(blocks.get(b))) {
                    busy.add(new Person.Busy(workingPeriods.get(b), Person.Busy.Kind.CRITICAL));
                }
            }
            people.add(new Person(teacherId, Person.Role.TEACHER, busy));
            commissionPool.add(new CommissionCandidate(teacherId, academicLevels.get(f) == 1));
        }

        List<Event> events = new ArrayList<>(candidates);
        Event.CommissionRequirement commissionRequirement = new Event.CommissionRequirement(commissionSize, true);
        for (int c = 0; c < candidates; c++) {
            long studentId = facultyMembers + c + 1L;
            int supervisorIndex = supervisors.get(c) - 1;
            long supervisorId = supervisors.get(c);
            List<Long> requiredEquipment = List.of();
            if (hasSimultaneous) {
                Set<Integer> supervisorUnav = unavailability.get(supervisorIndex);
                List<Long> excludedSessions = new ArrayList<>();
                for (int simSession : simultaneousSessions) {
                    List<Integer> block = blocks.get(blockOfSession[simSession]);
                    if (supervisorUnav.contains(simSession) && !supervisorUnav.containsAll(block)) {
                        excludedSessions.add((long) simSession);
                    }
                }
                requiredEquipment = excludedSessions;
            }
            people.add(new Person(studentId, Person.Role.STUDENT, List.of()));
            events.add(new Event(
                    c + 1L,
                    1,
                    Event.Scope.INDIVIDUAL,
                    Event.Format.ONSITE,
                    List.of(supervisorId, studentId),
                    commissionRequirement,
                    List.of(supervisorId),
                    requiredEquipment,
                    0));
        }

        return Problem.builder()
                .grid(grid)
                .people(people)
                .rooms(rooms)
                .commissionPool(commissionPool)
                .events(events)
                .roomChangeBuffer(0)
                .weights(Weights.DEFAULT)
                .build();
    }

    private static List<List<Integer>> buildSessionBlocks(int sessions, List<int[]> simultaneousPairs) {
        int[] parent = new int[sessions + 1];
        for (int i = 1; i <= sessions; i++) {
            parent[i] = i;
        }
        for (int[] pair : simultaneousPairs) {
            if (pair.length >= 2) {
                union(parent, pair[0], pair[1]);
            }
        }
        Map<Integer, List<Integer>> groups = new LinkedHashMap<>();
        for (int s = 1; s <= sessions; s++) {
            groups.computeIfAbsent(find(parent, s), ignored -> new ArrayList<>()).add(s);
        }
        return new ArrayList<>(groups.values());
    }

    private static int find(int[] parent, int x) {
        while (parent[x] != x) {
            parent[x] = parent[parent[x]];
            x = parent[x];
        }
        return x;
    }

    private static void union(int[] parent, int a, int b) {
        int ra = find(parent, a);
        int rb = find(parent, b);
        if (ra != rb) {
            parent[rb] = ra;
        }
    }

    private static String extractValue(String content, String name) {
        Pattern pattern = Pattern.compile("\\b" + Pattern.quote(name) + "\\s*=\\s*(.*?);", Pattern.DOTALL);
        Matcher matcher = pattern.matcher(content);
        if (!matcher.find()) {
            throw new IllegalArgumentException("Missing TDTT field: " + name);
        }
        return matcher.group(1).trim();
    }

    private static int parseIntField(String content, String name) {
        return Integer.parseInt(extractValue(content, name));
    }

    private static List<Integer> parseIntArray(String content, String name) {
        String raw = extractValue(content, name);
        List<Integer> values = new ArrayList<>();
        Matcher matcher = NUMBER.matcher(raw);
        while (matcher.find()) {
            values.add(Integer.parseInt(matcher.group()));
        }
        return values;
    }

    private static List<int[]> parse2dIntArray(String content, String name) {
        String raw = extractValue(content, name);
        if (!raw.contains("|")) {
            return List.of();
        }
        String inner = raw.substring(raw.indexOf('|') + 1, raw.lastIndexOf('|'));
        List<int[]> rows = new ArrayList<>();
        for (String rowText : inner.split("\\|")) {
            String trimmed = rowText.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            List<Integer> nums = new ArrayList<>();
            Matcher matcher = NUMBER.matcher(trimmed);
            while (matcher.find()) {
                nums.add(Integer.parseInt(matcher.group()));
            }
            rows.add(nums.stream().mapToInt(Integer::intValue).toArray());
        }
        return rows;
    }

    private static List<Set<Integer>> parseSetArray(String content, String name) {
        String raw = extractValue(content, name);
        List<Set<Integer>> sets = new ArrayList<>();
        Matcher setMatcher = SET_LITERAL.matcher(raw);
        while (setMatcher.find()) {
            Set<Integer> items = new LinkedHashSet<>();
            Matcher numMatcher = NUMBER.matcher(setMatcher.group(1));
            while (numMatcher.find()) {
                items.add(Integer.parseInt(numMatcher.group()));
            }
            sets.add(items);
        }
        return sets;
    }
}

import ru.vk.itmo.scheduler.slotwise.datagen.DatasetGenerator;
import ru.vk.itmo.scheduler.slotwise.datagen.DatasetProfile;
import ru.vk.itmo.scheduler.slotwise.datagen.benchmark.ExternalBenchmark;
import ru.vk.itmo.scheduler.slotwise.domain.Problem;
import ru.vk.itmo.scheduler.slotwise.domain.solver.ProgressListener;
import ru.vk.itmo.scheduler.slotwise.domain.solver.SchedulingSolver;
import ru.vk.itmo.scheduler.slotwise.domain.solver.SolveParams;
import ru.vk.itmo.scheduler.slotwise.domain.solver.SolveResult;
import ru.vk.itmo.scheduler.slotwise.domain.solver.SolveStatus;
import ru.vk.itmo.scheduler.slotwise.domain.validation.ScheduleValidator;
import ru.vk.itmo.scheduler.slotwise.domain.validation.SoftConstraint;
import ru.vk.itmo.scheduler.slotwise.solver.cpsat.CpsatSolver;
import ru.vk.itmo.scheduler.slotwise.solver.greedy.GreedySolver;
import ru.vk.itmo.scheduler.slotwise.solver.timefold.TimefoldSolver;

import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.LongFunction;

public final class CompareSolvers {
    private record Solver(String name, SchedulingSolver algorithm) {
    }

    private record DatasetEntry(String name, LongFunction<Problem> loader) {
    }

    public static void main(String[] args) throws Exception {
        Solver[] solvers = {
                new Solver("greedy", new GreedySolver()),
                new Solver("CP-SAT", new CpsatSolver(new GreedySolver())),
                new Solver("Timefold", new TimefoldSolver(new GreedySolver()))
        };
        List<DatasetEntry> datasets = resolveDatasets(args.length >= 4 ? args[3] : "all");

        var warmup = DatasetGenerator.problem(DatasetProfile.S, 1L);
        for (var solver : solvers) {
            solver.algorithm().solve(warmup, new SolveParams(Duration.ofSeconds(1), 1L), ProgressListener.NONE);
        }
        System.out.printf("JDK %s | %s %s | %d logical CPUs%n",
                Runtime.version(), System.getProperty("os.name"), System.getProperty("os.arch"),
                Runtime.getRuntime().availableProcessors());
        int round = 0;
        try (var csv = new PrintWriter(Files.newBufferedWriter(Path.of(args[0])))) {
            csv.println("dataset,events,seed,limit_seconds,solver,wall_ms,status,assigned,U,P,hard_violations,best_bound,teacher_gaps_hours,commission_load_range_hours,commission_load_stddev_hours,penalty_gap");
            for (var dataset : datasets) {
                for (String seedText : args[1].split(",")) {
                    long seed = Long.parseLong(seedText.trim());
                    var problem = dataset.loader().apply(seed);
                    for (String limitText : args[2].split(",")) {
                        int limit = Integer.parseInt(limitText.trim());
                        var params = new SolveParams(Duration.ofSeconds(limit), seed);
                        int startIdx = round++ % solvers.length;
                        for (int offset = 0; offset < solvers.length; offset++) {
                            run(csv, dataset.name(), problem, seed, limit, params,
                                    solvers[(startIdx + offset) % solvers.length]);
                        }
                    }
                }
            }
            if (csv.checkError()) {
                throw new IllegalStateException("Could not write benchmark CSV");
            }
        }
    }

    private static List<DatasetEntry> resolveDatasets(String spec) {
        String normalized = spec == null || spec.isBlank() ? "all" : spec.trim();
        List<DatasetEntry> result = new ArrayList<>();
        for (String rawToken : normalized.split(",")) {
            String token = rawToken.trim();
            if (token.isEmpty()) {
                continue;
            }
            if ("all".equalsIgnoreCase(token)) {
                addSynthetic(result);
                addExternal(result);
            } else if ("synthetic".equalsIgnoreCase(token)) {
                addSynthetic(result);
            } else if ("external".equalsIgnoreCase(token)) {
                addExternal(result);
            } else {
                Optional<ExternalBenchmark> external = ExternalBenchmark.find(token);
                if (external.isPresent()) {
                    ExternalBenchmark benchmark = external.get();
                    Problem cached = benchmark.load();
                    result.add(new DatasetEntry(benchmark.id(), seed -> cached));
                } else {
                    DatasetProfile profile = DatasetProfile.valueOf(token.toUpperCase(Locale.ROOT));
                    result.add(new DatasetEntry(profile.name(), seed -> DatasetGenerator.problem(profile, seed)));
                }
            }
        }
        if (result.isEmpty()) {
            throw new IllegalArgumentException("No datasets resolved from: " + spec);
        }
        return result;
    }

    private static void addSynthetic(List<DatasetEntry> target) {
        for (var profile : new DatasetProfile[]{DatasetProfile.S, DatasetProfile.M, DatasetProfile.TIGHT, DatasetProfile.L}) {
            target.add(new DatasetEntry(profile.name(), seed -> DatasetGenerator.problem(profile, seed)));
        }
    }

    private static void addExternal(List<DatasetEntry> target) {
        for (ExternalBenchmark benchmark : ExternalBenchmark.realInstances()) {
            Problem cached = benchmark.load();
            target.add(new DatasetEntry(benchmark.id(), seed -> cached));
        }
    }

    private static void run(PrintWriter csv, String dataset, Problem problem, long seed,
                            int limit, SolveParams params, Solver solver) {
        long start = System.nanoTime();
        SolveResult result;
        boolean qualityPhaseSkipped = false;
        String limitReason = null;
        try {
            if (solver.algorithm() instanceof CpsatSolver cpsat) {
                CpsatSolver.SolveOutcome outcome = cpsat.solveWithDiagnostics(problem, params, ProgressListener.NONE);
                result = outcome.result();
                qualityPhaseSkipped = outcome.qualityPhaseSkipped();
                limitReason = outcome.limitReason();
            } else {
                result = solver.algorithm().solve(problem, params, ProgressListener.NONE);
            }
        } catch (RuntimeException | OutOfMemoryError error) {
            double elapsed = (System.nanoTime() - start) / 1_000_000.0;
            Throwable cause = error;
            while (cause.getCause() != null) {
                cause = cause.getCause();
            }
            String status = cause instanceof OutOfMemoryError ? "ERROR_OOM" : "ERROR";
            csv.printf(Locale.ROOT, "%s,%d,%d,%d,%s,%.3f,%s,,,,,,,,,%n",
                    dataset, problem.events().size(), seed, limit, solver.name(), elapsed, status);
            csv.flush();
            System.out.printf(Locale.ROOT, "%-13s %2ds %-8s %9.3f ms  %s%n",
                    dataset, limit, solver.name(), elapsed, status);
            error.printStackTrace(System.err);
            return;
        }
        double milliseconds = (System.nanoTime() - start) / 1_000_000.0;
        String status = qualityPhaseSkipped && result.status() == SolveStatus.FEASIBLE
                ? "FEASIBLE_NO_PHASE2" : result.status().name();
        if (result.score().isEmpty()) {
            csv.printf(Locale.ROOT, "%s,%d,%d,%d,%s,%.3f,%s,,,,,,,,,%n",
                    dataset, problem.events().size(), seed, limit, solver.name(), milliseconds, status);
        } else {
            var validation = ScheduleValidator.validate(problem, result.assignments());
            var score = validation.score();
            var raw = validation.rawPenalties();
            String bound = result.penaltyBound().isPresent() ? Long.toString(result.penaltyBound().getAsLong()) : "";
            csv.printf(Locale.ROOT, "%s,%d,%d,%d,%s,%.3f,%s,%d,%d,%d,%d,%s,%.4f,%.4f,%.4f,%s%n",
                    dataset, problem.events().size(), seed, limit, solver.name(), milliseconds, status,
                    result.assignments().size(), score.unassigned(), score.penalty(), validation.violations().size(), bound,
                    raw.getOrDefault(SoftConstraint.S1, 0L) / 60.0,
                    raw.getOrDefault(SoftConstraint.S2, 0L) / 60.0, validation.commissionLoadStdDevMinutes() / 60.0,
                    result.penaltyBound().isPresent()
                            ? Long.toString(score.penalty() - result.penaltyBound().getAsLong()) : "");
            if (!validation.feasible() || !result.score().orElseThrow().equals(score)) {
                throw new IllegalStateException("Result did not match the shared validator: " + solver.name());
            }
        }
        csv.flush();
        String note = limitReason != null ? " [" + limitReason + "]" : "";
        System.out.printf(Locale.ROOT, "%-13s %2ds %-8s %9.3f ms  %s  %s%s%n",
                dataset, limit, solver.name(), milliseconds, status, result.score().map(Object::toString).orElse("-"), note);
    }
}

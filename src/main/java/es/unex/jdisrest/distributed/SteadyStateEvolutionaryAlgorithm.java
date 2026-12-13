package es.unex.jdisrest.distributed;

import org.uma.jmetal.component.catalogue.common.termination.Termination;
import org.uma.jmetal.operator.crossover.CrossoverOperator;
import org.uma.jmetal.operator.mutation.MutationOperator;
import org.uma.jmetal.operator.selection.SelectionOperator;
import org.uma.jmetal.operator.selection.impl.RankingAndCrowdingSelection;
import org.uma.jmetal.parallel.asynchronous.task.ParallelTask;
import org.uma.jmetal.problem.Problem;
import org.uma.jmetal.solution.Solution;
import org.uma.jmetal.util.ConstraintHandling;
import org.uma.jmetal.util.SolutionListUtils;
import org.uma.jmetal.util.archive.Archive;
import org.uma.jmetal.util.archive.impl.BestSolutionsArchive;
import org.uma.jmetal.util.archive.impl.NonDominatedSolutionListArchive;
import org.uma.jmetal.util.observable.Observable;
import org.uma.jmetal.util.observable.ObservableEntity;
import org.uma.jmetal.util.observable.impl.DefaultObservable;
import org.uma.jmetal.util.pseudorandom.JMetalRandom;
import es.unex.jdisrest.util.Log;
import es.unex.jdisrest.util.SolutionVariables;
import es.unex.jdisrest.util.SolutionVariables.VectorLayout;
import es.unex.jdisrest.util.TraceWriter;

import java.io.File;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * Base class for distributed steady-state multi-objective evolutionary algorithms.
 *
 * <p>Provides the shared infrastructure common to all steady-state variants (NSGA-II,
 * SMS-EMOA, MOEA/D): population management, offspring generation (selection → crossover →
 * mutation), duplicate detection via {@link #populationSignatures}, periodic trace output, an
 * optional lineage log ({@link #setLineage}), warm-start loading through {@link WarmStart} or a
 * start from given solutions ({@link #setInitialSolutions}), and the main {@link #run()} loop
 * that drives
 * the algorithm until the stopping criterion is met, a result reaches the optimum the problem
 * declares ({@link KnownOptimum}), the hypervolume of the front of the results stagnates (an
 * optional {@link HypervolumeStagnation}, see {@link #setStagnation}) or a stop is requested.
 *
 * <p>Concrete subclasses override {@link #processComputedTask} to implement their specific
 * environmental selection criterion (e.g., crowding-distance ranking for NSGA-II or
 * hypervolume contribution for SMS-EMOA).
 *
 * <h2>Threads and locks</h2>
 * <ul>
 *   <li>The algorithm thread, the one that calls {@link #run()}, is the only one that processes
 *       results: {@link #processComputedTask}, {@link #updateProgress()} and {@link #saveTrace()}
 *       run there. {@link #evaluations} therefore has a single writer.</li>
 *   <li>REST threads create tasks on demand ({@link #createNewTask()}) and evaluate
 *       {@link #stoppingConditionIsNotMet()}; any thread may call {@link #getEvaluations()},
 *       {@link #setVariation} and {@link #setTermination}. The last takes a private lock with
 *       the algorithm thread's check of the stopping condition.</li>
 *   <li>{@link #population} and {@link #populationSignatures} are read and modified inside
 *       {@code synchronized (population)}, and {@link #createNewTask()} reads {@link #crossover}
 *       and {@link #mutation} under the same lock. {@link #setVariation} takes it too, so no task
 *       mixes an old and a new operator. Subclasses that override {@code createNewTask()} must
 *       read the operators inside that lock as well, and call
 *       {@link #createStartingSolution()} inside it.</li>
 *   <li>{@link #attributes} is a concurrent map: the algorithm thread writes it, REST threads
 *       read it whenever they evaluate the stopping condition.</li>
 *   <li>The external {@link #archive} holds copies of its own, never the population members:
 *       its distance-based subset selection writes density attributes into its members on the
 *       algorithm thread without the population lock, while REST threads copy population
 *       members, attributes included, under that lock.</li>
 * </ul>
 *
 * <h2>Startup</h2>
 * <p>The REST server starts in the constructor, long before {@link #run()} has built the initial
 * tasks and filled {@link #attributes}, which the termination reads. Until then
 * {@link #isReady()} is {@code false} and {@link #stoppingConditionIsNotMet()} answers
 * {@code true} on REST threads without consulting the termination (see both).
 *
 * @param <S> the solution type (e.g., {@code IntegerSolution}, {@code BinarySolution} or
 *            {@code CompositeSolution})
 * @author Jesús Galeano Brajones (Universidad de Extremadura)
 */
public class SteadyStateEvolutionaryAlgorithm<S extends Solution<?>> extends SteadyStateMaster<ParallelTask<S>, List<S>>
        implements ObservableEntity<Map<String, Object>> {

    protected final Problem<S> problem;
    /**
     * Mutation applied to both children of every new task. Replaceable during the run through
     * {@link #setVariation}; read it inside {@code synchronized (population)}.
     */
    protected volatile MutationOperator<S> mutation;
    protected final SelectionOperator<List<S>, List<S>> selection;
    /**
     * Stopping criterion, evaluated on {@link #attributes}. Replaceable during the run through
     * {@link #setTermination}.
     */
    protected volatile Termination termination;
    protected final int populationSize;
    /**
     * The progress the termination and the observers see ({@code EVALUATIONS}, {@code POPULATION},
     * {@code COMPUTING_TIME}), filled by {@link #initProgress()} and refreshed by
     * {@link #updateProgress()}. A {@link ConcurrentHashMap}, because REST threads read it while
     * the algorithm thread writes it; like any such map it rejects {@code null} values.
     */
    protected final Map<String, Object> attributes = new ConcurrentHashMap<>();
    /** Notified with {@link #attributes} after every progress update; see {@link #observable()}. */
    protected final Observable<Map<String, Object>> observable = new DefaultObservable<>("Observable");
    /**
     * Crossover applied to the parents of every new task. Replaceable during the run through
     * {@link #setVariation}; read it inside {@code synchronized (population)}. {@code null} only
     * in subclasses whose {@link #createNewTask()} does not use it.
     */
    protected volatile CrossoverOperator<S> crossover;
    protected Comparator<S> dominanceComparator;
    protected List<S> population;
    /**
     * Results processed so far. Written only by the algorithm thread, which makes the
     * non-atomic {@code evaluations++} of {@link #processComputedTask} safe; volatile so that
     * REST threads read it up to date. Subclasses must keep the single writer.
     */
    protected volatile int evaluations = 0;
    protected long initTime;
    /**
     * The identifier of the next task ({@link #createTaskIdentifier()}): a random value below
     * 2<sup>40</sup> at first, drawn from {@link ThreadLocalRandom}, so that it draws nothing from
     * {@code JMetalRandom} and a seeded run draws the random numbers it drew before.
     */
    protected final AtomicLong idCounter = new AtomicLong(ThreadLocalRandom.current().nextLong(1L << 40));
    protected Archive<S> archive;
    /** Mirrors the current population variables for O(1) duplicate detection. */
    protected final Set<List<?>> populationSignatures = Collections.synchronizedSet(new HashSet<>());
    protected File tracesFolder;
    /** Number of "generations" (populationSize evaluations each) between trace snapshots. 1 = every gen. */
    protected int traceCadence = 1;
    /**
     * Set when the algorithm thread finds {@link #termination} met, and when {@link #run()}
     * returns or throws. From then on {@link #stoppingConditionIsNotMet()} is {@code false}
     * whatever {@link #termination} says, so a later {@link #setTermination} cannot reopen the
     * run and a failed run stops handing out tasks nobody would collect. {@link #runEnded()}
     * returns it, so the master also takes nothing more from the workers
     * ({@link #needsNoMoreResults()}).
     */
    private volatile boolean runFinished;
    /**
     * The optimum the problem declares ({@link KnownOptimum}), or {@code null} if it declares
     * none: a result that reaches it ends the run.
     */
    private final Optimum optimum;
    /**
     * Set by {@link #waitForComputedTask()} on the algorithm thread when a result reaches
     * {@link #optimum}; from then on {@link #stoppingConditionIsNotMet()} is {@code false}, so the
     * loop ends once that result has been processed. Volatile, since REST threads read it.
     */
    private volatile boolean optimumReached;
    /**
     * Set once {@link #attributes} holds what the termination reads: at the end of
     * {@link #initProgress()}, or at the algorithm thread's first successful check of the
     * stopping condition (for subclasses whose {@code initProgress()} does not call this one).
     * See {@link #isReady()}.
     */
    private volatile boolean ready;
    /**
     * Evaluation count of the last trace snapshot written, so that the final snapshot of
     * {@link #run()} does not write the same files twice. Algorithm thread only.
     */
    private int lastTracedEvaluations = -1;
    /**
     * Taken by {@link #setTermination} and by the algorithm thread's check of {@link #termination},
     * so that the loop never ends on a criterion that is being replaced.
     */
    private final Object terminationLock = new Object();
    /** The thread running {@link #run()}, whose checks of the stopping condition end the loop. */
    private volatile Thread algorithmThread;

    /** The lineage log (see {@link #setLineage}), or {@code null} for none. */
    private volatile Lineage lineage;

    /** The stagnation criterion (see {@link #setStagnation}), or {@code null} for none. */
    private volatile HypervolumeStagnation stagnation;

    /** Copies of the solutions given with {@link #setInitialSolutions}, or {@code null} for none. */
    private volatile List<S> givenSolutions;

    /**
     * The solutions that {@link #createStartingSolution()} breeds from in a run started from given
     * solutions, or {@code null} in other runs. Read and replaced under the population lock.
     */
    private StartingParents<S> startingParents;

    /**
     * Solutions to breed from while the algorithm cannot mate yet, with the keys of their
     * variables ({@link #solutionKey}), which its children must not repeat.
     */
    private record StartingParents<T>(List<T> solutions, Set<List<?>> keys) {
    }

    /** A child of the starting parents, with what the lineage log notes of it. */
    private record Bred<T>(T child, T parent1, T parent2, T crossed) {
    }

    /**
     * Sets how often traces are written: every {@code populationSize * cadence} evaluations,
     * clamped to a cadence of at least 1. The final state of the run is traced in any case (see
     * {@link #saveTrace()}).
     */
    public void setTraceCadence(int cadence) {
        this.traceCadence = Math.max(1, cadence);
    }

    /**
     * Notes in {@code lineage} every solution this class creates, with its parents and what the
     * crossover and the mutation did to it, and what each result does to the population (see
     * {@link Lineage}): the solutions of NSGA-II and SMS-EMOA. Off unless set. Call it before
     * {@link #run()}; the caller closes the log once the run has ended. PAES and MOEA/D, which
     * create their own solutions, refuse a log.
     *
     * @param lineage the log, or {@code null} for none
     * @throws UnsupportedOperationException if the algorithm creates its own solutions (PAES,
     *                                       MOEA/D) and {@code lineage} is not {@code null}
     */
    public void setLineage(Lineage lineage) {
        this.lineage = lineage;
    }

    /**
     * Ends the run once the hypervolume of the front of its results stagnates, besides the
     * stopping criterion: every result the algorithm processes is recorded in {@code stagnation}
     * after it has been processed, and the run ends, as when the termination is met, once
     * {@link HypervolumeStagnation#isStagnant()}. Off unless set. Call it before {@link #run()};
     * {@link HypervolumeStagnation#reconfigure} changes its settings during the run.
     *
     * @param stagnation the criterion, with an empty front, or {@code null} for none
     * @throws IllegalArgumentException if the box of {@code stagnation} has another number of
     *                                  objectives than the problem; nothing changes then
     */
    public void setStagnation(HypervolumeStagnation stagnation) {
        if (stagnation != null && stagnation.box().numberOfObjectives() != problem.numberOfObjectives()) {
            throw new IllegalArgumentException("the box of the stagnation criterion has "
                    + stagnation.box().numberOfObjectives() + " objectives, but the problem has "
                    + problem.numberOfObjectives());
        }
        this.stagnation = stagnation;
        if (stagnation != null) {
            Log.info("The run ends after " + stagnation.describe());
        }
    }

    /**
     * The stagnation criterion of the run.
     *
     * @return the criterion of {@link #setStagnation}, or {@code null} for none
     */
    public HypervolumeStagnation getStagnation() {
        return stagnation;
    }

    /**
     * Starts the run from these solutions instead of random ones or those of the warm-start file
     * ({@link WarmStart#FILE}, which is then ignored): {@link #createInitialSolutions(int)} returns
     * copies of all of them, however many it is asked for, and every one is evaluated, whatever
     * objectives it holds. Until the algorithm can mate, tasks hold children of them instead of
     * random solutions ({@link #createStartingSolution()}), so that every solution the run
     * evaluates descends from them, and keeps their values in the segments that the variation
     * leaves frozen ({@link es.unex.jdisrest.config.Variation#createCrossover(Set)}). NSGA-II,
     * SMS-EMOA and MOEA/D start from all of them; PAES starts from the first and breeds from all
     * of them. Off unless set. Call it before {@link #run()}.
     *
     * <p>Each solution must have the layout of the solutions of the problem (the encoding and the
     * size of each segment, and the length of each binary variable: {@link SolutionVariables#layoutOf})
     * and their numbers of objectives and constraints; the layout of the problem's solutions is
     * read from one it creates, which draws the random numbers of its initial values. Their values
     * are not checked against the bounds of the problem: they are evaluated as they are.
     *
     * @param solutions at least one solution of the problem, which this method copies, so that a
     *                  later change to them does not reach the run; or {@code null} to start as
     *                  usual
     * @throws IllegalArgumentException if {@code solutions} is empty, or one of them is
     *                                  {@code null} or does not fit the solutions of the problem;
     *                                  nothing changes then
     */
    @SuppressWarnings("unchecked")
    public void setInitialSolutions(List<? extends S> solutions) {
        if (solutions == null) {
            synchronized (population) {
                givenSolutions = null;
                startingParents = null;
            }
            return;
        }
        if (solutions.isEmpty()) {
            throw new IllegalArgumentException("no initial solution: give at least one, or null to start as usual");
        }
        for (int i = 0; i < solutions.size(); i++) {
            if (solutions.get(i) == null) {
                throw new IllegalArgumentException("initial solution " + i + " is null");
            }
        }
        VectorLayout layout = SolutionVariables.layoutOf(problem.createSolution());
        List<S> copies = new ArrayList<>(solutions.size());
        for (int i = 0; i < solutions.size(); i++) {
            S solution = solutions.get(i);
            VectorLayout its;
            try {
                its = SolutionVariables.layoutOf(solution);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("initial solution " + i + " cannot be sent to the workers: "
                        + e.getMessage(), e);
            }
            if (!its.equals(layout)) {
                throw new IllegalArgumentException("initial solution " + i + " does not fit " + problem.name()
                        + ": its variables are " + describe(its) + ", where those of the problem are "
                        + describe(layout));
            }
            requireFit(i, "objectives", solution.objectives().length, problem.numberOfObjectives());
            requireFit(i, "constraints", solution.constraints().length, problem.numberOfConstraints());
            copies.add((S) solution.copy());
        }
        List<S> given = List.copyOf(copies);
        synchronized (population) {
            givenSolutions = given;
            startingParents = startingParents(given);
        }
    }

    /** Throws unless initial solution {@code index} has as many of {@code what} as the problem's. */
    private void requireFit(int index, String what, int count, int expected) {
        if (count != expected) {
            throw new IllegalArgumentException("initial solution " + index + " does not fit " + problem.name()
                    + ": its number of " + what + " is " + count + ", not " + expected);
        }
    }

    /**
     * A layout for a message: the encoding and the width of each segment, with the bits of each
     * binary variable, for instance {@code a composite of int (3), double (2), binary (8, bits [5, 3])}.
     */
    private static String describe(VectorLayout layout) {
        return layout.segments().stream()
                .map(segment -> segment.encoding().wireName() + " (" + segment.width()
                        + (segment.bitsPerVariable().isEmpty() ? "" : ", bits " + segment.bitsPerVariable()) + ")")
                .collect(Collectors.joining(", ", layout.composite() ? "a composite of " : "", ""));
    }

    /** Starting parents of these solutions, which they keep, with their keys. */
    private StartingParents<S> startingParents(List<S> solutions) {
        Set<List<?>> keys = new HashSet<>();
        solutions.forEach(solution -> keys.add(solutionKey(solution)));
        return new StartingParents<>(List.copyOf(solutions), keys);
    }

    public SteadyStateEvolutionaryAlgorithm(String host, int port, Problem<S> problem, int populationSize,
            CrossoverOperator<S> crossover, MutationOperator<S> mutation,
            SelectionOperator<List<S>, List<S>> selection, Comparator<S> dominanceComparator,
            Termination termination, String tracesFolder) {

        // Read before super(...), which starts the REST server: a problem that declares a wrong
        // optimum must not leave a half-built master with a live server.
        this.optimum = Optimum.of(problem);
        super(host, port, problem);  // boots Spring Boot here
        this.problem = problem;
        this.populationSize = populationSize;
        this.selection = selection;
        initState(crossover, mutation, dominanceComparator, termination);

        if (tracesFolder != null) this.tracesFolder = new File(tracesFolder);
    }

    /**
     * Creates an algorithm without a REST server and without a traces folder, for the tests of
     * this package (see {@link SteadyStateMaster#SteadyStateMaster(Problem)}).
     */
    SteadyStateEvolutionaryAlgorithm(Problem<S> problem, int populationSize,
            CrossoverOperator<S> crossover, MutationOperator<S> mutation,
            SelectionOperator<List<S>, List<S>> selection, Comparator<S> dominanceComparator,
            Termination termination) {

        this.optimum = Optimum.of(problem);
        super(problem);
        this.problem = problem;
        this.populationSize = populationSize;
        this.selection = selection;
        initState(crossover, mutation, dominanceComparator, termination);
    }

    /**
     * Sets up the state both constructors share; the final fields are assigned by each
     * constructor, as Java requires.
     */
    private void initState(CrossoverOperator<S> crossover, MutationOperator<S> mutation,
            Comparator<S> dominanceComparator, Termination termination) {
        this.crossover = crossover;
        this.mutation = mutation;
        this.termination = termination;
        this.dominanceComparator = dominanceComparator;
        // All accesses to `population` are wrapped in synchronized(population), so the
        // synchronizedList wrapper would only add a redundant second layer of locking.
        this.population = new ArrayList<>();
        archive = new BestSolutionsArchive<>(new NonDominatedSolutionListArchive<>(), populationSize);
        if (optimum != null) {
            Log.info("The run ends when a solution reaches the optimum of " + problem.name() + ": " + optimum);
        }
    }

    // ── waitForWorkers() and acceptConnection() REMOVED ──────────────────────
    // Spring Boot (started in SteadyStateMaster) accepts HTTP connections from workers.
    // No ServerSocket, no per-worker threads, no ssWorkerTalker.

    /**
     * Allocates the identifier of a new task. Thread-safe.
     *
     * <p>Identifiers are opaque: unique within the run and increasing, but the first one is a
     * random value below 2<sup>40</sup>, not 0, so that two runs seldom share identifiers. A late
     * result of a task of an earlier run, posted by a worker that outlived its master to a new
     * master on the same host and port, then names no task of this run and gets {@code 404},
     * instead of being recorded in another solution. They stay below 2<sup>53</sup>, so clients
     * that decode JSON numbers as doubles (MATLAB's {@code jsondecode}, JavaScript) read them
     * exactly.
     *
     * @return the identifier
     */
    public long createTaskIdentifier() {
        return idCounter.getAndIncrement();
    }

    /**
     * Canonical key for a solution used as the HashSet element.
     *
     * <p>The key is a defensive copy of the flat decision vector produced by
     * {@link SolutionVariables#flatten}: for {@code CompositeSolution} the component
     * variables are concatenated, and a binary variable contributes one {@code 0} or {@code 1}
     * per bit of its length. {@code variables()} itself would compare correctly (jMetal
     * solutions are equal when their variables are), but it is the live list of the solution
     * (for a {@code CompositeSolution}, a list of its live component solutions; for a
     * {@code BinarySolution}, its live {@code BinarySet}s, which a mutation flips in place), so a
     * later change of the solution would silently change a key already stored in the set.
     *
     * <p>Equality is exact, element by element. With integer and binary encodings this catches
     * every duplicate. With real encodings two independently generated vectors are
     * practically never bit-identical, so the filter only catches exact clones —
     * offspring on which neither crossover nor mutation acted — which is what real-coded
     * evolution actually produces as duplicates.
     */
    protected List<Number> solutionKey(S sol) {
        return SolutionVariables.flatten(sol);
    }

    /** Rebuilds populationSignatures to match the current population. Call inside synchronized(population). */
    protected void rebuildPopulationSignatures() {
        populationSignatures.clear();
        population.forEach(s -> populationSignatures.add(solutionKey(s)));
    }

    /**
     * Fills {@link #attributes} for the first time and notifies the observers. From then on the
     * termination can be evaluated, so the master reports itself ready ({@link #isReady()}).
     * An override should call this method; one that does not still makes the master ready at the
     * algorithm thread's first check of the stopping condition.
     */
    @Override
    public void initProgress() {
        attributes.put("EVALUATIONS", evaluations);
        attributes.put("POPULATION", population);
        attributes.put("COMPUTING_TIME", System.currentTimeMillis() - initTime);
        ready = true;
        observable.setChanged();
        observable.notifyObservers(attributes);
    }

    /**
     * Refreshes {@link #attributes} after a processed result, notifies the observers and writes
     * the trace snapshot when one is due ({@link #saveTrace()}).
     */
    @Override
    public void updateProgress() {
        attributes.put("EVALUATIONS", evaluations);
        attributes.put("POPULATION", population);
        attributes.put("COMPUTING_TIME", System.currentTimeMillis() - initTime);
        observable.setChanged();
        observable.notifyObservers(attributes);
        saveTrace();
    }

    // ── Initial population ────────────────────────────────────────────────────

    /**
     * Creates one task per solution of {@link #createInitialSolutions(int)
     * createInitialSolutions(populationSize)}, in order, and notes each solution in the lineage
     * log, if there is one ({@link #setLineage}). In a run started from given solutions
     * ({@link #setInitialSolutions}), {@link #createStartingSolution()} then breeds from copies of
     * these solutions, which the lineage log knows by their tasks.
     */
    @Override
    @SuppressWarnings("unchecked")
    public List<ParallelTask<S>> createInitialTasks() {
        List<ParallelTask<S>> initialTaskList = new ArrayList<>();
        Lineage log = lineage;
        List<S> initial = createInitialSolutions(populationSize);
        for (S solution : initial) {
            long task = createTaskIdentifier();
            if (log != null) {
                log.initial(task, evaluations, solution);
            }
            initialTaskList.add(ParallelTask.create(task, solution));
        }
        if (givenSolutions != null && !initial.isEmpty()) {
            // Copies taken before any worker has the tasks, so that no result is written into them.
            List<S> copies = initial.stream().map(solution -> (S) solution.copy()).toList();
            synchronized (population) {
                startingParents = startingParents(copies);
            }
        }

        return initialTaskList;
    }

    /**
     * Creates {@code count} unevaluated solutions for the initial tasks.
     *
     * <p>In a run started from given solutions ({@link #setInitialSolutions}) they are copies of
     * all of them, however many {@code count} asks for, and {@link WarmStart#FILE} is not read: a
     * warning says so when it exists. Otherwise, when {@link WarmStart#FILE} exists and the
     * problem implements {@link WarmStartCapable},
     * the solutions are those of {@link WarmStartCapable#createInitialPopulationFromFile(int)},
     * which receives {@code count}, and the file is copied into the traces folder when one is set
     * (see {@link WarmStart#load}). Otherwise they are {@code count} results of
     * {@link Problem#createSolution()}. A warm-start problem may return another number of
     * solutions than requested: the list is used as it is and a warning is logged.
     *
     * <p>This is the extension point for algorithms that do not start from
     * {@link #populationSize} solutions: a subclass whose {@link #createInitialTasks()} calls
     * {@code createInitialSolutions(1)} and keeps the first solution, as PAES does, starts a
     * single-solution strategy with the same support for given solutions and the warm start, and
     * MOEA/D calls {@code createInitialSolutions(populationSize)} to map solution {@code i} to
     * subproblem {@code i}. A subclass that overrides {@code createInitialTasks()}
     * <em>without</em> calling this method bypasses it: its run ignores the given solutions, has no
     * warm start and copies no file.
     *
     * @param count number of solutions requested
     * @return the solutions, not yet evaluated
     */
    @SuppressWarnings("unchecked")
    protected List<S> createInitialSolutions(int count) {
        List<S> given = givenSolutions;
        if (given != null) {
            if (Files.exists(WarmStart.FILE)) {
                Log.warn(WarmStart.FILE + " found but ignored — the run starts from the solutions given to it");
            }
            Log.info("The run starts from the solutions given to it: " + given.size()
                    + (given.size() == count ? "" : " (the algorithm asks for " + count + ")"));
            return given.stream().map(solution -> (S) solution.copy()).collect(Collectors.toCollection(ArrayList::new));
        }
        List<S> loaded = WarmStart.load(problem, count, WarmStart.FILE,
                tracesFolder == null ? null : tracesFolder.toPath());
        if (loaded != null) {
            return loaded;
        }
        List<S> initialPopulation = new ArrayList<>();
        IntStream.range(0, count).forEach(i -> initialPopulation.add(problem.createSolution()));
        return initialPopulation;
    }

    // ── Steady-state step ─────────────────────────────────────────────────────

    /**
     * Counts the result, adds a copy of it to the external {@link #archive} and, unless the
     * population already holds a solution with the same variables, inserts it: appended while the
     * population is not full, otherwise through ranking and crowding over the population plus the
     * new solution with {@link #dominanceComparator}, which drops one member.
     */
    @Override
    @SuppressWarnings("unchecked")
    public void processComputedTask(ParallelTask<S> task) {
        evaluations++;
        S sol = (S) task.getContents().copy();
        archive.add((S) sol.copy());  // never share an instance with the population (see the class doc)

        synchronized (population) {
            if (!solutionInThePopulation(sol)) {
                if (population.size() < populationSize) {
                    population.add(sol);
                    populationSignatures.add(solutionKey(sol));
                } else {
                    List<S> offspringPopulation = new ArrayList<>(population);
                    offspringPopulation.add(sol);
                    List<S> newPopulation = new RankingAndCrowdingSelection<>(populationSize, dominanceComparator)
                        .execute(offspringPopulation);
                    population.clear();
                    population.addAll(newPopulation);
                    rebuildPopulationSignatures();
                }
            }
        }
    }

    /**
     * Processes a result ({@link #processComputedTask}); with a lineage log ({@link #setLineage}),
     * notes whether it entered the population and which members left it; and with a stagnation
     * criterion ({@link #setStagnation}), records it there. Runs on the algorithm thread, as
     * {@code processComputedTask} does.
     */
    @Override
    public void processResult(ParallelTask<S> task) {
        Lineage log = lineage;
        Set<Long> before = log == null ? null : populationIdentifiers();
        processComputedTask(task);
        if (log != null) {
            log.result(task.getIdentifier(), evaluations, task.getContents().objectives(), before,
                    populationIdentifiers());
        }
        HypervolumeStagnation criterion = stagnation;
        if (criterion != null && !criterion.isStagnant()) {
            criterion.record(task.getContents());
            if (criterion.isStagnant()) {
                Log.info("Result " + evaluations + ": the hypervolume of the front, " + criterion.hypervolume()
                        + ", has not grown by more than " + criterion.minImprovement() + " in "
                        + criterion.evaluations() + " evaluations — the run ends");
            }
        }
    }

    /** The tasks of the members of the population in the lineage log. */
    private Set<Long> populationIdentifiers() {
        synchronized (population) {
            return Lineage.identifiers(population);
        }
    }

    private static final int MAX_DUPLICATE_RETRIES = 1000;

    /**
     * Creates two offspring and returns a task for one of them, queueing the other as a spare in
     * {@link #pendingTaskQueue}. Runs on a REST thread, under the population lock.
     *
     * <p>The two parents returned by {@link #selection} are mated with {@link #crossover}; copies of
     * the first two children are mutated, so the operators never touch population members. A
     * crossover that returns a single child mates a second pair of parents, selected
     * independently, for the second offspring (see {@link #secondChild}); one that returns none
     * fails with an {@link IllegalStateException}. When either offspring duplicates a
     * population member the pair is created again, up to 1000 attempts;
     * if the last attempt still produced a duplicate, a warning is logged and it is used anyway.
     * While the population holds two members or fewer the task holds a solution of
     * {@link #createStartingSolution()} instead: a random one or, in a run started from given
     * solutions, a child of them. With a lineage log ({@link #setLineage}) both offspring, or that
     * solution, are noted in it, each with the parents it was bred from; the log does not change
     * the random stream.
     */
    @Override
    @SuppressWarnings("unchecked")
    public ParallelTask<S> createNewTask() {
        synchronized (population) {
            Lineage log = lineage;
            if (population.size() > 2) {
                S sol0, sol1, crossed0, crossed1;
                List<S> parents0, parents1;
                boolean duplicate;
                int attempts = 0;
                do {
                    List<S> parents = selection.execute(population);
                    List<S> offspring = crossover.execute(parents);
                    List<List<S>> mates = new ArrayList<>(1);  // the parents of a second mating, if any
                    crossed0 = child(offspring, 0);
                    crossed1 = secondChild(offspring, () -> {
                        mates.add(selection.execute(population));
                        return crossover.execute(mates.getFirst());
                    });
                    parents0 = parents;
                    parents1 = mates.isEmpty() ? parents : mates.getFirst();
                    sol0 = (S) crossed0.copy();
                    sol1 = (S) crossed1.copy();
                    mutation.execute(sol0);
                    mutation.execute(sol1);
                    duplicate = solutionInThePopulation(sol0) || solutionInThePopulation(sol1);
                } while (duplicate && ++attempts < MAX_DUPLICATE_RETRIES);
                if (duplicate) {
                    Log.warn("Could not generate non-duplicate solution after "
                            + MAX_DUPLICATE_RETRIES + " retries, using last generated solution");
                }

                boolean queueSecond = JMetalRandom.getInstance().nextInt(0, 1) == 0;
                long queued = createTaskIdentifier();
                long handed = createTaskIdentifier();
                if (log != null) {
                    log.created(queueSecond ? handed : queued, Lineage.Kind.OFFSPRING, evaluations, sol0,
                            member(parents0, 0), member(parents0, 1), crossed0);
                    log.created(queueSecond ? queued : handed, Lineage.Kind.OFFSPRING, evaluations, sol1,
                            member(parents1, 0), member(parents1, 1), crossed1);
                }
                pendingTaskQueue.add(ParallelTask.create(queued, queueSecond ? sol1 : sol0));
                return ParallelTask.create(handed, queueSecond ? sol0 : sol1);
            } else {
                long task = createTaskIdentifier();
                StartingParents<S> parents = startingParents;
                if (parents == null) {
                    S solution = problem.createSolution();
                    if (log != null) {
                        log.created(task, Lineage.Kind.RANDOM, evaluations, solution, null, null, null);
                    }
                    return ParallelTask.create(task, solution);
                }
                Bred<S> bred = breed(parents);
                if (log != null) {
                    log.created(task, Lineage.Kind.OFFSPRING, evaluations, bred.child(), bred.parent1(),
                            bred.parent2(), bred.crossed());
                }
                return ParallelTask.create(task, bred.child());
            }
        }
    }

    /**
     * Creates the solution of a task while the algorithm cannot mate yet, because too few results
     * have come back: a random solution or, in a run started from given solutions
     * ({@link #setInitialSolutions}), a child of two of them picked at random, crossed with
     * {@link #crossover} and mutated with {@link #mutation} (a mutated copy of one, for an algorithm
     * without a crossover, such as PAES). A child that repeats one of them or a member of the
     * population is bred again, up to 1000 attempts; if the last one still repeats, a warning is
     * logged and it is used anyway. Call it under the population lock, which guards the
     * operators. MOEA/D and PAES, which create their tasks themselves, call it too.
     *
     * @return a new solution, not yet evaluated
     */
    protected S createStartingSolution() {
        StartingParents<S> parents = startingParents;
        return parents == null ? problem.createSolution() : breed(parents).child();
    }

    /** A child of the starting parents (see {@link #createStartingSolution()}). */
    @SuppressWarnings("unchecked")
    private Bred<S> breed(StartingParents<S> parents) {
        JMetalRandom random = JMetalRandom.getInstance();
        List<S> solutions = parents.solutions();
        CrossoverOperator<S> crossing = crossover;
        S parent1, parent2, crossed, child;
        boolean duplicate;
        int attempts = 0;
        do {
            parent1 = solutions.get(random.nextInt(0, solutions.size() - 1));
            parent2 = crossing == null ? null : solutions.get(random.nextInt(0, solutions.size() - 1));
            crossed = crossing == null ? parent1 : child(crossing.execute(List.of(parent1, parent2)), 0);
            child = (S) crossed.copy();
            mutation.execute(child);
            duplicate = parents.keys().contains(solutionKey(child)) || solutionInThePopulation(child);
        } while (duplicate && ++attempts < MAX_DUPLICATE_RETRIES);
        if (duplicate) {
            Log.warn("Could not breed a non-duplicate child of the given solutions after " + MAX_DUPLICATE_RETRIES
                    + " retries, using the last one");
        }
        return new Bred<>(child, parent1, parent2, crossing == null ? null : crossed);
    }

    /** Member {@code index} of a list, or {@code null} if it has fewer. */
    private static <T> T member(List<T> list, int index) {
        return list != null && index < list.size() ? list.get(index) : null;
    }

    protected boolean solutionInThePopulation(S sol0) {
        return populationSignatures.contains(solutionKey(sol0));
    }

    /**
     * Child {@code index} of a crossover's offspring, or its last child when there are fewer.
     * (jMetal's {@code DifferentialEvolutionCrossover} is not a one-child crossover usable here:
     * it needs three parents and a current solution, which this class never supplies.) The caller
     * copies the child before mutating it.
     *
     * @param offspring what the crossover returned
     * @param index     the child wanted, from 0
     * @param <T>       the solution type
     * @return the child, not copied
     * @throws IllegalStateException if the crossover returned no child at all
     */
    protected static <T> T child(List<T> offspring, int index) {
        if (offspring == null || offspring.isEmpty()) {
            throw new IllegalStateException("the crossover returned no offspring — it must return at least one child");
        }
        return offspring.get(Math.min(index, offspring.size() - 1));
    }

    /**
     * The second offspring of a task: the second child of a crossover's offspring or, when the
     * crossover returned a single child, the child of a second mating of independently selected
     * parents. Giving the single child to both offspring would make them copies that only the
     * mutation may tell apart, and the duplicate filter compares each with the population, not
     * with its sibling, so with a mutation probability of 1/n about one task pair in eight would
     * evaluate the same vector twice. A crossover with two or more children is not called again,
     * so its random stream is unchanged. The caller copies the child before mutating it.
     *
     * @param offspring what the crossover returned
     * @param mateAgain selects new parents and mates them, for a crossover with a single child
     * @param <T>       the solution type
     * @return the child, not copied
     * @throws IllegalStateException if a crossover returned no child at all
     */
    protected static <T> T secondChild(List<T> offspring, Supplier<List<T>> mateAgain) {
        child(offspring, 0);  // fails for no child at all
        return offspring.size() > 1 ? offspring.get(1) : child(mateAgain.get(), 0);
    }

    // ── Changes during the run ────────────────────────────────────────────────

    /**
     * Number of results processed so far: the count the trace files are named after, and the
     * value the termination sees as {@code EVALUATIONS} after each {@link #updateProgress()}.
     * Safe to call from any thread.
     *
     * @return the evaluations processed so far
     */
    public int getEvaluations() {
        return evaluations;
    }

    /**
     * Replaces the variation operators while the run goes on.
     *
     * <p>May be called from any thread. The assignment happens inside
     * {@code synchronized (population)}, the lock under which {@link #createNewTask()} reads the
     * operators, so every task is created with either the old pair or the new one, never with a
     * mix. Tasks created before the call keep their solutions, including the spare child already
     * waiting in {@link #pendingTaskQueue}.
     *
     * <p>The operators must fit the running algorithm's {@code createNewTask()}. This class mates
     * the two parents returned by the selection and keeps the first two children (a single child
     * makes it mate a second pair), so a crossover that needs another number of parents or yields no
     * child makes every later task creation fail. Nothing beyond {@code null} is checked here,
     * because subclasses may use the operators differently.
     *
     * @param crossover the new crossover, or {@code null} only in subclasses whose
     *                  {@code createNewTask()} does not use one
     * @param mutation  the new mutation
     * @throws NullPointerException if {@code mutation} is {@code null}
     */
    public void setVariation(CrossoverOperator<S> crossover, MutationOperator<S> mutation) {
        Objects.requireNonNull(mutation, "mutation must not be null");
        synchronized (population) {
            this.crossover = crossover;
            this.mutation = mutation;
        }
    }

    /**
     * Replaces the stopping criterion while the run goes on.
     *
     * <p>May be called from any thread. The new criterion applies from the next check on: after
     * the next result on the algorithm thread, before the next task creation on a REST thread.
     * Once the algorithm thread has found the old criterion met, or {@link #run()} has finished,
     * a new criterion cannot reopen the run: nothing changes and the call returns {@code false}.
     * The two cannot cross, so a criterion installed with {@code true} is the one the loop checks
     * next. A stop ({@link #requestStop()}) is not covered: callers check
     * {@link #isStopRequested()} themselves.
     *
     * <p>A criterion that is already met stops task creation at once, but the loop only notices
     * it when the next result arrives; if no task is under evaluation at that moment, the run
     * waits until {@link #requestStop()} is called. Callers that change an evaluation budget
     * should therefore only accept one above {@link #getEvaluations()}, and request a stop if the
     * run reaches it while they install it.
     *
     * <p>Only the algorithm sees the change. The evaluation budget used for the progress estimate
     * of the status report is set separately, through
     * {@link es.unex.jdisrest.distributed.rest.MasterFacade#setMaxEvaluations(int)}.
     *
     * @param termination the new stopping criterion
     * @return {@code true} if the criterion was installed, {@code false} if the run had already
     *         ended
     * @throws NullPointerException if {@code termination} is {@code null}
     */
    public boolean setTermination(Termination termination) {
        Objects.requireNonNull(termination, "termination must not be null");
        synchronized (terminationLock) {
            if (runFinished) {
                return false;
            }
            this.termination = termination;
            return true;
        }
    }

    // ── Main loop ─────────────────────────────────────────────────────────────

    /**
     * Waits for the next result ({@link SteadyStateMaster#waitForComputedTask()}) and notes
     * whether it reaches the optimum the problem declares ({@link KnownOptimum}): the run then
     * ends once the result has been processed, as when {@link #termination} is met. Every result
     * passes through here before {@link #processComputedTask}, so an override must call this
     * method to keep the check.
     */
    @Override
    public ParallelTask<S> waitForComputedTask() {
        ParallelTask<S> task = super.waitForComputedTask();
        if (task != null && optimum != null && !optimumReached && optimum.isReachedBy(task.getContents())) {
            optimumReached = true;
            Log.info("Result " + (evaluations + 1) + " reaches the optimum of " + problem.name() + " with "
                    + Arrays.toString(task.getContents().objectives()) + ": the run ends once it is processed");
        }
        return task;
    }

    /**
     * Whether the run must go on: {@link #run()} has not finished, no stop has been requested
     * ({@link #requestStop()}), no result has reached the optimum the problem declares
     * ({@link KnownOptimum}), the stagnation criterion, if any, is not met
     * ({@link #setStagnation}) and {@link #termination} is not met.
     *
     * <p>Called by the algorithm thread after every result, and by REST threads before they
     * create a task and whenever they ask {@link #isFinished()}. The first two checks
     * short-circuit the termination, so once the run has finished or a stop has been requested
     * the termination is no longer consulted. On the algorithm thread a met termination, a
     * reached optimum or a stagnation marks the run finished, under the lock
     * {@link #setTermination} takes, so that the last check of the loop and a new criterion
     * cannot cross. Subclasses that override this method should combine their condition with
     * {@code super.stoppingConditionIsNotMet()} to keep these guarantees.
     *
     * <p>Before the master is ready ({@link #isReady()}) a REST thread gets {@code true} without
     * consulting the termination: until {@link #initProgress()} has filled {@link #attributes},
     * jMetal's terminations throw on the missing keys (and during the constructor the termination
     * is not even assigned), and a run that has not started is not finished.
     */
    @Override
    public boolean stoppingConditionIsNotMet() {
        if (runFinished || isStopRequested()) {
            return false;
        }
        if (Thread.currentThread() != algorithmThread) {
            return !optimumReached && !stagnated() && (!ready || !termination.isMet(attributes));
        }
        synchronized (terminationLock) {
            if (optimumReached || stagnated() || termination.isMet(attributes)) {
                runFinished = true;
                return false;
            }
            ready = true;
            return true;
        }
    }

    /** Whether the stagnation criterion, if any, is met. */
    private boolean stagnated() {
        HypervolumeStagnation criterion = stagnation;
        return criterion != null && criterion.isStagnant();
    }

    /**
     * {@code true} once the run has filled {@link #attributes} ({@link #initProgress()}), so that
     * the termination can be evaluated, and from then on; also {@code true} once {@link #run()}
     * has finished, even if it failed before that point, so that the master can report itself
     * finished. {@code false} from the moment the REST server starts in the constructor until
     * then: the REST layer hands out no task and does not report the run finished in that window
     * (see {@link AbstractMaster#isReady()}). The initial tasks are queued just before
     * {@code initProgress()}, so workers get them as soon as the master is ready.
     *
     * @return whether the master can serve workers
     */
    @Override
    public boolean isReady() {
        return ready || runFinished;
    }

    /**
     * {@code true} once the algorithm has left its loop for good: its thread has found the
     * termination met, or {@link #run()} has returned or thrown, with or without a stop. No
     * result is processed after that, so the master needs no more results
     * ({@link #needsNoMoreResults()}), as after a stop: it hands out no task, refuses the
     * results still in flight ({@code 404}, not counted in the {@code evaluations} of
     * {@code GET /api/v1/status}), counts no failure report, and leaves the results still
     * queued out of those {@code evaluations}.
     */
    @Override
    boolean runEnded() {
        return runFinished;
    }

    /**
     * Checks that the problem's encoding can travel over the wire, records the start time and
     * runs the steady-state loop of {@link SteadyStateAlgorithm#run()}.
     *
     * <p>However the loop ends — termination met, optimum reached, stagnation, stop requested,
     * interrupted, or an exception — the run is marked finished on the way out, so
     * {@link #isFinished()} is {@code true} from then on and workers are told to stop instead of
     * being handed tasks nobody will collect.
     *
     * <p>When the loop ends normally (termination met, optimum reached, stagnation, stop requested
     * or interrupted), {@link #saveTrace()} is called once more and writes a final snapshot, unless
     * one was just written at the same evaluation count or no result was processed: the run's
     * last state is traced even when the budget is not a multiple of the trace period or a stop
     * ended the run early. A run that throws writes no final snapshot, and a final snapshot that
     * cannot be written is logged as an error without failing the run, whose result is complete.
     */
    @Override
    public void run() {
        try {
            algorithmThread = Thread.currentThread();
            // Fail before dispatching anything if the problem's encoding cannot travel
            // over the wire (see SolutionVariables): a clear exception here beats one
            // 500 per task later.
            SolutionVariables.wireEncoding(problem.createSolution());
            initTime = System.currentTimeMillis();
            super.run();
            runFinished = true;
            try {
                saveTrace();  // the final snapshot (see above)
            } catch (RuntimeException e) {
                Log.error("Could not write the final trace snapshot (" + e + ") — the result is not affected");
            }
        } finally {
            runFinished = true;
        }
    }

    // ── Observers ─────────────────────────────────────────────────────────────

    /**
     * The observable notified with {@link #attributes} by {@link #initProgress()} and after every
     * processed result by {@link #updateProgress()}, so that jMetal observers (an
     * {@code EvaluationObserver}, a chart, a custom progress log) can follow the run. Register
     * them before {@link #run()}.
     *
     * <p>Observers are called on the algorithm thread, which is the only thread that modifies the
     * population and the attributes, so they may read both (the {@code POPULATION} attribute is
     * the live population list); they must not modify either, and a slow observer slows down the
     * processing of results.
     *
     * @return the observable of this algorithm
     */
    @Override
    public Observable<Map<String, Object>> observable() {
        return observable;
    }

    // ── Result and traces ─────────────────────────────────────────────────────

    /**
     * Returns the feasible solutions of the external archive, at most {@link #populationSize} of
     * them (the archive returns a distance-based subset of that size). The list is empty when no
     * feasible solution was found, and also when no result was processed at all (for instance a
     * run stopped before its first result).
     *
     * @return the feasible non-dominated solutions found, possibly none
     */
    @Override
    public List<S> getResult() {
        List<S> feasible = archiveSolutions().stream()
            .filter(ConstraintHandling::isFeasible)
            .collect(Collectors.toList());
        if (feasible.isEmpty()) {
            return List.of();
        }
        return SolutionListUtils.distanceBasedSubsetSelection(
            feasible, Math.min(populationSize, feasible.size()));
    }

    /**
     * The members of the external archive, reduced to {@link #populationSize} by the archive
     * itself; empty for an empty archive, on which jMetal's {@code BestSolutionsArchive} would
     * throw.
     */
    private List<S> archiveSolutions() {
        return archive.size() == 0 ? List.of() : archive.solutions();
    }

    /**
     * Writes a trace snapshot every {@code populationSize * traceCadence} evaluations when a
     * traces folder is set: the archive to {@code aVAR_<n>.csv} / {@code aFUN_<n>.csv} and
     * {@link #populationTraceSnapshot()} to {@code VAR_<n>.csv} / {@code FUN_<n>.csv}, where
     * {@code n} is {@link #getEvaluations()}. Called by {@link #updateProgress()} on the
     * algorithm thread, and once more by {@link #run()} when the loop ends: that last call writes
     * the final snapshot whatever the count, unless the snapshot of that count already exists or
     * no result was processed. A snapshot is never written twice for the same count.
     *
     * <p>The archive files hold the distance-based subset of at most {@code populationSize}
     * members that the archive returns, not every non-dominated solution it keeps; like the
     * population files, they include infeasible solutions (feasibility filtering is reserved for
     * {@link #getResult()}).
     */
    public void saveTrace() {
        if (tracesFolder == null || evaluations == 0 || evaluations == lastTracedEvaluations) {
            return;
        }
        // In long: populationSize * traceCadence overflows int for large cadences.
        boolean due = evaluations % ((long) populationSize * traceCadence) == 0;
        if (due || runFinished) {
            if (!tracesFolder.exists() && !tracesFolder.mkdirs()) {
                Log.error("Error creating traces folder " + tracesFolder + " — skipping snapshot");
                return;
            }
            Log.info("Population trace saved after " + evaluations + " evaluations in " + tracesFolder + " folder");
            lastTracedEvaluations = evaluations;

            String prefix = tracesFolder + "/";
            List<S> archiveSnapshot = new ArrayList<>(archiveSolutions());
            List<S> populationSnapshot = populationTraceSnapshot();
            TraceWriter.write(archiveSnapshot,
                    prefix + "aVAR_" + evaluations + ".csv",
                    prefix + "aFUN_" + evaluations + ".csv", ",");
            TraceWriter.write(populationSnapshot,
                    prefix + "VAR_" + evaluations + ".csv",
                    prefix + "FUN_" + evaluations + ".csv", ",");
        }
    }

    /**
     * Returns the solutions written to the {@code VAR_<n>.csv} / {@code FUN_<n>.csv} traces: a
     * copy of the population, taken under the population lock. Subclasses whose population is
     * not the set worth tracing (for instance an algorithm whose result is an archive of its own)
     * override it.
     *
     * <p>Called by {@link #saveTrace()} on the algorithm thread while REST threads may be creating
     * tasks, so an override must copy its set under the lock that guards it.
     *
     * @return a new list, safe to write while the run goes on
     */
    protected List<S> populationTraceSnapshot() {
        synchronized (population) {
            return new ArrayList<>(population);
        }
    }
}

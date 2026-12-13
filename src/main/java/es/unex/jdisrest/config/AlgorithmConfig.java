package es.unex.jdisrest.config;

import es.unex.jdisrest.distributed.HypervolumeStagnation;
import es.unex.jdisrest.distributed.SteadyStateEvolutionaryAlgorithm;
import es.unex.jdisrest.distributed.algorithms.steadystate.HypervolumeSelection;
import es.unex.jdisrest.distributed.algorithms.steadystate.MOEAD;
import es.unex.jdisrest.distributed.algorithms.steadystate.MOEADWeights;
import es.unex.jdisrest.distributed.algorithms.steadystate.PAES;
import org.uma.jmetal.operator.crossover.CrossoverOperator;
import org.uma.jmetal.operator.mutation.MutationOperator;
import org.uma.jmetal.problem.Problem;
import org.uma.jmetal.problem.doubleproblem.DoubleProblem;
import org.uma.jmetal.solution.doublesolution.DoubleSolution;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * Settings of an NSGA-II, PAES, MOEA/D or SMS-EMOA run, read from a properties file. For a
 * real-coded problem ({@link DoubleProblem}, whose solutions are {@link DoubleSolution}s):
 *
 * <pre>
 * algorithm = nsgaii                # nsgaii, paes, moead or smsemoa
 * maxEvaluations = 25000
 * populationSize = 100              # all but PAES, which uses archiveSize (default 100 for all)
 * tracesFolder = traces             # optional: no traces when missing
 * lineage = false                   # NSGA-II and SMS-EMOA only: a lineage log (see Lineage)
 * stagnation.evaluations = 3000     # optional: the run also ends when the hypervolume of the
 * stagnation.idealPoint = 0, 0      # front of its results has not grown in so many evaluations,
 * stagnation.referencePoint = 1, 1  # measured in this box (see HypervolumeStagnation)
 * stagnation.minImprovement = 0     # the growth that an improvement exceeds
 *
 * crossover = sbx                   # all but PAES; see CrossoverType
 * crossover.probability = 0.9
 * crossover.distributionIndex = 20
 *
 * mutation = polynomial             # see MutationType
 * mutation.probability = 1/n        # k/n is k over the number of variables
 * mutation.distributionIndex = 20
 *
 * archiveSelectionProbability = 0.0 # PAES only (see PAES)
 * result = paes                     # PAES only: paes or external (see PAES.ResultSource)
 *
 * weights = spread                       # MOEA/D only: spread or lattice (see MOEADWeights)
 * neighborSize = 20                      # MOEA/D only (see MOEAD); at most populationSize
 * neighborhoodSelectionProbability = 0.9 # MOEA/D only
 * maximumNumberOfReplacedSolutions = 2   # MOEA/D only; at most neighborSize
 * aggregation = tchebycheff              # MOEA/D only: tchebycheff, wsum or pbi
 * normalizeObjectives = false            # MOEA/D only (see MOEADAggregation)
 *
 * idealPoint = 0, 0                 # SMS-EMOA only, required: one value per objective
 * referencePoint = 1, 1             # SMS-EMOA only, required (see HypervolumeSelection)
 * </pre>
 *
 * <p>The repository's {@code examples} folder holds a self-documenting file for each algorithm,
 * with the operators of real variables, and one for the operators of each other encoding:
 * {@code integer.properties}, {@code binary.properties} and {@code composite.properties}.
 *
 * <h2>Scope</h2>
 * <p>The algorithms are exactly {@code nsgaii}, {@code paes}, {@code moead} and {@code smsemoa},
 * one record each ({@link NSGAIIConfig}, {@link PAESConfig}, {@link MOEADConfig},
 * {@link SMSEMOAConfig}). The problem's solutions may be {@link DoubleSolution}s,
 * {@code IntegerSolution}s, {@code BinarySolution}s or {@code CompositeSolution}s of those,
 * which {@link SolutionLayout} describes as segments. The
 * operators of each segment come from the catalogues of its encoding: {@link CrossoverType} and
 * {@link MutationType} for real variables, {@link IntegerCrossoverType} and
 * {@link IntegerMutationType} for integer ones, {@link BinaryCrossoverType} and
 * {@link BinaryMutationType} for binary ones. A problem that is not composite uses the keys above,
 * whatever its encoding; the operator keys of a composite one take the name of each segment as
 * prefix, and the keys without a prefix are then unknown:
 *
 * <pre>
 * # an integer segment named ints
 * ints.crossover = blxAlpha
 * ints.crossover.alpha = 0.3
 * ints.mutation = random
 * # n is the size of the segment
 * ints.mutation.probability = 1/n
 *
 * # a binary segment named bits
 * bits.crossover = hux
 * # n counts its bits
 * bits.mutation.probability = 2/n
 * </pre>
 *
 * <p>The notes after the values of the first listing only explain them: in a file a comment takes
 * a line of its own, as in the second, since a {@link java.util.Properties} file reads a
 * {@code #} after a value as part of the value.
 *
 * <h2>Rules</h2>
 * <ul>
 *   <li>Only {@code algorithm} and {@code maxEvaluations} are required, and for SMS-EMOA
 *       {@code idealPoint} and {@code referencePoint}, numbers separated by commas whose box
 *       measures the hypervolume contributions; {@code stagnation.evaluations} requires
 *       {@code stagnation.idealPoint} and {@code stagnation.referencePoint}, and the other
 *       {@code stagnation.*} keys require it. The others default to the values above: in every
 *       segment, a crossover with probability 0.9 and a mutation with probability 1/n, SBX and
 *       polynomial mutation with distribution index 20 for real and integer variables,
 *       single-point crossover and bit-flip mutation for binary ones. With a population smaller
 *       than 20, the MOEA/D neighborhood defaults to the whole population, and the replaced
 *       solutions to at most the neighborhood size.</li>
 *   <li>Every probability can be written as {@code k/n}, for instance {@code 3/n}; the result must
 *       still lie in [0, 1]. In the probability of an operator, n is the size of its segment: its
 *       variables, or its bits for a binary segment, so 1/n is 1 in a segment of one variable. In
 *       the other probabilities, n is the sum of those sizes ({@link SolutionLayout}): for a
 *       real-coded problem, both are the number of variables of the problem.</li>
 *   <li>Names of algorithms and operators are case-insensitive, and spaces around values are
 *       ignored. Numbers are plain decimals ({@code 0.5}, {@code 1e-3}).</li>
 *   <li>A key that the chosen algorithm or operators do not use is an error, so that a misspelt
 *       key is never silently ignored. A key written twice is not detected: as in any
 *       {@link java.util.Properties} file, the last occurrence wins.</li>
 *   <li>Files are read as UTF-8; a leading byte order mark is ignored.</li>
 *   <li>In a properties file a backslash starts an escape sequence ({@code \t} is a tab), so a
 *       Windows path must be written with {@code /} or with doubled backslashes
 *       ({@code C:/runs/traces} or {@code C:\\runs\\traces}). A {@code tracesFolder} that can
 *       only come from single backslashes (one with a control character, or a drive letter not
 *       followed by a separator, such as {@code C:runs}) is rejected. A {@code key=value} override
 *       is taken literally.</li>
 * </ul>
 *
 * <h2>Validation</h2>
 * <p>Every value is checked before anything starts: ranges, the rules of each operator, the
 * operator constructors themselves (each operator is built once while parsing) and, with the
 * methods that take the problem, the MOEA/D lattice size and the number of values of the
 * SMS-EMOA points and of the stagnation points against the number of objectives. A
 * configuration that loads therefore builds its algorithm, and the error of one that does not
 * names the key. The overloads that take only the number of variables or the layout check
 * everything but those three: the MOEA/D and SMS-EMOA constructors check theirs again before
 * their servers start, and {@link SteadyStateEvolutionaryAlgorithm#setStagnation} the
 * stagnation points when it gets the criterion.
 *
 * <p>The methods that take a problem read its layout with {@link SolutionLayout#of}: a
 * {@link DoubleProblem} draws no random number, as in 1.2, while any other problem creates one
 * solution, which draws the random numbers of its initial values.
 *
 * <h2>API</h2>
 * <p>The public statics are the ones a launcher or a custom
 * {@link es.unex.jdisrest.distributed.rest.ConfigurationHandler} needs: {@link #load} for a file
 * and its command-line overrides, {@link #parseText} for the body of {@code POST /api/v1/config},
 * {@link #fixedDuringRun} to reject changes a running algorithm cannot take, and
 * {@link #writeCopy} to record the configuration in the traces folder. The helpers behind them
 * are package-private. The records are public so that a launcher can build the algorithm from
 * their values, with {@link Variation#createCrossover()} and {@link Variation#createMutation()};
 * their constructors check no value, only that each segment is given a mutation, so build them
 * through these methods.
 *
 * @author Francisco Luna (Universidad de Málaga)
 */
public sealed interface AlgorithmConfig {

    /**
     * Evaluations after which the algorithm stops.
     *
     * @return the budget, a positive integer
     */
    int maxEvaluations();

    /**
     * Folder for the periodic trace files.
     *
     * @return the folder as written in the file (relative paths are relative to the working
     *         directory), or {@code null} when the run writes no traces
     */
    String tracesFolder();

    /**
     * Whether the run keeps a lineage log in its traces folder ({@code lineage = true}): only
     * NSGA-II and SMS-EMOA can, whose offspring come from the crossover and the mutation of their
     * population (see {@link es.unex.jdisrest.distributed.Lineage}).
     *
     * @return {@code true} if it does; {@code false} by default
     */
    default boolean lineage() {
        return false;
    }

    /**
     * The stagnation criterion of the run, which also ends it once the hypervolume of the front of
     * its results stops growing ({@code stagnation.*} keys).
     *
     * @return the criterion, or {@code null} for none
     */
    StagnationConfig stagnation();

    /**
     * The operators of each segment of the solutions: the crossover (none for PAES) and the
     * mutation, which build the operators of the run.
     *
     * @return the operators
     */
    Variation variation();

    /**
     * The layout the configuration was read for, which decided its operator keys and the
     * {@code n} of its {@code k/n} probabilities.
     *
     * @return the layout of {@link #variation()}
     */
    default SolutionLayout layout() {
        return variation().layout();
    }

    /**
     * One-line summary for logs and answers, with every value the run uses.
     *
     * @return for instance {@code NSGA-II, 25000 evaluations, population 100, crossover sbx
     *         (probability 0.9, distributionIndex 20), ...}, or for a composite problem
     *         {@code ..., population 100, ints [crossover sbx (...), mutation polynomial (...)],
     *         bits [...], ...}
     */
    String describe();

    // ── Reading ───────────────────────────────────────────────────────────────

    /**
     * Reads a configuration file for a real-coded problem, checking everything that depends on it:
     * the number of variables ({@code k/n} probabilities, the n-point crossover) and the number of
     * objectives (the MOEA/D lattice size, the SMS-EMOA points). This is what a launcher should
     * call, so that a file it accepts is one the algorithm accepts. It creates no solution of the
     * problem.
     *
     * @param file      the properties file, read as UTF-8
     * @param overrides {@code key=value} entries that replace or add keys of the file, taken
     *                  literally (no escape sequences)
     * @param problem   the problem the run optimizes
     * @return the configuration
     * @throws InvalidConfigurationException if the file cannot be read, an override is not
     *                                       {@code key=value}, or a value is missing or wrong
     */
    static AlgorithmConfig load(Path file, List<String> overrides, DoubleProblem problem) {
        AlgorithmConfig config = load(file, overrides, problem.numberOfVariables());
        AlgorithmConfigParser.checkObjectives(config, problem.numberOfObjectives());
        return config;
    }

    /**
     * Reads a configuration file, checking everything that depends on the number of variables but
     * not what depends on the number of objectives (see
     * {@link #load(Path, List, DoubleProblem)}).
     *
     * @param file              the properties file, read as UTF-8
     * @param overrides         {@code key=value} entries that replace or add keys of the file,
     *                          taken literally (no escape sequences)
     * @param numberOfVariables number of variables of the problem, which {@code k/n} refers to
     * @return the configuration
     * @throws InvalidConfigurationException if the file cannot be read, an override is not
     *                                       {@code key=value}, or a value is missing or wrong
     * @throws IllegalArgumentException      if {@code numberOfVariables} is not positive
     */
    static AlgorithmConfig load(Path file, List<String> overrides, int numberOfVariables) {
        return AlgorithmConfigParser.parse(AlgorithmConfigParser.read(file, overrides), numberOfVariables);
    }

    /**
     * Reads a configuration file for a problem of any encoding, checking everything that depends
     * on it: the layout of its solutions ({@link SolutionLayout#of}), which decides the operator
     * keys, their catalogues, the {@code k/n} probabilities and the operator checks, and the number
     * of objectives (the MOEA/D lattice size, the SMS-EMOA points). A {@link DoubleProblem} gives
     * the configuration of {@link #load(Path, List, DoubleProblem)}; any other problem creates one
     * solution to read its layout.
     *
     * @param file      the properties file, read as UTF-8
     * @param overrides {@code key=value} entries that replace or add keys of the file, taken
     *                  literally (no escape sequences)
     * @param problem   the problem the run optimizes
     * @return the configuration
     * @throws InvalidConfigurationException if the file cannot be read, an override is not
     *                                       {@code key=value}, or a value is missing or wrong
     * @throws IllegalArgumentException      if the problem's solutions cannot be configured (see
     *                                       {@link SolutionLayout#of})
     */
    static AlgorithmConfig load(Path file, List<String> overrides, Problem<?> problem) {
        AlgorithmConfig config = load(file, overrides, SolutionLayout.of(problem));
        AlgorithmConfigParser.checkObjectives(config, problem.numberOfObjectives());
        return config;
    }

    /**
     * Reads a configuration file for the segments of a problem's solutions, checking everything
     * that depends on them but not what depends on the number of objectives (see
     * {@link #load(Path, List, Problem)}).
     *
     * @param file      the properties file, read as UTF-8
     * @param overrides {@code key=value} entries that replace or add keys of the file, taken
     *                  literally (no escape sequences)
     * @param layout    the segments of the solutions, which decide the operator keys and what
     *                  {@code k/n} refers to
     * @return the configuration
     * @throws InvalidConfigurationException if the file cannot be read, an override is not
     *                                       {@code key=value}, or a value is missing or wrong
     */
    static AlgorithmConfig load(Path file, List<String> overrides, SolutionLayout layout) {
        return AlgorithmConfigParser.parse(AlgorithmConfigParser.read(file, overrides), layout);
    }

    /**
     * Reads a configuration from the text of a properties file, for instance the body of
     * {@code POST /api/v1/config}, checking everything that depends on the real-coded problem
     * (see {@link #load(Path, List, DoubleProblem)}).
     *
     * @param text    the text of a complete properties file: keys left out take their defaults
     * @param problem the problem the run optimizes
     * @return the configuration
     * @throws InvalidConfigurationException if a value is missing or wrong
     */
    static AlgorithmConfig parseText(String text, DoubleProblem problem) {
        AlgorithmConfig config = parseText(text, problem.numberOfVariables());
        AlgorithmConfigParser.checkObjectives(config, problem.numberOfObjectives());
        return config;
    }

    /**
     * Reads a configuration from the text of a properties file, checking everything that depends
     * on the number of variables but not what depends on the number of objectives (see
     * {@link #parseText(String, DoubleProblem)}).
     *
     * @param text              the text of a complete properties file: keys left out take their
     *                          defaults
     * @param numberOfVariables number of variables of the problem, which {@code k/n} refers to
     * @return the configuration
     * @throws InvalidConfigurationException if a value is missing or wrong
     * @throws IllegalArgumentException      if {@code numberOfVariables} is not positive
     */
    static AlgorithmConfig parseText(String text, int numberOfVariables) {
        return AlgorithmConfigParser.parse(AlgorithmConfigParser.read(text), numberOfVariables);
    }

    /**
     * Reads a configuration from the text of a properties file, checking everything that depends
     * on the problem, whatever its encoding (see {@link #load(Path, List, Problem)}).
     *
     * @param text    the text of a complete properties file: keys left out take their defaults
     * @param problem the problem the run optimizes
     * @return the configuration
     * @throws InvalidConfigurationException if a value is missing or wrong
     * @throws IllegalArgumentException      if the problem's solutions cannot be configured (see
     *                                       {@link SolutionLayout#of})
     */
    static AlgorithmConfig parseText(String text, Problem<?> problem) {
        AlgorithmConfig config = parseText(text, SolutionLayout.of(problem));
        AlgorithmConfigParser.checkObjectives(config, problem.numberOfObjectives());
        return config;
    }

    /**
     * Reads a configuration from the text of a properties file for the segments of a problem's
     * solutions, checking everything that depends on them but not what depends on the number of
     * objectives (see {@link #parseText(String, Problem)}).
     *
     * @param text   the text of a complete properties file: keys left out take their defaults
     * @param layout the segments of the solutions, which decide the operator keys and what
     *               {@code k/n} refers to
     * @return the configuration
     * @throws InvalidConfigurationException if a value is missing or wrong
     */
    static AlgorithmConfig parseText(String text, SolutionLayout layout) {
        return AlgorithmConfigParser.parse(AlgorithmConfigParser.read(text), layout);
    }

    // ── Runs ──────────────────────────────────────────────────────────────────

    /**
     * Writes the configuration of a run, a file and its overrides, into a folder that it creates
     * if needed, so that reading the copy gives the configuration the run used.
     *
     * <p>The copy has the name of the file and its text with exactly one active line per key: the
     * lines of the file that an override replaces, or that a later line of the file sets again,
     * are commented out where they are ({@code # overridden on the command line: maxEvaluations
     * = 25000}), and the overrides are appended at the end. Editing the value where a key appears
     * in the copy therefore changes that key.
     *
     * <p>When the file is already in the folder (a run started from a copy in its traces folder),
     * the file is never rewritten: if its text is already the configuration of the run, nothing
     * is written and the file is the copy; otherwise the copy goes to
     * {@code <name>_0.properties} ({@code <name>_0_2.properties} and so on if that exists too).
     *
     * @param file      the configuration file, read as UTF-8
     * @param overrides the {@code key=value} entries the run was given, already validated by
     *                  {@link #load}
     * @param folder    the folder for the copy
     * @return the path of the copy
     * @throws IOException if the file cannot be read or the copy cannot be written
     */
    static Path writeCopy(Path file, List<String> overrides, Path folder) throws IOException {
        return ConfigHistory.writeCopy(file, AlgorithmConfigParser.textWithOverrides(file, overrides), folder);
    }

    /**
     * The settings that {@code next} changes but that are fixed while a run goes on: the
     * algorithm, the population or archive size (which shape the population, the archive and the
     * trace cadence), the MOEA/D weight vectors and neighborhood size (which shape the
     * subproblems and their neighborhoods), the traces folder, whether the run keeps a lineage log
     * and whether it has a stagnation criterion. Everything else can change, the SMS-EMOA ideal and
     * reference points and the settings of the stagnation criterion included.
     * Two spellings of the same traces folder, such as {@code traces}, {@code ./traces} and
     * {@code traces/}, are the same folder.
     *
     * @param current the configuration in use
     * @param next    the configuration to apply
     * @return one message per forbidden change, empty if {@code next} can be applied
     */
    static List<String> fixedDuringRun(AlgorithmConfig current, AlgorithmConfig next) {
        List<String> problems = new ArrayList<>();
        if (current.getClass() != next.getClass()) {
            problems.add("algorithm cannot change during a run (" + name(current) + " to " + name(next) + ")");
        } else if (current instanceof NSGAIIConfig c && next instanceof NSGAIIConfig n
                && c.populationSize() != n.populationSize()) {
            problems.add("populationSize cannot change during a run (" + c.populationSize() + " to "
                    + n.populationSize() + ")");
        } else if (current instanceof SMSEMOAConfig c && next instanceof SMSEMOAConfig n
                && c.populationSize() != n.populationSize()) {
            problems.add("populationSize cannot change during a run (" + c.populationSize() + " to "
                    + n.populationSize() + ")");
        } else if (current instanceof PAESConfig c && next instanceof PAESConfig n
                && c.archiveSize() != n.archiveSize()) {
            problems.add("archiveSize cannot change during a run (" + c.archiveSize() + " to " + n.archiveSize() + ")");
        } else if (current instanceof MOEADConfig c && next instanceof MOEADConfig n) {
            if (c.populationSize() != n.populationSize()) {
                problems.add("populationSize cannot change during a run (" + c.populationSize() + " to "
                        + n.populationSize() + ")");
            }
            if (c.weights() != n.weights()) {
                problems.add("weights cannot change during a run (" + MOEADConfig.name(c.weights()) + " to "
                        + MOEADConfig.name(n.weights()) + ")");
            }
            if (c.neighborSize() != n.neighborSize()) {
                problems.add("neighborSize cannot change during a run (" + c.neighborSize() + " to "
                        + n.neighborSize() + ")");
            }
        }
        if (!sameFolder(current.tracesFolder(), next.tracesFolder())) {
            problems.add("tracesFolder cannot change during a run (" + Objects.requireNonNullElse(current.tracesFolder(),
                    "none") + " to " + Objects.requireNonNullElse(next.tracesFolder(), "none") + ")");
        }
        if (current.lineage() != next.lineage()) {
            problems.add("lineage cannot change during a run (" + current.lineage() + " to " + next.lineage() + ")");
        }
        if ((current.stagnation() == null) != (next.stagnation() == null)) {
            problems.add("stagnation.evaluations cannot be set or removed during a run (" + window(current) + " to "
                    + window(next) + ")");
        }
        return problems;
    }

    private static String window(AlgorithmConfig config) {
        return config.stagnation() == null ? "none" : Integer.toString(config.stagnation().evaluations());
    }

    private static boolean sameFolder(String first, String second) {
        return first == null || second == null
                ? first == second
                : Path.of(first).toAbsolutePath().normalize().equals(Path.of(second).toAbsolutePath().normalize());
    }

    private static String name(AlgorithmConfig config) {
        return switch (config) {
            case NSGAIIConfig _ -> "nsgaii";
            case PAESConfig _ -> "paes";
            case MOEADConfig _ -> "moead";
            case SMSEMOAConfig _ -> "smsemoa";
        };
    }

    private static String traces(String folder) {
        return folder == null ? ", no traces" : ", traces in " + folder;
    }

    private static String lineage(boolean lineage) {
        return lineage ? ", lineage log" : "";
    }

    private static String stagnation(StagnationConfig stagnation) {
        return stagnation == null ? "" : ", " + stagnation.describe();
    }

    // ── Records ───────────────────────────────────────────────────────────────

    /**
     * NSGA-II settings.
     *
     * @param maxEvaluations evaluations after which the run stops
     * @param populationSize number of solutions of the population
     * @param variation      the crossover and the mutation of each segment
     * @param tracesFolder   folder for the trace files, or {@code null} for none
     * @param lineage        whether the run keeps a lineage log in {@code tracesFolder}
     * @param stagnation     the stagnation criterion, or {@code null} for none
     */
    record NSGAIIConfig(int maxEvaluations, int populationSize, Variation variation, String tracesFolder,
            boolean lineage, StagnationConfig stagnation) implements AlgorithmConfig {

        /**
         * The settings of a run without a lineage log or a stagnation criterion, with the
         * components of 1.3.
         *
         * @param maxEvaluations evaluations after which the run stops
         * @param populationSize number of solutions of the population
         * @param variation      the crossover and the mutation of each segment
         * @param tracesFolder   folder for the trace files, or {@code null} for none
         */
        public NSGAIIConfig(int maxEvaluations, int populationSize, Variation variation, String tracesFolder) {
            this(maxEvaluations, populationSize, variation, tracesFolder, false, null);
        }

        /**
         * The settings of a real-coded problem that is not composite, with the components of 1.2.
         * The record does not know the number of variables the operators were chosen for, so its
         * {@link #layout()} has a real segment of size 1; the methods that take a
         * {@link DoubleProblem} read the number from the problem, as in 1.2.
         *
         * @param maxEvaluations evaluations after which the run stops
         * @param populationSize number of solutions of the population
         * @param crossover      the crossover operator
         * @param mutation       the mutation operator
         * @param tracesFolder   folder for the trace files, or {@code null} for none
         */
        public NSGAIIConfig(int maxEvaluations, int populationSize,
                OperatorConfig<CrossoverOperator<DoubleSolution>> crossover,
                OperatorConfig<MutationOperator<DoubleSolution>> mutation, String tracesFolder) {
            this(maxEvaluations, populationSize, Variation.real(crossover, mutation), tracesFolder);
        }

        /**
         * The crossover of a real-coded problem that is not composite, as in 1.2.
         *
         * @return the crossover operator
         * @throws IllegalStateException if the problem is composite or its variables are not real:
         *                               use {@link #variation()}
         */
        public OperatorConfig<CrossoverOperator<DoubleSolution>> crossover() {
            return variation.realCrossover();
        }

        /**
         * The mutation of a real-coded problem that is not composite, as in 1.2.
         *
         * @return the mutation operator
         * @throws IllegalStateException if the problem is composite or its variables are not real:
         *                               use {@link #variation()}
         */
        public OperatorConfig<MutationOperator<DoubleSolution>> mutation() {
            return variation.realMutation();
        }

        @Override
        public String describe() {
            return "NSGA-II, " + maxEvaluations + " evaluations, population " + populationSize
                    + ", " + variation.describe() + traces(tracesFolder) + AlgorithmConfig.lineage(lineage)
                    + AlgorithmConfig.stagnation(stagnation);
        }
    }

    /**
     * PAES settings. The PAES archive is a crowding-distance archive of {@code archiveSize}
     * solutions.
     *
     * @param maxEvaluations              evaluations after which the run stops
     * @param archiveSize                 maximum number of solutions of the PAES archive
     * @param variation                   the mutation of each segment, the only variation of PAES
     *                                    (the segments have no crossover)
     * @param archiveSelectionProbability probability of mutating a random archive member instead
     *                                    of the current solution (0 for the classic rule)
     * @param resultSource                the archive the run returns
     * @param tracesFolder                folder for the trace files, or {@code null} for none
     * @param stagnation                  the stagnation criterion, or {@code null} for none
     */
    record PAESConfig(int maxEvaluations, int archiveSize, Variation variation,
            double archiveSelectionProbability, PAES.ResultSource resultSource,
            String tracesFolder, StagnationConfig stagnation) implements AlgorithmConfig {

        /**
         * The settings of a run without a stagnation criterion, with the components of 1.3.
         *
         * @param maxEvaluations              evaluations after which the run stops
         * @param archiveSize                 maximum number of solutions of the PAES archive
         * @param variation                   the mutation of each segment, the only variation of
         *                                    PAES (the segments have no crossover)
         * @param archiveSelectionProbability probability of mutating a random archive member
         *                                    instead of the current solution (0 for the classic
         *                                    rule)
         * @param resultSource                the archive the run returns
         * @param tracesFolder                folder for the trace files, or {@code null} for none
         */
        public PAESConfig(int maxEvaluations, int archiveSize, Variation variation, double archiveSelectionProbability,
                PAES.ResultSource resultSource, String tracesFolder) {
            this(maxEvaluations, archiveSize, variation, archiveSelectionProbability, resultSource, tracesFolder, null);
        }

        /**
         * The settings of a real-coded problem that is not composite, with the components of 1.2.
         * The record does not know the number of variables the mutation was chosen for, so its
         * {@link #layout()} has a real segment of size 1; the methods that take a
         * {@link DoubleProblem} read the number from the problem, as in 1.2.
         *
         * @param maxEvaluations              evaluations after which the run stops
         * @param archiveSize                 maximum number of solutions of the PAES archive
         * @param mutation                    the mutation operator, the only variation of PAES
         * @param archiveSelectionProbability probability of mutating a random archive member
         *                                    instead of the current solution (0 for the classic
         *                                    rule)
         * @param resultSource                the archive the run returns
         * @param tracesFolder                folder for the trace files, or {@code null} for none
         */
        public PAESConfig(int maxEvaluations, int archiveSize, OperatorConfig<MutationOperator<DoubleSolution>> mutation,
                double archiveSelectionProbability, PAES.ResultSource resultSource, String tracesFolder) {
            this(maxEvaluations, archiveSize, Variation.real(null, mutation), archiveSelectionProbability,
                    resultSource, tracesFolder);
        }

        /**
         * The mutation of a real-coded problem that is not composite, as in 1.2.
         *
         * @return the mutation operator
         * @throws IllegalStateException if the problem is composite or its variables are not real:
         *                               use {@link #variation()}
         */
        public OperatorConfig<MutationOperator<DoubleSolution>> mutation() {
            return variation.realMutation();
        }

        @Override
        public String describe() {
            return "PAES, " + maxEvaluations + " evaluations, archive " + archiveSize
                    + ", " + variation.describe()
                    + ", archive selection probability " + OperatorConfig.format(archiveSelectionProbability)
                    + ", result " + (resultSource == PAES.ResultSource.PAES_ARCHIVE ? "paes" : "external")
                    + traces(tracesFolder) + AlgorithmConfig.stagnation(stagnation);
        }
    }

    /**
     * MOEA/D settings. Each of the {@code populationSize} subproblems has a weight vector and a
     * neighborhood of the {@code neighborSize} subproblems with the closest weights (see
     * {@link MOEAD}).
     *
     * @param maxEvaluations                   evaluations after which the run stops
     * @param populationSize                   number of subproblems, one solution each
     * @param weights                          how the weight vectors are generated (see
     *                                         {@link MOEADWeights})
     * @param neighborSize                     subproblems of each neighborhood, at most
     *                                         {@code populationSize}
     * @param neighborhoodSelectionProbability probability of taking the parents from the
     *                                         neighborhood instead of the whole population
     * @param maximumNumberOfReplacedSolutions solutions of the neighborhood that one offspring can
     *                                         replace at most, at most {@code neighborSize}
     * @param aggregation                      how a subproblem compares solutions
     * @param normalizeObjectives              whether the aggregation normalizes the objectives
     *                                         with the ideal and nadir points
     * @param variation                        the crossover and the mutation of each segment
     * @param tracesFolder                     folder for the trace files, or {@code null} for none
     * @param stagnation                       the stagnation criterion, or {@code null} for none
     */
    record MOEADConfig(int maxEvaluations, int populationSize, MOEADWeights.Method weights, int neighborSize,
            double neighborhoodSelectionProbability, int maximumNumberOfReplacedSolutions,
            MOEAD.AggregationFunction aggregation, boolean normalizeObjectives, Variation variation,
            String tracesFolder, StagnationConfig stagnation) implements AlgorithmConfig {

        /**
         * The settings of a run without a stagnation criterion, with the components of 1.3.
         *
         * @param maxEvaluations                   evaluations after which the run stops
         * @param populationSize                   number of subproblems, one solution each
         * @param weights                          how the weight vectors are generated
         * @param neighborSize                     subproblems of each neighborhood
         * @param neighborhoodSelectionProbability probability of taking the parents from the
         *                                         neighborhood instead of the whole population
         * @param maximumNumberOfReplacedSolutions solutions of the neighborhood that one offspring
         *                                         can replace at most
         * @param aggregation                      how a subproblem compares solutions
         * @param normalizeObjectives              whether the aggregation normalizes the
         *                                         objectives with the ideal and nadir points
         * @param variation                        the crossover and the mutation of each segment
         * @param tracesFolder                     folder for the trace files, or {@code null} for
         *                                         none
         */
        public MOEADConfig(int maxEvaluations, int populationSize, MOEADWeights.Method weights, int neighborSize,
                double neighborhoodSelectionProbability, int maximumNumberOfReplacedSolutions,
                MOEAD.AggregationFunction aggregation, boolean normalizeObjectives, Variation variation,
                String tracesFolder) {
            this(maxEvaluations, populationSize, weights, neighborSize, neighborhoodSelectionProbability,
                    maximumNumberOfReplacedSolutions, aggregation, normalizeObjectives, variation, tracesFolder, null);
        }

        /**
         * The settings of a real-coded problem that is not composite, with the components of 1.2.
         * The record does not know the number of variables the operators were chosen for, so its
         * {@link #layout()} has a real segment of size 1; the methods that take a
         * {@link DoubleProblem} read the number from the problem, as in 1.2.
         *
         * @param maxEvaluations                   evaluations after which the run stops
         * @param populationSize                   number of subproblems, one solution each
         * @param weights                          how the weight vectors are generated
         * @param neighborSize                     subproblems of each neighborhood
         * @param neighborhoodSelectionProbability probability of taking the parents from the
         *                                         neighborhood instead of the whole population
         * @param maximumNumberOfReplacedSolutions solutions of the neighborhood that one offspring
         *                                         can replace at most
         * @param aggregation                      how a subproblem compares solutions
         * @param normalizeObjectives              whether the aggregation normalizes the
         *                                         objectives with the ideal and nadir points
         * @param crossover                        the crossover operator
         * @param mutation                         the mutation operator
         * @param tracesFolder                     folder for the trace files, or {@code null} for
         *                                         none
         */
        public MOEADConfig(int maxEvaluations, int populationSize, MOEADWeights.Method weights, int neighborSize,
                double neighborhoodSelectionProbability, int maximumNumberOfReplacedSolutions,
                MOEAD.AggregationFunction aggregation, boolean normalizeObjectives,
                OperatorConfig<CrossoverOperator<DoubleSolution>> crossover,
                OperatorConfig<MutationOperator<DoubleSolution>> mutation, String tracesFolder) {
            this(maxEvaluations, populationSize, weights, neighborSize, neighborhoodSelectionProbability,
                    maximumNumberOfReplacedSolutions, aggregation, normalizeObjectives,
                    Variation.real(crossover, mutation), tracesFolder);
        }

        /**
         * The crossover of a real-coded problem that is not composite, as in 1.2.
         *
         * @return the crossover operator
         * @throws IllegalStateException if the problem is composite or its variables are not real:
         *                               use {@link #variation()}
         */
        public OperatorConfig<CrossoverOperator<DoubleSolution>> crossover() {
            return variation.realCrossover();
        }

        /**
         * The mutation of a real-coded problem that is not composite, as in 1.2.
         *
         * @return the mutation operator
         * @throws IllegalStateException if the problem is composite or its variables are not real:
         *                               use {@link #variation()}
         */
        public OperatorConfig<MutationOperator<DoubleSolution>> mutation() {
            return variation.realMutation();
        }

        @Override
        public String describe() {
            return "MOEA/D, " + maxEvaluations + " evaluations, population " + populationSize
                    + ", weights " + name(weights)
                    + ", neighborhood " + neighborSize + " (selection probability "
                    + OperatorConfig.format(neighborhoodSelectionProbability) + ", at most "
                    + maximumNumberOfReplacedSolutions + " replaced), aggregation "
                    + aggregation.name().toLowerCase(Locale.ROOT)
                    + (normalizeObjectives ? " of normalized objectives" : "")
                    + ", " + variation.describe() + traces(tracesFolder) + AlgorithmConfig.stagnation(stagnation);
        }

        /** The value of the {@code weights} key for a method. */
        static String name(MOEADWeights.Method weights) {
            return weights.name().toLowerCase(Locale.ROOT);
        }
    }

    /**
     * SMS-EMOA settings. The replacement discards the member of the last front with the smallest
     * hypervolume contribution, measured in the fixed box between the ideal and the reference point
     * ({@link HypervolumeSelection}), which have one value per objective of the problem.
     *
     * @param maxEvaluations evaluations after which the run stops
     * @param populationSize number of solutions of the population
     * @param idealPoint     the best value of each objective, the origin of the box; copied
     * @param referencePoint the worst value of each objective that still counts, greater than the
     *                       ideal point in every objective; copied
     * @param variation      the crossover and the mutation of each segment
     * @param tracesFolder   folder for the trace files, or {@code null} for none
     * @param lineage        whether the run keeps a lineage log in {@code tracesFolder}
     * @param stagnation     the stagnation criterion, or {@code null} for none
     */
    record SMSEMOAConfig(int maxEvaluations, int populationSize, List<Double> idealPoint, List<Double> referencePoint,
            Variation variation, String tracesFolder, boolean lineage, StagnationConfig stagnation)
            implements AlgorithmConfig {

        /** Copies the points into lists that cannot change. */
        public SMSEMOAConfig {
            idealPoint = List.copyOf(idealPoint);
            referencePoint = List.copyOf(referencePoint);
        }

        @Override
        public String describe() {
            return "SMS-EMOA, " + maxEvaluations + " evaluations, population " + populationSize
                    + ", ideal point " + point(idealPoint) + ", reference point " + point(referencePoint)
                    + ", " + variation.describe() + traces(tracesFolder) + AlgorithmConfig.lineage(lineage)
                    + AlgorithmConfig.stagnation(stagnation);
        }

        /** A point with every digit of its values, as in {@code [0, 1.25]}. */
        static String point(List<Double> values) {
            return values.stream().map(value -> BigDecimal.valueOf(value).stripTrailingZeros().toPlainString())
                    .collect(Collectors.joining(", ", "[", "]"));
        }
    }

    /**
     * A stopping criterion besides the budget: the run also ends once the hypervolume of the front
     * of its results has not grown by more than {@code minImprovement} in {@code evaluations}
     * evaluations, measured in the box of the ideal and the reference point, which have one value
     * per objective of the problem (see {@link HypervolumeStagnation}).
     *
     * @param evaluations    results without an improvement after which the run ends, at least 1
     * @param idealPoint     the best value of each objective, the origin of the box; copied
     * @param referencePoint the worst value of each objective that still counts, greater than the
     *                       ideal point in every objective; copied
     * @param minImprovement the growth of the normalized hypervolume that an improvement exceeds,
     *                       at least 0
     */
    record StagnationConfig(int evaluations, List<Double> idealPoint, List<Double> referencePoint,
            double minImprovement) {

        /** Copies the points into lists that cannot change. */
        public StagnationConfig {
            idealPoint = List.copyOf(idealPoint);
            referencePoint = List.copyOf(referencePoint);
        }

        /**
         * A criterion with these settings and an empty front, for
         * {@link SteadyStateEvolutionaryAlgorithm#setStagnation}.
         *
         * @return the criterion
         * @throws IllegalArgumentException if a setting is out of its range
         */
        public HypervolumeStagnation create() {
            return new HypervolumeStagnation(evaluations, AlgorithmConfigParser.values(idealPoint),
                    AlgorithmConfigParser.values(referencePoint), minImprovement);
        }

        /**
         * Gives these settings to a running criterion, whose count starts again from the
         * hypervolume of its front in the new box ({@link HypervolumeStagnation#reconfigure}).
         *
         * @param criterion the criterion of the run
         * @throws IllegalArgumentException if a setting is out of its range; nothing changes then
         */
        public void applyTo(HypervolumeStagnation criterion) {
            criterion.reconfigure(evaluations, AlgorithmConfigParser.values(idealPoint),
                    AlgorithmConfigParser.values(referencePoint), minImprovement);
        }

        /** The settings as {@link AlgorithmConfig#describe()} gives them. */
        String describe() {
            return "stagnation after " + evaluations + " evaluations without a hypervolume gain over "
                    + OperatorConfig.format(minImprovement) + " (ideal point " + SMSEMOAConfig.point(idealPoint)
                    + ", reference point " + SMSEMOAConfig.point(referencePoint) + ")";
        }
    }
}

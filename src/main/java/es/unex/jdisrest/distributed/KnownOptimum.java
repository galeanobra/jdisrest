package es.unex.jdisrest.distributed;

/**
 * Implemented by a problem whose optimum is known and attainable: objective values that no
 * solution improves and that some solution reaches, such as a target met in full or a cost of
 * zero.
 *
 * <p>The steady-state algorithms ({@link SteadyStateEvolutionaryAlgorithm} and its subclasses)
 * end the run, as at their stopping criterion, once a feasible solution reaches those values in
 * every objective, within 10<sup>-9</sup>: the result that reaches them is processed, the
 * workers are told to stop and the result of the run is the usual one. Their constructors read
 * the values once, before they start the REST server, and throw
 * {@code IllegalArgumentException} unless there is one finite value per objective. The
 * generational masters ({@link GenerationalMaster}) and the local NSGA-II do not check it.
 *
 * <p>A problem whose optimum is unknown, or not attainable, must not implement it: values that
 * no solution reaches never end the run, and values that some solutions beat end it at the first
 * of them.
 */
public interface KnownOptimum {

    /**
     * The optimal value of each objective, in the order of the problem's objectives, every one of
     * them minimized, as in jMetal.
     *
     * @return one finite value per objective
     */
    double[] optimalObjectives();
}

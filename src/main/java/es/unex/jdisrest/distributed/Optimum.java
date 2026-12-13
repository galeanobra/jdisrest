package es.unex.jdisrest.distributed;

import org.uma.jmetal.problem.Problem;
import org.uma.jmetal.solution.Solution;
import org.uma.jmetal.util.ConstraintHandling;

import java.util.Arrays;

/**
 * The optimum a problem declares ({@link KnownOptimum}) and whether a solution reaches it, apart
 * from the algorithms, whose constructors start Spring, so that its rules can be tested alone.
 */
final class Optimum {

    /**
     * How far above its optimal value an objective still reaches it, so that a rounding error of
     * the evaluation does not hide the optimum. {@link KnownOptimum} quotes it.
     */
    static final double TOLERANCE = 1e-9;

    private final double[] objectives;

    private Optimum(double[] objectives) {
        this.objectives = objectives;
    }

    /**
     * The optimum {@code problem} declares, read once: later changes to the array the problem
     * returned do not move it.
     *
     * @param problem the problem
     * @return its optimum, or {@code null} if it does not implement {@link KnownOptimum}
     * @throws IllegalArgumentException if it declares other than one finite value per objective
     */
    static Optimum of(Problem<?> problem) {
        if (!(problem instanceof KnownOptimum known)) {
            return null;
        }
        double[] values = known.optimalObjectives();
        if (values == null || values.length != problem.numberOfObjectives()
                || !Arrays.stream(values).allMatch(Double::isFinite)) {
            throw new IllegalArgumentException("the optimum of " + problem.name() + " must have one finite value for"
                    + " each of its " + problem.numberOfObjectives() + " objectives, got " + Arrays.toString(values));
        }
        return new Optimum(values.clone());
    }

    /**
     * Whether {@code solution} is feasible and each of its objectives is at most its optimal value
     * plus {@link #TOLERANCE}. An objective that is not a number reaches nothing.
     *
     * @param solution an evaluated solution of the problem
     * @return whether it reaches the optimum
     */
    boolean isReachedBy(Solution<?> solution) {
        if (!ConstraintHandling.isFeasible(solution)) {
            return false;
        }
        double[] values = solution.objectives();
        for (int i = 0; i < objectives.length; i++) {
            if (!(values[i] <= objectives[i] + TOLERANCE)) {  // false for NaN too
                return false;
            }
        }
        return true;
    }

    /** The optimal values, as the log shows them: {@code [0.0, -1.0]}. */
    @Override
    public String toString() {
        return Arrays.toString(objectives);
    }
}

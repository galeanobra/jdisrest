package es.unex.jdisrest.distributed.rest.dto;

import java.util.List;

/**
 * Request body sent by a worker to deliver the result of a completed evaluation.
 *
 * <p>After a worker finishes evaluating a solution it posts this payload to
 * {@code POST /api/v1/tasks/{taskId}/result}. The master validates the
 * payload, writes the objective and constraint values back into the
 * corresponding {@code Solution} object, moves the task from the in-flight map
 * to the completed-task queue, and triggers the algorithm's environmental
 * selection step.
 *
 * <p>Validation: {@code objectives} must have exactly
 * {@code problem.numberOfObjectives()} finite values, {@code constraints}
 * exactly {@code problem.numberOfConstraints()} finite values (an empty list or
 * {@code null} when the problem has none), and every value of {@code variables},
 * when present, must be representable by the destination variable and lie within
 * its bounds. A payload
 * that fails validation is answered with {@code 422} and the task is handled
 * as if the worker had reported an evaluation error: requeued, or discarded
 * after the failure limit (unless another worker holds the task now).
 *
 * <p>The {@code evaluationTimeMs} field is optional and informational only:
 * the master does not use it for scheduling or selection decisions, and notes it
 * in the log of results, if the run keeps one ({@code distributed.ResultLog}). It is a
 * boxed {@link Long} so that a worker may omit it (a primitive would make
 * Jackson reject the body).
 *
 * <p>The {@code variables} field is optional and supports Lamarckian
 * evaluation: when a worker repairs or otherwise modifies the decision vector
 * before computing objectives, it may send back the modified vector so the
 * master can overwrite the {@code Solution}'s variables. When absent (legacy
 * workers, or the worker did not modify the decision) the master keeps the
 * original variables, and only objectives/constraints are updated. The numeric
 * type of each JSON element is irrelevant: the master converts every value to
 * the type of the destination variable ({@code int} or {@code double}, or a bit of a
 * binary variable, which must be {@code 0} or {@code 1}; a JSON {@code true} or
 * {@code false} is not a number, and the body is rejected).
 *
 * @param workerId         identifier of the worker that performed the evaluation;
 *                         a result without it is still accepted
 * @param objectives       evaluated objective values in the order defined by the
 *                         problem (length must equal {@code problem.numberOfObjectives()})
 * @param constraints      evaluated constraint values (jMetal convention: negative
 *                         = violated, zero or positive = satisfied); an empty list
 *                         or {@code null} if the problem has no constraints
 * @param evaluationTimeMs optional wall-clock time in milliseconds spent evaluating
 *                         the solution, reported by the worker for monitoring purposes
 * @param variables        optional flattened decision vector to overwrite on the
 *                         master-held {@code Solution}; {@code null} or empty
 *                         means keep the original variables. For composite
 *                         solutions the layout is the same concatenation
 *                         {@code [seg0 | seg1 | ...]} that {@code TaskPayload}
 *                         used to send the variables to the worker.
 * @author Jesús Galeano Brajones (Universidad de Extremadura)
 */
public record TaskResultPayload(
    String workerId,
    List<Double> objectives,
    List<Double> constraints,
    Long evaluationTimeMs,
    List<Number> variables
) {}

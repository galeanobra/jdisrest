# jdisrest — Developer Manual

**jdisrest** is a distributed evolutionary optimization framework. The
core algorithm ("master") runs in Java on top of jMetal and delegates
objective-function evaluation to external processes ("workers") that
communicate over HTTP REST. The goal is to fully separate the algorithm
logic (Java) from the problem evaluation (Python, MATLAB, Julia, or any
language capable of making HTTP requests).

---

## Table of contents

1. [Architecture](#1-architecture)
2. [REST protocol](#2-rest-protocol)
3. [Defining a problem](#3-defining-a-problem)
4. [Workers](#4-workers)
   - 4.1 [Java worker](#41-java-worker)
   - 4.2 [Python worker](#42-python-worker)
   - 4.3 [MATLAB worker](#43-matlab-worker)
5. [Master: wiring the algorithm](#5-master-wiring-the-algorithm)
   - [Available algorithms](#available-algorithms)
   - [PAES](#paes)
   - [MOEA/D](#moead)
   - [SMS-EMOA](#sms-emoa)
   - [Local mode](#local-mode)
   - [Extra operators](#extra-operators)
   - [Configuration files and the launcher](#configuration-files-and-the-launcher)
6. [SLURM deployment patterns](#6-slurm-deployment-patterns)
7. [Internals](#7-internals)
8. [Monitoring and control](#8-monitoring-and-control)
   - [`GET /api/v1/status`](#get-apiv1status)
   - [`GET /api/v1/workers/status`](#get-apiv1workersstatus)
   - [`GET` and `POST /api/v1/config`](#get-and-post-apiv1config)
   - [`POST /api/v1/stop`](#post-apiv1stop)
   - [Startup and shutdown](#startup-and-shutdown)
   - [`status.json` file](#statusjson-file)
9. [Changes in 1.2](#9-changes-in-12)
10. [Changes in 1.2.1](#10-changes-in-121)
11. [Changes in 1.3](#11-changes-in-13)
12. [Changes in 1.4](#12-changes-in-14)

---

## 1. Architecture

```
┌───────────────────────────────────────────────────────────────┐
│  MASTER process  (Java + Spring Boot WebFlux)                 │
│                                                               │
│  ┌─────────────────────────────────────────────────────────┐  │
│  │  Algorithm (NSGA-II, MOEA/D, SMS-EMOA, PAES)            │  │
│  │                                                         │  │
│  │  population ──► selection ──► crossover ──► mutation    │  │
│  │       ▲                                         │       │  │
│  │       └────── results                 tasks ────┘       │  │
│  └─────────────┬───────────────────────┬───────────────────┘  │
│                │  pendingTaskQueue     │  completedTaskQueue  │
│                ▼                       ▼                      │
│  ┌─────────────────────────────────────────────────────────┐  │
│  │  REST API  (configurable port)                          │  │
│  │                                                         │  │
│  │  Workers (section 2):                                   │  │
│  │  POST /api/v1/workers/heartbeat   ← still alive         │  │
│  │  GET  /api/v1/tasks/next          ← ask for a task      │  │
│  │  POST /api/v1/tasks/{id}/result   ← submit a result     │  │
│  │  POST /api/v1/tasks/{id}/error    ← report a failure    │  │
│  │                                                         │  │
│  │  Operators and scripts (section 8):                     │  │
│  │  GET  /api/v1/status, /api/v1/workers/status            │  │
│  │  GET  /api/v1/config, POST /api/v1/config               │  │
│  │  POST /api/v1/stop                                      │  │
│  └────────────────────────┬────────────────────────────────┘  │
└───────────────────────────│───────────────────────────────────┘
                            │  HTTP/JSON
        ┌───────────────────┼───────────────────────┐
        ▼                   ▼                       ▼
┌───────────────┐  ┌───────────────┐      ┌───────────────┐
│  Java worker  │  │ Python worker │  …   │ MATLAB worker │
│  (RestWorker) │  │  (jdisrest)   │      │  (raw HTTP)   │
└───────────────┘  └───────────────┘      └───────────────┘
```

### Flow

1. The algorithm's constructor starts the REST server (Spring Boot), returns once it accepts connections, and writes `.master-endpoint`; `run()` then builds the initial tasks. Until they exist the master hands out no task: a worker that asks gets `204` and asks again (section 2.2).
2. Each worker starts, sends `POST /heartbeat` to register itself, and enters its loop.
3. The worker requests a task: `GET /tasks/next` with long-polling of up to 30 s. A steady-state master creates the task on demand when its queue is empty.
4. The master responds with a `taskId` + the decision vector (integers, reals, the bits of binary variables as `0` and `1`, or a mix of them for composite problems).
5. The worker evaluates the objective function (this can take minutes or hours).
6. The worker returns the result: `POST /tasks/{id}/result` with objectives and constraints. If the evaluation fails, it reports it with `POST /tasks/{id}/error` instead; the master then requeues the task, or discards it once it has failed `AbstractMaster.DEFAULT_MAX_TASK_FAILURES` (3) times (section 2.3).
7. The master integrates the result into the population.
8. When the stopping criterion is met, or someone calls `POST /api/v1/stop` (section 8), the master responds `410 Gone` to the workers and `run()` returns. The program writes the result and calls `shutdown()`, which closes the REST server (section 5).

### Key concepts

| Concept | Description |
|---|---|
| **Task** | A `(taskId, variables[])` pair. Created by the master, evaluated by a worker. |
| **Long-polling** | The worker waits up to 30 s for a task to become available, without saturating the network with active polling. |
| **Heartbeat** | The worker signals every 15 s that it is still alive, on a thread separate from the evaluation one. |
| **Watchdog** | The master checks every 30 s which workers have not sent a recent heartbeat and requeues their tasks. |
| **InFlight** | Tasks assigned but not yet returned. If the worker dies, they are requeued. A worker holds one task at a time, so each one needs its own `workerId` (section 2.1). |
| **Failure limit** | A task whose evaluation fails (an `/error` report or a rejected result) is requeued, and discarded after `AbstractMaster.DEFAULT_MAX_TASK_FAILURES` (3) failed evaluations, so a solution that always fails cannot keep the workers busy forever (section 2.3). |
| **Steady-state** | The master creates a new task as soon as a worker asks for one and none is queued, without waiting for the whole generation. This is the default mode. |

---

## 2. REST protocol

Four calls: heartbeat, next task, result and error. That is all any worker, in any language, needs to implement. The other endpoints of the master (status, configuration and stop) serve operators and scripts; section 8 describes them.

### 2.1 `POST /api/v1/workers/heartbeat`

Tells the master the worker is still active. Also acts as the initial registration.

```
POST http://<master>:<port>/api/v1/workers/heartbeat
     ?workerId=<unique-id>
     &address=<worker-address>      // optional; diagnostics and the log of results

Response: 200 OK  (no body); 400 without workerId
```

Send every 15 s on a separate thread. If the master hears nothing from a worker (heartbeat, task request or result) within 45 s, it declares the worker dead and requeues its task (section 7.4). Both bundled workers count a heartbeat that gets a network error or an answer other than `2xx` as failed, retry it after 5 s, and stop after 3 failures in a row (section 4).

The `address` says where the worker runs, in the master's log, in `GET /api/v1/workers/status` and in the log of results (`results.csv.gz`, section 5): the Java worker sends its IP address, the Python worker its host name. It follows the latest heartbeat that gives one, so a worker that starts again on another machine with the same `workerId` (a job that a batch system moves to another node, for instance) is known by its new address from its first heartbeat there, and the master logs `Worker <workerId> now runs at <address> (before at <address>)`.

The `workerId` names the worker in the master's log and in `GET /api/v1/workers/status`, and it must be **unique among the workers of a run**, one per concurrent evaluation slot. The master tracks one task in flight per id: when an id asks for a new task while its previous one is still in flight, the master takes it as a lost result and requeues that task (section 2.2). Two processes, or two threads of one process, that share an id therefore keep taking each other's tasks back, and most of their results are refused with `404`. The bundled workers generate a random id (`worker-java-` or `worker-py-` and eight hex characters) unless they are given one; an id built from a SLURM array job and task id is unique too.

### 2.2 `GET /api/v1/tasks/next`

Requests the next task. The master long-polls for up to 30 s.

```
GET http://<master>:<port>/api/v1/tasks/next?workerId=<unique-id>

Possible responses:
  200 OK   → a task is available
  204 No Content → no task right now: the master is not ready yet (below), or no task
                   arrived within the long-poll; ask again a few seconds later (also a
                   request being served when the run is stopped or ends: the next one gets 410)
  410 Gone → algorithm finished (or stopped with POST /api/v1/stop), the worker must stop
  500 Internal Server Error → the master could not build the payload of the task it took
                              for this worker (an unsupported solution type, a variable
                              that is null, NaN or infinite, or a binary variable of no
                              bits); the task counts as a failed evaluation (section 2.3),
                              and the worker may ask again
```

The REST server starts, and `.master-endpoint` is written, in the algorithm's constructor, but the algorithm can only hand out tasks once `run()` has built its initial ones (`isReady()`, section 7.5). Until then `GET /tasks/next` answers `204` at once, without creating a task, and `GET /api/v1/status` reports the run as running (section 8). Both bundled workers wait 5 s after a `204`. (jdisrest 1.1 answered `500` in that window.)

A single `500` concerns one task, which the master has already failed and requeued (or discarded), not the master: ask again. A JSON number cannot carry `NaN` or an infinity, so a solution with such a variable is failed here instead of travelling as a string that no worker can evaluate.

**One task per worker.** A worker holds one task at a time. If it asks for a task while the one it was last given is still in flight (its result or error never arrived, because the request was lost or timed out, or the worker restarted under the same id), the master requeues that task, without counting a failed evaluation, and logs `[task-42] Requeued — worker w-07 asked for a new task without reporting this one (its result or error was lost)`. A late result for it then gets `404` (section 2.3), unless another worker holds the task by then.

Body of the 200 response (JSON). Integer problem:

```json
{
  "taskId": 42,
  "variables": [3, -17, 55, 0, 81, ...]
}
```

Real-coded problem (`DoubleSolution`):

```json
{
  "taskId": 43,
  "variables": [0.25, -1.5, 3.0, ...],
  "encoding": "double"
}
```

Composite problem with an integer segment and a real segment:

```json
{
  "taskId": 44,
  "variables": [3, -17, 55, 0.25, -1.5],
  "segmentSizes": [3, 2],
  "encoding": "mixed",
  "segmentEncodings": ["int", "double"]
}
```

Binary problem (`BinarySolution`) with a variable of 3 bits and one of 5, `101` and `00110`:

```json
{
  "taskId": 45,
  "variables": [1, 0, 1, 0, 0, 1, 1, 0],
  "encoding": "binary",
  "bitsPerVariable": [3, 5]
}
```

Composite problem with an integer, a real and a binary segment:

```json
{
  "taskId": 46,
  "variables": [3, -7, 0.25, 1, 0, 1, 0, 0, 1, 1, 0],
  "segmentSizes": [2, 1, 8],
  "encoding": "mixed",
  "segmentEncodings": ["int", "double", "binary"],
  "bitsPerVariable": [3, 5]
}
```

- `taskId`: the task's identifier, an opaque non-negative integer to send back in the path of `/result` or `/error`. Identifiers are unique within a run, but a run does not start at 0: the bundled masters start at a random value (below 2^40 for a steady-state master, below 2^30 for a generational one), so that a late result of a task of an earlier run, sent to a new master on the same host and port, names no task of the new run and gets `404`. They stay below 2^53, so a client that reads JSON numbers as doubles (MATLAB's `jsondecode`, JavaScript) reads them exactly; it should still print them as integers (`%d`, `num2str`), not in exponent notation.
- `variables`: flat vector of numbers. Integer variables travel as JSON integers (`5`), real variables as JSON floats (`5.0`), and a binary variable (a `BinarySet`) as one JSON integer `0` or `1` per bit of its length, bit 0 first: `[1, 0, 1]` is the variable a trace writes as `101` (section 7.7). For `CompositeSolution` it is the concatenation of the segments `[seg0 | seg1 | ...]`.
- `segmentSizes`: **only present for composite problems**: number of values in each segment (the bits of a binary segment), so the worker can reconstruct the boundaries.
- `encoding`: `"double"` when every variable is real, `"binary"` when every variable is binary, `"mixed"` when a composite mixes segments of different encodings. **Absent means every variable is an integer**, so it is always present when a variable is binary.
- `segmentEncodings`: only for composites that are not all-integer: `"int"`, `"double"` or `"binary"` per segment, aligned with `segmentSizes`.
- `bitsPerVariable`: only when a variable is binary: the length of every binary variable, in vector order across the segments, so the worker can tell where each one ends.

The four optional fields are omitted for integer problems, so the JSON of an integer problem is byte for byte the one sent by jdisrest 1.0, and `bitsPerVariable` is omitted when no variable is binary, so the JSON of the other problems is the one of jdisrest 1.1 and 1.2. A worker that hands the whole vector to a simulator can ignore all four; JSON parsers already deliver ints and floats with the right type. One that needs the variables walks `segmentSizes` (a flat task is one segment of every value) and, inside each binary segment, `bitsPerVariable`:

```python
def variables_of(task):
    """A number per integer or real variable, a list of bits per binary one, in order."""
    values = task["variables"]
    sizes = task.get("segmentSizes") or [len(values)]
    encodings = task.get("segmentEncodings") or [task.get("encoding", "int")] * len(sizes)
    lengths = iter(task.get("bitsPerVariable", []))
    out, start = [], 0
    for size, encoding in zip(sizes, encodings):
        segment, start = values[start:start + size], start + size
        if encoding == "binary":
            while segment:
                n = next(lengths)
                out.append(segment[:n])
                segment = segment[n:]
        else:
            out.extend(segment)
    return out
```

The Python worker hands its evaluators a vector that does this itself, with `segments()` and `binary_variables()` (section 4.2).

A binary variable takes about two or three bytes of JSON per bit, so a result that sends a million repaired bits back stays far below the 16 MiB limit of a request body (section 5). Earlier workers and binary tasks: a `RestWorker` of 1.2 compares `encoding` with the solution of its own problem and reports the task through `POST /error` (it does not support a binary solution, and an integer one of the same length has another encoding), so it never evaluates bits as integers; one of 1.0 or 1.1 checks no layout at all, for any encoding, so use a `RestWorker` of this version for a binary problem. The Python worker of 1.2 hands the bits to its evaluator as ints, as this one does (section 4.2).

The client's read timeout must be **greater than the 30 s long-poll** (both bundled workers wait 40 s). A request that times out on the client does not mean that the master is gone: the master answers an empty long-poll within 30 s, so a request still unanswered at 40 s has been taken but not served, typically because the master is busy creating tasks for many workers that asked at once. The bundled workers then ask again at once and do not count the timeout towards dead-master detection (sections 4.1 and 4.2); the heartbeats tell whether the master is alive. The master numbers the task requests of each worker as they arrive. A request whose worker has sent a newer one has been given up: it creates no task, and a task it gets all the same goes back to the queue (it is dropped once the master needs no more results) while the newer request is served as usual (sections 7.3 and 7.5).

### 2.3 `POST /api/v1/tasks/{taskId}/result`

Delivers the result to the master.

```
POST http://<master>:<port>/api/v1/tasks/42/result
Content-Type: application/json

{
  "workerId":         "worker-python-01",
  "objectives":       [-1234.5],
  "constraints":      [],
  "evaluationTimeMs": 3200,
  "variables":        [ ... ]      // optional: see "Lamarckian repair" below
}

Possible responses:
  200 OK                     → result accepted
  404 Not Found              → the master no longer expects this result: the task was requeued (the
                               watchdog found the worker silent, or the worker asked for a new task
                               first, section 2.2), another report for it was handled first, or the
                               run was stopped (POST /api/v1/stop) or, with the bundled algorithms,
                               has ended on its stopping criterion (section 8); the result is not
                               counted, valid or not (below)
  422 Unprocessable Content  → the result is invalid (see below); the task has been requeued (or discarded);
                               after a stop or the end of the run, 404 instead (below)
  400 Bad Request            → the body is not valid JSON (e.g. a bare NaN); the task has been requeued (or discarded),
                               except after a stop or the end of the run (below)
  413 Content Too Large      → the body is larger than the server's limit (16 MiB by default, section 5); same
  415 Unsupported Media Type → the Content-Type is not application/json; same
```

- `workerId`: the reporting worker. A result without it is accepted too.
- `objectives`: list of **doubles**, exactly one per objective of the problem. jMetal minimizes; to maximize, negate.
- `constraints`: list of doubles, exactly one per constraint of the problem. jMetal convention: `>= 0` satisfied, `< 0` violated. Empty list (or omitted) if the problem has no constraints.
- `evaluationTimeMs`: optional, for statistics.
- `variables`: **optional**. If the evaluator "repairs" the solution (Lamarckian search), it can return the repaired vector here and the master will overwrite the original solution before archiving the result. Omit it (or send an empty list, which means the same) if the variables are not modified. Same layout as the vector received, one value per bit of a binary variable. The JSON number type does not matter: the master converts each value to the type of the destination variable, so `2` is accepted for a real variable and `2.0` for an integer one. `2.7` for an integer variable is rejected, and so is a value outside the bounds of its variable. A bit must be `0` or `1` (or `0.0` and `1.0`, within the same `1e-9` as an integer): `2`, `-1` or `0.5` is rejected. JSON `true` and `false` are not numbers: the body cannot be read as a result, and the master answers `400`, so send bits as `0` and `1`.

The master validates the whole body before writing anything into the solution. It rejects with `422`: a wrong number of objectives or constraints, any `null`, `NaN`, `Infinity` or `-Infinity`, a `variables` vector whose length differs from the solution's (which counts the bits of its binary variables), a non-integral value for an integer variable, a value other than 0 or 1 for a bit (`variables[5] = 2 is not a bit (0 or 1) but its variable is binary`), and a value outside the bounds of its variable. Bounds are those of an `IntegerSolution` or `DoubleSolution`, or of such segments of a composite (other solution types declare none); they are inclusive and checked without tolerance, so a repair must clip exactly to them: a value computed as `lb + (ub - lb) * x` can land one ulp outside and be rejected. The body of the `422` (and of the `400`, `413` and `415`) is `{"taskId": 42, "reason": "objectives[1] is not finite: NaN"}`, or for instance `"variables[2] = 3.0 is outside the bounds [-2.5, 2.5] of its variable"`. A valid result is written into the solution only after the master has taken the task out of flight, so two reports of the same task never write into it at once.

A rejected result is treated exactly like `POST /error`: it counts as a failed evaluation, the task goes back to the pending queue and the same solution will be evaluated again by whichever worker claims it. As with `POST /error` (section 2.4), a `422` sent by a worker that no longer holds the task (another worker has it now) is answered but changes nothing. The other requests Spring rejects before the handler runs, such as a body that is not JSON (`400`), a wrong `Content-Type` (`415`) or a body above the size limit (`413`), count as a failed evaluation whoever sent them, because the master cannot read the `workerId` of a body it has not decoded.

**After a stop or the end of the run.** Once a stop has been requested or, with the bundled algorithms, the algorithm has ended its run, the master needs no more results (`AbstractMaster.needsNoMoreResults()`), and no failure counts: the task of a rejected result leaves flight (unless another worker holds it, as above) without being requeued or discarded, as that of a result refused with `404`. A result that fails validation then gets `404` like any late result, not `422`; a `400`, `413` or `415` keeps its status, and counts nothing either.

**Failure limit.** After `AbstractMaster.DEFAULT_MAX_TASK_FAILURES` (3) failed evaluations, or the number set with `setMaxTaskFailures(int)` on the algorithm, the master discards the task instead of requeueing it: the task is never dispatched again, it is counted in `discardedTasks` of `GET /api/v1/status` (section 8), and the master logs it at ERROR level with its decision vector (the first 50 values of a longer one):

```
[task-42] Failed evaluation 1 of 3 — requeued
[task-42] Failed evaluation 3 of 3 — discarded; its variables were [0.25, -1.5, 3.0]
```

A failed evaluation is a `POST /error`, a `422`, `400`, `413` or `415` answer to a result, or a task the master cannot serialize for `GET /tasks/next` (its `500`). Tasks the watchdog requeues because their worker went silent do not count (section 7.4), nor do tasks requeued because their worker asked for another one (section 2.2), so a task whose evaluation kills its worker (out of memory, a crash, a job memory limit) is still retried without limit. `setMaxTaskFailures` can be called at any time and applies from the next failure on, also to tasks that have already failed; a large value restores the unbounded retries of jdisrest 1.1, which had no limit. A steady-state algorithm simply loses a discarded offspring; a generational one receives a generation with fewer than `populationSize` results (section 7.6). If every result fails for the same reason (for example, workers evaluating another problem, with another number of objectives, get `422` on every result), every task ends up discarded and a run with an evaluation budget never finishes: watch `discardedTasks`.

An evaluator that produces `NaN` for some inputs must still map it to a finite penalty itself — the master has no way to choose one, and otherwise each such solution costs `DEFAULT_MAX_TASK_FAILURES` wasted evaluations and is lost to the search. Note that Python's `json.dumps` emits `NaN` as a bare token (invalid JSON, answered with `400`) and MATLAB's `jsonencode` turns `NaN` into `null` (answered with `422`); the bundled Python client validates finiteness before sending and reports the problem through `/error` instead. Its command-line worker (section 4.2) can apply the penalty: `--non-finite-penalty X`, or `FunctionEvaluator(function, non_finite_penalty=X)` from Python, gives `X` to every objective of a result whose objectives are not all finite, and logs a warning. It is opt-in and has no default, because no value is safe for every problem: choose one worse than any valid objective.

> The 404 is not a critical error: the task was requeued, or the run is over. The worker should log a warning and continue. The 400, 413, 415 and 422 are not network errors either: log the reason and move on to the next task. Both bundled workers treat a `2xx`, `404`, `400`, `413`, `415` or `422` answer to `/result` or `/error` as the answer of a live master, and count anything else (a `5xx`, another `4xx`, a network error) towards giving the master up as lost (section 4).

### 2.4 `POST /api/v1/tasks/{taskId}/error`

Reports an evaluation failure (the worker hit an exception while evaluating). Makes the master requeue the task immediately instead of waiting for the watchdog, or discard it once it has reached the failure limit (section 2.3). After a stop or, with the bundled algorithms, once the algorithm has ended its run, the report counts nothing: the task leaves flight, and is neither requeued nor discarded (section 2.3).

```
POST http://<master>:<port>/api/v1/tasks/42/error
Content-Type: application/json

{ "workerId": "worker-py-01", "errorMessage": "ZeroDivisionError: ..." }

Response: 200 OK  (no body), also when the task is no longer in flight, or the report is
                  ignored or counts nothing
```

Only the worker that holds the task can fail it. A report from a worker that no longer holds it (the watchdog took the task away, or the worker asked for another one, and another worker has it now) is logged as `[task-42] Failure report from w-07 ignored — the task is now held by w-12` and changes nothing, so it cannot take the task away from its new holder or count against its evaluation. A report without `workerId`, or for a task that no registered worker holds, counts.

`errorMessage` is free text for the master's log. The bundled workers send the exception type with its message: the Python client as `Type: message` (`ZeroDivisionError: division by zero`), `RestWorker` as Java's `toString()` of the exception (`java.lang.ArithmeticException: / by zero`). For a task or a result they cannot use they send the reason, such as `objectives[0] is not finite: NaN` (with the Python client, the reason of a `ValueError`, so `ValueError: objectives[0] is not finite: nan`).

---

## 3. Defining a problem

A problem defines **how many variables** a solution has, their **bounds**, and optionally how to **evaluate** it. There are two strategies:

### Strategy A: evaluation on the master (pure Java)

The master evaluates the function directly. Workers only implement the basic REST protocol. Useful for tests, benchmarks, or cheap problems.

```java
package es.unex.example;

import org.uma.jmetal.problem.integerproblem.impl.AbstractIntegerProblem;
import org.uma.jmetal.solution.integersolution.IntegerSolution;
import java.util.Collections;

public class SphereProblem extends AbstractIntegerProblem {

    public SphereProblem(int numberOfVariables) {
        numberOfObjectives(1);
        numberOfConstraints(0);
        name("Sphere");
        variableBounds(
            Collections.nCopies(numberOfVariables, -100),
            Collections.nCopies(numberOfVariables, 100)
        );
    }

    @Override
    public IntegerSolution evaluate(IntegerSolution solution) {
        double f = 0;
        for (int x : solution.variables()) f += x * x;
        solution.objectives()[0] = f;
        return solution;
    }
}
```

> For multi-objective: `numberOfObjectives(2)` and fill in `solution.objectives()[0]` and `[1]`.

### Strategy B: evaluation on the worker (external problem)

If the objective function is expensive or lives outside Java (a Python simulator, MATLAB code, a trained model, …), the Java problem only defines variables and bounds; evaluation happens on the workers.

```java
package es.unex.example;

import org.uma.jmetal.problem.integerproblem.impl.AbstractIntegerProblem;
import org.uma.jmetal.solution.integersolution.IntegerSolution;
import java.util.Collections;

public class MyExternalProblem extends AbstractIntegerProblem {

    public MyExternalProblem(int nVars, int lb, int ub) {
        numberOfObjectives(2);
        numberOfConstraints(0);
        name("MyExternalProblem");
        variableBounds(Collections.nCopies(nVars, lb), Collections.nCopies(nVars, ub));
    }

    @Override
    public IntegerSolution evaluate(IntegerSolution solution) {
        // Never called in distributed mode: the master writes the
        // objectives a worker returns into the solution.
        throw new UnsupportedOperationException(
            "Distributed evaluation — call from a worker");
    }
}
```

### Encodings and their operators

Under either strategy, jdisrest accepts four kinds of solution: `IntegerSolution` (`AbstractIntegerProblem`), `DoubleSolution` (`AbstractDoubleProblem`), `BinarySolution` (`AbstractBinaryProblem`) and `CompositeSolution` whose segments are any mix of the three. The real-coded version of the `SphereProblem` of Strategy A:

```java
package es.unex.example;

import org.uma.jmetal.problem.doubleproblem.impl.AbstractDoubleProblem;
import org.uma.jmetal.solution.doublesolution.DoubleSolution;
import java.util.Collections;

public class SphereRealProblem extends AbstractDoubleProblem {

    public SphereRealProblem(int numberOfVariables) {
        numberOfObjectives(1);
        numberOfConstraints(0);
        name("SphereReal");
        variableBounds(
            Collections.nCopies(numberOfVariables, -5.12),
            Collections.nCopies(numberOfVariables, 5.12)
        );
    }

    @Override
    public DoubleSolution evaluate(DoubleSolution solution) {
        double f = 0;
        for (double x : solution.variables()) f += x * x;
        solution.objectives()[0] = f;
        return solution;
    }
}
```

The workers receive its variables as JSON floats and the task payload carries `"encoding": "double"` (section 2.2). Operators must match the encoding: jMetal's `SBXCrossover` + `PolynomialMutation` (or the variants in `es.unex.jdisrest.operator`) for `DoubleSolution`, and `IntegerSBXCrossover` + `IntegerPolynomialMutation` from `es.unex.jdisrest.operator` (or its `IntegerBLXCrossover`, `IntegerSimpleRandomMutation` and `IntegerGaussianMutation`) for `IntegerSolution`. Check the imports: jMetal 7.1 has an `IntegerSBXCrossover`, an `IntegerPolynomialMutation` and an `IntegerSimpleRandomMutation` too, with the same constructors, which compile in their place but turn each new value into an `int` with a cast. The cast truncates toward zero, so the values they produce are about half a unit too low on average (too high for negative values), and a variable in [0, 1] drifts to 0: their mutations never turn a 0 into a 1, and their crossover turns the parents 0 and 1 into two 0s whenever it crosses them (section 5, [Extra operators](#extra-operators)). For variables with only a few values, such as 0/1, prefer `IntegerSimpleRandomMutation`: a polynomial step is a fraction of the range, so at the default distribution index of 20 it seldom reaches the next value.

A binary problem gives the length of each variable, and the lengths may differ. Here, as in jMetal's `OneZeroMax`, one objective rewards the bits set and the other the bits clear, over three variables of 12, 4 and 4 bits:

```java
package es.unex.example;

import org.uma.jmetal.problem.binaryproblem.impl.AbstractBinaryProblem;
import org.uma.jmetal.solution.binarysolution.BinarySolution;
import org.uma.jmetal.util.binarySet.BinarySet;
import java.util.List;

public class BitCountProblem extends AbstractBinaryProblem {

    private static final List<Integer> BITS = List.of(12, 4, 4);

    @Override public int numberOfVariables()                 { return BITS.size(); }
    @Override public int numberOfObjectives()                { return 2; }
    @Override public int numberOfConstraints()               { return 0; }
    @Override public String name()                           { return "BitCount"; }
    @Override public List<Integer> numberOfBitsPerVariable() { return BITS; }

    @Override
    public BinarySolution evaluate(BinarySolution solution) {
        int ones = 0;
        for (BinarySet bits : solution.variables()) ones += bits.cardinality();   // a BinarySet is a BitSet
        solution.objectives()[0] = -ones;                                       // jMetal minimizes
        solution.objectives()[1] = -(solution.totalNumberOfBits() - ones);
        return solution;
    }
}
```

The workers receive its 20 bits as `0` and `1`, bit 0 of the first variable first, with `"encoding": "binary"` and `"bitsPerVariable": [12, 4, 4]` (section 2.2). Its operators are jMetal's: `SinglePointCrossover`, which cuts the bits of the whole solution at one position, inside a variable or between two, `HUXCrossover`, `UniformCrossover`, and `BitFlipMutation`, whose probability applies to each bit, so `1.0 / problem.totalNumberOfBits()` flips one bit per solution on average. jMetal's `NPointCrossover` and `TwoPointCrossover` need numeric variables. The length of a variable is the one it was created with (`getBinarySetLength()`), and a variable of no bits is rejected (section 7.7).

| Encoding | Crossovers | Mutations |
|---|---|---|
| real (`DoubleSolution`) | jMetal's `SBXCrossover`, `BLXAlphaCrossover`, `LaplaceCrossover`, `ArithmeticCrossover`, `WholeArithmeticCrossover`; `DoubleNPointCrossover` | jMetal's `PolynomialMutation`, `LinkedPolynomialMutation`, `UniformMutation`, `SimpleRandomMutation`, `LevyFlightMutation`; `PolynomialMutationRandomProbability`, `RandomMutationWithRandomProbability`, `LevyFlightMutationRandomStepSize` |
| integer (`IntegerSolution`) | `IntegerSBXCrossover`, `IntegerBLXCrossover` | `IntegerPolynomialMutation`, `IntegerSimpleRandomMutation`, `IntegerGaussianMutation` |
| binary (`BinarySolution`) | jMetal's `SinglePointCrossover`, `HUXCrossover`, `UniformCrossover` | jMetal's `BitFlipMutation` |
| composite (`CompositeSolution`) | `SafeCompositeCrossover` of one crossover per segment | jMetal's `CompositeMutation` of one mutation per segment |

The classes not marked as jMetal's are in `es.unex.jdisrest.operator` (section 5, [Extra operators](#extra-operators)). The configuration files of section 5 name most of them, per segment of a composite ([Configuration files and the launcher](#configuration-files-and-the-launcher)).

### Warm-start

The algorithm invokes `createInitialPopulationFromFile(n)` instead of jMetal's random initialization when **two** conditions are met: `iVAR.csv` exists in the working directory **and** the problem implements `es.unex.jdisrest.distributed.WarmStartCapable<S>`. If `iVAR.csv` exists but the problem does not implement the interface, a warning is logged and random initialization is used. The problem reads the file itself, and `WarmStart.initialPopulation` reads it for any problem whose file holds rows like those of the `VAR` traces:

```java
import es.unex.jdisrest.distributed.WarmStart;
import es.unex.jdisrest.distributed.WarmStartCapable;
import java.util.List;
// ... and the imports of Strategy B

public class MyExternalProblem extends AbstractIntegerProblem implements WarmStartCapable<IntegerSolution> {
    // ... constructor and evaluate as in Strategy B ...

    @Override
    public List<IntegerSolution> createInitialPopulationFromFile(int populationSize) {
        return WarmStart.initialPopulation(this, populationSize);
    }
}
```

`initialPopulation` reads the first `n` rows of `iVAR.csv` with `es.unex.jdisrest.util.TraceReader`, each into a new `createSolution()` of the problem, and completes a shorter file with more new solutions, logging how many rows the file held (`iVAR.csv holds 37 of the 100 solutions requested — random solutions complete them`); the rows after the first `n` are neither read nor checked. A row holds one solution as the `VAR` traces write it (section 7.7): one token per jMetal variable, in their order and segment after segment for a composite, separated by commas, whitespace or both. The text from the first `,[` on, the objectives and the constraints of a composite row, is ignored, and so are blank lines. The `VAR.csv` of a run, or one of its `aVAR_<n>.csv` or `VAR_<n>.csv` snapshots, copied to `iVAR.csv`, therefore starts another run of the same problem from the solutions that one reached.

| Solution | A row of `iVAR.csv` |
|---|---|
| `DoubleSolution` | `0.25,1.0E-5,-3.5`: decimal numbers of finite value; an integer is a real too |
| `IntegerSolution` | `3,-7,0`: integers, or reals within 1e-9 of one (`3.0`), as on the wire |
| `BinarySolution` | `101,00110`: one bit string per variable, bit 0 first, with as many bits as the variable has; never one value per bit, as the wire sends them |
| `CompositeSolution` | `3 -7 0.25 101 00110`, or the trace row `3 -7 0.25 101 00110,[1.0  2.0],[0.0]` |

Each value is checked as a repaired variable is (section 2.3): against the bounds of its variable, and against the tolerance of the wire for an integer one. The file is all or nothing. If a row it reads does not fit a solution of the problem, `initialPopulation` logs a warning with the line and the reason, such as `Warm-start file rejected as a whole: iVAR.csv line 3: segment 2: variables[1] = 0110 has 4 bits but its variable has 5` (the position counts from 0 the variables of a flat solution, or of the segment the message names, as the messages of the trace writer do), and returns `null`, as it does for a file it cannot read or that has no row. The run then starts from random solutions, and the file is neither reported as loaded nor copied into the traces: a file written for another problem, the usual cause, must not seed part of a run. Reading a row draws the random numbers of the `createSolution()` it is read into, whose objectives and constraints are not read, since the run evaluates its initial solutions. A rejected file has therefore already drawn those of the rows before the bad one, and a seeded run then draws differently from the same run without the file.

The warm start works in the local NSGA-II and in every steady-state algorithm, which build their initial solutions with `createInitialSolutions(count)` of `SteadyStateEvolutionaryAlgorithm`: NSGA-II and SMS-EMOA, which keep its `createInitialTasks()` and ask for `populationSize` solutions; MOEA/D, which asks for `populationSize` and gives solution `i` to subproblem `i` (`i` modulo `populationSize` for a longer list), replacing a solution that duplicates an earlier one by a random one; and PAES, which asks for a single one and starts from the first solution it gets (from a random one if the list is empty). `n` is therefore not always the population size. If the problem returns another number of solutions, the master logs `Initial population from iVAR.csv has size 80 instead of the 100 requested — starting from it as it is` and uses the list as it is (the steady-state algorithms create the missing solutions later as ordinary tasks), except the local NSGA-II, which tops a short list up with random solutions and drops the surplus of a long one, so that its evaluation count and trace names stay exact; if it returns `null`, the run starts from random solutions. The master logs `Initial population loaded from iVAR.csv file` once the problem has returned its population, after anything the problem logged while reading the file, and not when it returns `null`.

When a run uses the warm start and has a traces folder, `iVAR.csv` is copied into it, replacing an older copy, so that the traces record the file the run was given. The copy is the file the problem was asked to read, not necessarily the population it built: `createInitialPopulationFromFile` takes no path and decides by itself how many rows to use, so it must read `WarmStart.FILE` (`iVAR.csv` in the working directory), the file whose presence enabled the warm start and the one copied. A failed copy is logged as a warning and the run goes on. `es.unex.jdisrest.distributed.WarmStart` holds this logic for both the distributed algorithms and the local NSGA-II.

**Given solutions.** A program that holds the initial solutions, such as the result of an earlier run or designs it built, gives them to a steady-state algorithm with `setInitialSolutions(solutions)` before `run()`. `createInitialSolutions(count)` then returns copies of all of them, however many `count` asks for, and does not read `iVAR.csv`, logging a warning if the file exists; the master logs `The run starts from the solutions given to it: 2 (the algorithm asks for 100)`, without the parenthesis when the two numbers agree. NSGA-II, SMS-EMOA and MOEA/D start from all of them, as from a warm start of that size, and PAES from the first. Every one is evaluated, whatever objectives it holds. Until the algorithm can mate (while the population of NSGA-II or SMS-EMOA holds two members or fewer, while that of MOEA/D is empty, until PAES has its first result), a task holds a child of two given solutions picked at random, crossed and mutated with the operators of the run, or a mutated copy of one for PAES, instead of a random solution, so that every solution the run evaluates descends from them; MOEA/D also replaces an initial solution that repeats an earlier one by such a child. A child that repeats a given solution or a member of the population is bred again, up to 1000 times, after which it is used with a warning. The lineage log (section 5) notes these children as offspring of the initial tasks. `setInitialSolutions` copies the solutions, so a later change to them does not reach the run, and rejects with `IllegalArgumentException`, changing nothing, an empty list, a `null` and a solution whose layout (the encoding and size of each segment, and the bits of each binary variable) or whose numbers of objectives or constraints differ from those of the problem's solutions; it does not check their values against the bounds. `null` returns to the usual start. The layout of the problem's solutions is read from one it creates, and the children draw the random numbers of the operators where random solutions drew those of `createSolution()`, so a seeded run draws differently from the same run without given solutions. A configuration file has no key for this, and the local NSGA-II has no counterpart: `iVAR.csv` remains the way to start a run from given solutions without code.

### Composite problems

For problems with heterogeneous segments (e.g. three independent sets of variables with different bounds, or an integer segment next to a real one), implement `Problem<CompositeSolution>` directly. Segments may be `IntegerSolution`, `DoubleSolution`, `BinarySolution` or any mix; the master flattens them in declaration order and tells the worker where each segment starts (`segmentSizes`, in values, so a binary segment counts its bits), how it is encoded (`segmentEncodings`) and how long its binary variables are (`bitsPerVariable`, section 2.2). `createSolution()` returns a `CompositeSolution` of one new solution per segment, each with the objectives and constraints of the problem; a binary segment is created with the length of each of its variables, at least one bit (section 7.7). An integer segment of three variables followed by a binary one of two variables, of 4 and 6 bits:

```java
@Override
public CompositeSolution createSolution() {
    int m = numberOfObjectives(), c = numberOfConstraints();
    return new CompositeSolution(List.of(
        new DefaultIntegerSolution(Collections.nCopies(3, Bounds.create(0, 10)), m, c),
        new DefaultBinarySolution(List.of(4, 6), m, c)));
}
```

Each segment takes the operators of its encoding: for these two, `new SafeCompositeCrossover(List.of(new IntegerSBXCrossover(0.9, 20.0), new SinglePointCrossover<>(0.9)))` and `new CompositeMutation(List.of(new IntegerPolynomialMutation(1.0 / 3, 20.0), new BitFlipMutation<>(1.0 / 10)))`, with a mutation probability of 1/n in each segment. jMetal provides `CompositeCrossover` and `CompositeMutation`, but `CompositeCrossover` can return children that share segments with their parents, which a mutation applied in place then corrupts. The defensive wrapper `es.unex.jdisrest.operator.SafeCompositeCrossover` copies the parents first; it takes the same constructor argument and fits wherever a `CrossoverOperator<CompositeSolution>` is expected, but it is not a subclass of `CompositeCrossover` (section 5, [Extra operators](#extra-operators)). A configuration file gives the operators of each segment under its name, and `ConfiguredMaster` runs such a problem from one (section 5, [Configuration files and the launcher](#configuration-files-and-the-launcher)): the segments take the names of their encodings (`integer`, `real`, `binary`, numbered when one repeats) unless the problem implements `es.unex.jdisrest.config.NamedSegments`, whose `segmentNames()` gives one name per segment.

**Frozen segments.** A program that optimizes some segments and keeps the values of the others builds the operators with `createCrossover(frozen)` and `createMutation(frozen)` of the configuration's `Variation` (`config.variation()`), which give each segment named in `frozen` jMetal's `NullCrossover` and `NullMutation`, and gives them to the algorithm instead of those of `createCrossover()` and `createMutation()`. Each child then takes the frozen segments unchanged from one of its parents, the first child from the first parent. A name that is not that of a segment, the single segment of a problem that is not composite and every segment at once are rejected with `IllegalArgumentException`. A `POST /api/v1/config` through `AlgorithmReconfiguration` builds the operators of the new file, without frozen segments. A configuration file has no key for this: a probability of 0 for the crossover and the mutation of a segment keeps it unchanged too, but still draws the random numbers of those operators. Every solution of a run started from given solutions (see Warm-start) keeps in its frozen segments the values of one of them, because the tasks that would hold random solutions until the algorithm can mate hold their children instead; a warm start from `iVAR.csv` still fills those tasks with random solutions, whose frozen segments are random too.

### Known optimum

A problem whose optimum is known and attainable, objective values that no solution improves and that some solution reaches, can end the run there. It implements `es.unex.jdisrest.distributed.KnownOptimum` and returns those values, one per objective and in their order, all minimized as in jMetal:

```java
public class MyProblem extends AbstractIntegerProblem implements KnownOptimum {
    @Override
    public double[] optimalObjectives() {
        return new double[] {0.0, 0.0};  // for instance, no requirement left unmet in either objective
    }
}
```

The steady-state algorithms (`SteadyStateEvolutionaryAlgorithm` and its subclasses) end the run once a result is feasible and each of its objectives is at most its optimal value plus 10^-9, as at their stopping criterion: the result is processed, the workers are told to stop, the final trace snapshot is written and `run()` returns the usual result. The master logs the optimum when it is created and the result that reaches it. The constructors read the values once, before they start the REST server, and throw `IllegalArgumentException` unless there is one finite value per objective. The generational masters and the local NSGA-II do not check them. A problem whose optimum is unknown, or not attainable, must not implement the interface: values that no solution reaches never end the run, and values that some solutions beat end it at the first of them.

---

## 4. Workers

A worker is any process that (1) sends heartbeats, (2) requests tasks, (3) evaluates, (4) returns the result. The examples below use `SphereProblem` (f(x)=Σxᵢ², minimize).

### 4.1 Java worker

For problems with a Java `evaluate()` (Strategy A), instantiating `RestWorker<S>` is enough:

```java
import es.unex.jdisrest.distributed.RestWorker;
import es.unex.example.SphereProblem;

public class SphereWorker {
    public static void main(String[] args) {
        if (args.length < 1) {
            System.err.println("Usage: SphereWorker <master-url> [worker-id]");
            System.exit(1);
        }
        String masterUrl = args[0];
        String workerId = args.length > 1 ? args[1] : null;   // null: a generated id

        var problem = new SphereProblem(10);
        try (var worker = new RestWorker<>(masterUrl, problem, workerId)) {
            worker.run();
        }
    }
}
```

`new RestWorker<>(masterUrl, problem)` generates the worker id (`worker-java-` and eight random hex characters); the three-argument constructor takes it, for instance a SLURM job and array index, and generates one for `null` or a blank id. It must be unique among the workers of the run (section 2.1); `getWorkerId()` returns it. A `null` or blank URL, or a `null` problem, is an `IllegalArgumentException`.

`RestWorker` automatically handles:
- A heartbeat thread every 15 s in parallel with evaluation. A heartbeat that fails (a network error, or an answer other than `2xx`) is retried after 5 s.
- Dead-master detection: 5 failed exchanges in a row in the main loop, or 3 failed heartbeats in a row, and the worker shuts down cleanly. A failed exchange is a network error or a timeout, an answer the protocol does not define for that call (a `5xx`, a `401`, ...) or a task without a usable `taskId`. A `GET /next` that the master took but has not answered within its 40 s is not one (section 2.2): the master is busy, so the worker asks again at once, and the count neither grows nor starts again; a connection that is refused or not made within 10 s is one; the worker waits 10 s after one. The count starts again only on a `204` or when the master answers the report of a task (`2xx`, `404`, `400`, `413`, `415` or `422` to its result or error), not when a task is merely handed out, so a master that serves tasks but fails every result stops the worker too.
- Timeouts derived from `es.unex.jdisrest.util.Timings`: `GET /next` waits for the long-poll plus 10 s (40 s), a heartbeat a third of the heartbeat interval (5 s); a result or error report waits 15 s and a connection 10 s.
- Any supported encoding. Before the received vector is written into `problem.createSolution()`, the layout the master announces (`segmentSizes`, `encoding`, `segmentEncodings`, `bitsPerVariable`, section 2.2) is compared with that solution's: a worker whose problem builds another kind of solution (other segment boundaries, a flat solution for a composite one, real variables for integer ones, binary variables of other lengths) reports the task through `POST /error` instead of evaluating misaligned values. The vector is then written through `SolutionVariables.apply()`, which splits composite solutions by segment and converts every value to the type of the destination variable; the bits of a binary variable go into a new `BinarySet` of the length the problem gives it, so `evaluate()` gets the `BinarySolution` it would get from a local run. The evaluation must keep that layout: one that replaces a variable with a `BinarySet` of another length is reported through `POST /error` (`the evaluation changed the layout of the solution: bitsPerVariable [3, 5] before it, [5, 3] after`), since the master would split the returned bits as before.
- Failed and unusable tasks. Once the task id is known, everything that keeps a task from being evaluated is reported through `POST /error`, so the master requeues the task at once (or discards it after the failure limit, section 2.3), and the worker moves on: an unreadable `variables` list, a layout mismatch, a vector that does not fit the solution, an exception from `createSolution()` or `evaluate()` (logged at ERROR with its stack trace), a layout changed by `evaluate()`, and a `NaN` or infinite objective, constraint or changed variable. After two or more failed tasks in a row (rejected results included), the worker waits 5 s before asking for the next one.
- Lamarckian repair: when `evaluate()` changes the decision variables, the result carries the whole new vector in `variables` (section 2.3), bits as `0` and `1`, and the master writes it into its solution if it lies within the bounds. When the variables are unchanged the field is left out.
- Rejected results (`400`, `413`, `415`, `422`) and results the master no longer expects (`404`): logged and skipped.
- `run()` runs once: a second call, a call from another thread while it runs, or a call after `close()` throws `IllegalStateException`. `close()` called from another thread stops a running loop at its next step, after the request in progress (at most the long-poll).

### 4.2 Python worker

The `jdisrest` package (installable with `pip install -e <path-to-jdisrest>/python`) provides the `Worker` class, which speaks the protocol as `RestWorker` does (the differences are listed below).

```python
from jdisrest import Worker, EvalResult

def evaluate(variables) -> EvalResult:
    # A list: ints for an integer-encoded problem, floats for a real-encoded one,
    # 0 and 1 (ints) for each bit of a binary variable; its layout below
    f = sum(x ** 2 for x in variables)
    return EvalResult(objectives=[float(f)])

# Option A: read the URL from .master-endpoint (the file must already exist)
Worker.from_endpoint(".master-endpoint").run(evaluate)

# Option B: direct URL
Worker("http://10.0.0.1:55000").run(evaluate)

# Option C: wait for .master-endpoint to appear (master and worker start at the same time)
Worker.wait_for_endpoint(".master-endpoint", timeout=300).run(evaluate)
```

For evaluators with expensive state (loading a model, initializing a simulator, etc.), use the `Evaluator` base class:

```python
from jdisrest import Worker, Evaluator, EvalResult

class MyEvaluator(Evaluator):
    def __init__(self, config_path):
        self.model = load_model(config_path)   # expensive, runs once

    def evaluate(self, variables):
        result = self.model.run(variables)
        return EvalResult(objectives=[-result.throughput])

Worker.from_endpoint().run(MyEvaluator("config.json"))
```

**The decision vector.** The evaluator receives the task's vector as a `jdisrest.DecisionVector`, a `list` subclass that also carries the layout of the payload (section 2.2) in read-only attributes, so code written for a list works unchanged. `encoding` is `"int"`, `"double"`, `"binary"` or `"mixed"` (`"int"` when the payload has none); `composite` says whether the payload has `segmentSizes`; `segment_sizes` gives the number of values of each segment (`(len(vector),)` for a flat vector), `segment_encodings` the encoding of each, and `bits_per_variable` the length of each binary variable in vector order (`()` without binary variables). `segments()` returns the values of each segment, and `binary_variables()` the bits of each binary variable, as plain lists:

| Problem | Values | Useful attributes and methods |
|---|---|---|
| Integer | `int` | `encoding == "int"` |
| Real | `float`, which round-trips bit for bit | `encoding == "double"` |
| Binary | the `int`s `0` and `1`, one per bit, not `bool`s, so numpy arrays and arithmetic behave as with integers | `bits_per_variable`, `binary_variables()` |
| Composite | the segments one after the other | `segments()`, `segment_encodings`, `bits_per_variable` |

```python
def evaluate(variables):
    # A composite of 3 integers and two binary variables of 4 and 6 bits:
    # segment_sizes (3, 10), segment_encodings ("int", "binary"), bits_per_variable (4, 6)
    integers, bits = variables.segments()
    first, second = variables.binary_variables()
    ...
```

The layout describes the vector as the master sent it, and changing the list in place does not change it. `variables.copy()` keeps it; `list(variables)`, `list.copy()` and slices give plain lists. The `str` and `repr` of the vector are those of the list, but `type(variables) is list` is false. A `DecisionVector` pickles with its layout, so it can be handed to a process pool, but it unpickles only where jdisrest 1.3 or later can be imported: hand `list(variables)` to a process that may lack it, such as a remote Dask or Ray worker or another environment. Before calling the evaluator, the worker checks that the layout fits the vector: `segmentSizes` add up to its length, `segmentEncodings` give one encoding per segment, and `bitsPerVariable` holds positive lengths that split the binary segments into whole variables. A task that fails these checks is reported through `/error` as an invalid payload (`invalid task payload: segmentSizes [2, 1] add up to 3, but variables has 4 values`). An encoding the worker does not know, which a newer master could send, is not refused: the evaluator gets its values as they are, `segmentSizes` and `bitsPerVariable` are then checked for their form only, not against the values, since a newer encoding could count something else in them (`segments()` and `binary_variables()` raise `ValueError` if they do not fit), and the worker logs a warning the first time it meets that encoding.

`run()` takes an `Evaluator`, any other object with an `evaluate(variables)` method, or a plain function; anything else raises `TypeError` before the worker connects. `evaluate()` may return:
- `EvalResult(objectives=[...], constraints=[...], variables=[...])`
- A `dict` (any mapping) with `objectives` / `constraints` / `variables` keys
- A scalar (treated as a single objective)
- A sequence of objectives: a list, a tuple or a numpy array
- Any object with an `.objectives` attribute (and optionally `.constraints` and `.variables`)

Before posting, the client converts objectives and constraints to plain floats (numpy scalars included) and checks that there is at least one objective and that every value is finite. A `NaN` or `inf` is reported to the master through `/error`, with the field and index in the message, so the task is requeued (or discarded after the failure limit, section 2.3) and the log points at the evaluator. Repaired `variables` keep their kind: Python ints are sent as JSON integers and floats as JSON floats, and they must lie within the bounds of their variables (section 2.3). At the positions of the binary variables, a `bool` or a `numpy.bool_` is sent as `0` or `1`, and so is a number within `1e-9` of 0 or 1; anything else is reported through `/error` (`ValueError: variables[5] = 2 is not a bit (0 or 1) but its variable is binary`). Anywhere else a `bool` is still refused, as in 1.2. Repaired variables must have the length of the task's vector, otherwise the result is reported through `/error` (`ValueError: variables has 7 values but the task has 8`) instead of being sent for the master to refuse with `422`; an empty list still means "keep the variables".

`run()` blocks until the run finishes, the master is lost or the worker is interrupted, and returns which: `"finished"` (the master answered `410`, because the run finished or was stopped; or, for a worker created from an endpoint file, the master stopped answering and the file is gone or names another master, because the master shut down), `"master-lost"` or `"interrupted"` (also `Worker.FINISHED`, `Worker.MASTER_LOST` and `Worker.INTERRUPTED`). The same `Worker` can run again once `run()` has returned, one run at a time: a second `run()` while one is in progress raises `RuntimeError`.

Failures are handled as in `RestWorker`. An evaluator exception is reported through `/error` as `Type: message`, and its traceback is logged. The master is given up as lost after 5 failed requests in a row (network errors, and answers the protocol does not define: a `5xx`, another `4xx`, a `2xx` other than `200` to a task request, or a task without an integer `taskId`; a task request that the master took but has not answered within `Worker.REQUEST_TIMEOUT`, 40 s, is not one, and the worker asks again at once, as `RestWorker` does) or 3 failed heartbeats in a row; the request count starts again only on a `204` or when the master answers the report of a task (`2xx`, `404`, `400`, `413`, `415` or `422`). Heartbeats go every 15 s on their own HTTP session; a failed one (a network error or an answer other than `2xx`) is logged as a warning and retried after 5 s. The differences from `RestWorker`:

- Back-off: from the second failed evaluation in a row, the Python worker waits before asking for the next task, 1 s and then twice as long after each further failure, at most 60 s (`Worker.EVAL_ERROR_DELAY`, `Worker.MAX_EVAL_ERROR_DELAY`); a successful evaluation resets it, and rejected results do not count, but repaired variables the worker refuses itself before sending them (a value that is not a bit, a vector of another length) are failed evaluations and do. `RestWorker` waits a fixed 5 s after two or more failed tasks in a row, rejected results included.
- A result that does not get through (a network error, or an answer outside the list above) is reported by the Python worker through `/error`, best-effort, as `result not delivered: <Type: message>`, which counts as a failed evaluation of the task if the master still has it in flight (a result that did arrive has taken it out). `RestWorker` sends nothing: the master requeues the task, without counting a failure, when the worker asks for its next one (section 2.2).
- A task whose `variables` are not a list of finite numbers is reported by both (`invalid task payload: <reason>` from Python), but the Python worker then waits 10 s without counting a failed request. A payload without an integer `taskId` (or a JSON `null`) counts as a failed request in both, so an endpoint that answers `200` with JSON to everything, such as a catch-all gateway, stops them as a lost master. A master of this version never sends either.
- The Python worker has no problem of its own to compare the layout of a task with: it only checks that the layout fits the vector, and hands both to the evaluator, which can check what it relies on (`--encoding` and `--variables` below). `RestWorker` compares the layout with the solutions of its problem and reports a task that does not match. An encoding they do not know is passed to the evaluator with a warning by the Python worker, and reported through `/error` by `RestWorker`, since no solution of its problem has it.

**Command-line worker.** When the evaluator is a plain function, no script is needed: `python -m jdisrest` (also installed as the `jdisrest-worker` command) imports it and runs a worker until the master finishes.

```bash
# /path/to/code/sphere.py:  def evaluate(variables): return sum(x ** 2 for x in variables)
python -m jdisrest --evaluator sphere:evaluate --code-dir /path/to/code \
    --endpoint /shared/run/.master-endpoint --timeout 300
```

`--evaluator MODULE:ATTR` names a function, an `Evaluator` subclass (instantiated without arguments) or an `Evaluator` instance, and `--code-dir` the folder `MODULE` is imported from. The function may also return a list or tuple of objectives. The worker connects to `--master URL` or, by default, waits up to `--timeout` seconds (300) for the endpoint file `--endpoint` (`.master-endpoint` in the current folder); a file that already exists is used at once, so delete a stale one before starting the master. `--worker-id`, `--variables N` (the values of the flat vector, one per bit of a binary variable) and `--objectives N` (counts checked on the worker), `--encoding` (`int`, `double`, `binary` or `mixed`, checked on the worker before the function is called, like `--variables`), `--non-finite-penalty X` (section 2.3) and `--log-level` complete the options. The function receives a copy of the task's `DecisionVector`, with its layout. SIGTERM stops the worker as Ctrl+C does. The exit status is 0 once the worker stops because the run finished or was stopped, or because it was interrupted; 3 when it gave the master up as lost, so a batch script can tell the two apart; 1 if the evaluator cannot be loaded or the endpoint file never appears; and 2 for bad options. A worker that is still evaluating when the master shuts down at the end of a run (section 5) only finds the master gone. The master deletes its `.master-endpoint` when it shuts down, while one that dies leaves it behind, so a worker started from the endpoint file exits with 0 if, when it gives the master up, that file is gone or names another master, and with 3 otherwise; `Worker.run()` returns `"finished"` instead of `"master-lost"` in the same case. A worker given `--master URL` cannot tell, and exits with 3 then too. The same pieces are available from Python (`load_function`, `FunctionEvaluator`, and `add_worker_arguments`, `configure_logging` and `run_worker`, which returns what `Worker.run()` returned, for a worker command line of your own); see [`python/README.md`](../python/README.md).

### 4.3 MATLAB worker

MATLAB R2016b+ can use the protocol directly with `matlab.net.http`. Skeleton:

```matlab
function sphere_worker(masterUrl, workerId)
% MATLAB worker skeleton for jdisrest.
%
% Usage:
%   sphere_worker('http://10.0.0.1:55000', 'worker-matlab-01')

    if nargin < 1, masterUrl = 'http://localhost:8080'; end
    if nargin < 2
        % Unique per worker (section 2.1): a time stamp would be shared by the
        % workers of a job array started in the same second.
        uuid = char(java.util.UUID.randomUUID());
        workerId = ['worker-matlab-' uuid(1:8)];
    end
    masterUrl = strip(masterUrl, 'right', '/');

    % Heartbeat every 15 s on a parallel timer
    hbTimer = timer('Period', 15, 'ExecutionMode', 'fixedRate', ...
                    'ErrorFcn', @(~,~) [], ...
                    'TimerFcn', @(~,~) send_heartbeat(masterUrl, workerId));
    start(hbTimer);

    MAX_ERRORS = 5; consecutiveErrors = 0;
    NEXT_TIMEOUT = 40;   % seconds; more than the master's 30 s long-poll (section 2.2)
    while true
        try
            t0 = tic;
            try
                [task, status] = request_next_task(masterUrl, workerId, NEXT_TIMEOUT);
            catch e
                % Refused or unreachable: an error. No answer in time: the master took
                % the request and is busy, not gone, so ask again without counting it.
                if toc(t0) < NEXT_TIMEOUT - 1, rethrow(e); end
                fprintf('[%s] No task within %d s: the master is busy, asking again.\n', ...
                        workerId, NEXT_TIMEOUT);
                continue
            end
            switch status
                case 204, consecutiveErrors = 0; pause(5); continue
                case 410, fprintf('[%s] Algorithm finished.\n', workerId); break
                case 200
                    taskId = task.taskId;
                    variables = double(task.variables);
                    t0 = tic;
                    objectives = sum(variables .^ 2);     % f(x) = Σxᵢ², one value per objective
                    elapsedMs = round(toc(t0) * 1000);
                    submit_result(masterUrl, workerId, taskId, objectives, elapsedMs);
                    consecutiveErrors = 0;                % the master answered the result
                otherwise
                    error('Unexpected HTTP status: %d', status);
            end
        catch e
            consecutiveErrors = consecutiveErrors + 1;
            if consecutiveErrors >= MAX_ERRORS
                fprintf('[%s] %d consecutive errors — aborting.\n', workerId, consecutiveErrors);
                break
            end
            pause(10);
        end
    end
    stop(hbTimer); delete(hbTimer);
end

function [task, statusCode] = request_next_task(masterUrl, workerId, timeout)
    import matlab.net.http.*, import matlab.net.*
    uri = URI([masterUrl '/api/v1/tasks/next?workerId=' workerId]);
    resp = RequestMessage('GET').send(uri, HTTPOptions('ResponseTimeout', timeout));
    statusCode = double(resp.StatusCode);
    task = []; if statusCode == 200, task = resp.Body.Data; end
end

function submit_result(masterUrl, workerId, taskId, objectives, elapsedMs)
    import matlab.net.http.*, import matlab.net.http.field.*, import matlab.net.*
    % num2cell forces a JSON array even for a single objective: jsonencode
    % would emit a bare scalar for a 1x1 double, and the master rejects it.
    payload = struct('workerId', workerId, 'objectives', {num2cell(objectives(:)')}, ...
                     'constraints', [], 'evaluationTimeMs', elapsedMs);
    uri = URI([masterUrl '/api/v1/tasks/' num2str(taskId) '/result']);
    req = RequestMessage('POST', ContentTypeField('application/json'), MessageBody(payload));
    resp = req.send(uri, HTTPOptions('ResponseTimeout', 15));
    code = double(resp.StatusCode);
    if code == 404
        % Requeued, or the run is over: the result is not needed.
        fprintf('[%s] task %d no longer expected by the master\n', workerId, taskId);
    elseif any(code == [400 413 415 422])
        % The master could not apply the result; it has requeued (or discarded) the
        % task, unless the run has been stopped or has ended.
        fprintf('[%s] task %d rejected: %s\n', workerId, taskId, resp.Body.Data.reason);
    elseif code ~= 200
        error('Unexpected HTTP status %d from POST /result', code);
    end
end

function send_heartbeat(masterUrl, workerId)
    import matlab.net.http.*, import matlab.net.*
    try
        address = char(java.net.InetAddress.getLocalHost().getHostAddress());
        uri = URI([masterUrl '/api/v1/workers/heartbeat' ...
                   '?workerId=' workerId '&address=' address]);
        RequestMessage('POST').send(uri, HTTPOptions('ResponseTimeout', 5));
    catch  % transient failures are non-fatal; the timer keeps running
    end
end
```

Run:

```matlab
>> sphere_worker('http://10.0.0.1:55000', 'worker-matlab-01')
```

Or as a non-interactive script:

```bash
matlab -nodisplay -nosplash -r "sphere_worker('http://10.0.0.1:55000','worker-matlab-01'); exit"
```

`double(task.variables)` works for every encoding: `jsondecode` already delivers integers, reals and bits as doubles, and `logical(x(i:j))` turns the bits of a binary variable into a mask (section 2.2 shows how to find where each variable starts). Send repaired bits back as numbers, `double(mask)`: `jsonencode` writes a logical array as `true` and `false`, which the master refuses with `400`. Two things to watch: `jsonencode` turns `NaN` into `null`, which the master rejects with `422` (map non-finite objectives to a finite penalty before `submit_result`), and a `422`, `400`, `413` or `415` response means the task was requeued, or discarded after the failure limit (neither after a stop or the end of the run, section 2.3): `submit_result` above logs the reason and returns, so the loop continues with the next task instead of counting it as a connection error. The error count starts again after a `204` or an answered result, not when a task arrives, as in the bundled workers (section 4.1). A task request that gets no answer within its 40 s is not counted at all, also as in the bundled workers: the master has taken it and is busy (section 2.2). The skeleton tells that case apart by the time the request took, since a refused connection fails at once and one that cannot be made fails at the 10 s connect timeout of `HTTPOptions`. The worker id must be unique among the workers of the run (section 2.1); the default above is a random one.

---

## 5. Master: wiring the algorithm

A minimal master:

```java
import es.unex.jdisrest.distributed.algorithms.steadystate.NSGAII;
import es.unex.jdisrest.distributed.rest.MasterFacade;
import es.unex.jdisrest.operator.IntegerPolynomialMutation;     // not jMetal's class of the same name
import es.unex.jdisrest.operator.IntegerSBXCrossover;           // not jMetal's class of the same name
import org.uma.jmetal.component.catalogue.common.termination.impl.TerminationByEvaluations;
import es.unex.example.SphereProblem;

public class SphereMaster {
    public static void main(String[] args) {
        var problem     = new SphereProblem(10);
        var crossover   = new IntegerSBXCrossover(0.9, 20.0);
        var mutation    = new IntegerPolynomialMutation(1.0 / 10, 20.0);
        var termination = new TerminationByEvaluations(5000);

        var algo = new NSGAII<>(
            "10.0.0.1", 8080,       // the address the workers use to reach this machine
            problem, /*popSize=*/ 50,
            crossover, mutation, termination,
            /*tracesFolder=*/ null);

        MasterFacade.init(5000, /*statusFileIntervalSec=*/ 30);
        try {
            algo.run();
            algo.getResult().forEach(s ->
                System.out.println("f=" + s.objectives()[0] + "  vars=" + s.variables()));
        } finally {
            algo.shutdown();        // closes the REST server, so the JVM can exit
        }
    }
}
```

The constructor starts the REST server and returns once it accepts connections. The server always listens on every interface of the machine; the host is only the address written to `.master-endpoint` for the workers, so it must be one they can reach. A blank host, `0.0.0.0` or `::` cannot be: the master advertises instead the address of this machine's default route (or, without one, the address of its host name, or that of a network interface when the host name resolves to a loopback address such as the `127.0.1.1` of Debian and Ubuntu) and logs a warning, so pass the address or name the workers should use. Port `0` takes a free port, which is the one advertised. If the server cannot start, for instance because the port is in use, the constructor throws `IllegalStateException` (`Could not start the REST server on port 8080 — <cause>`, where the operating system words the cause, such as `Address already in use`) and writes no `.master-endpoint`.

`MasterFacade.init(maxEvals, statusFileIntervalSec)` starts the periodic `status.json` writer and records the start time for progress/ETA computation. Call it right before `algo.run()`. To change the failure limit of section 2.3, call `algo.setMaxTaskFailures(n)` before `run()` as well.

**Shutting down.** `algo.shutdown()` ends the master once its result has been written: it stops the run if it is still going (as `POST /api/v1/stop` does), deletes the `.master-endpoint` it wrote (unless another master has replaced the file since), closes the REST server at once (requests being served are cut off, and the workers get connection errors and stop, section 4), and makes the `status.json` writer write a last snapshot, with `"finished": true`, and stop. It takes about 2 s, a few seconds more while requests such as the long-polls of idle workers are still open (they are cut off without an error in the log), and further calls do nothing. Without it the REST server keeps the JVM alive after `main` returns, which is why programs written for jdisrest 1.1 end with `System.exit`; they still work, but leave `.master-endpoint` behind and `status.json` at its last periodic write. Call it from the program's own thread, not from a REST handler (such as `onTaskDiscarded`). A master cannot be restarted.

**One master at a time.** The REST servers of a JVM reach their master through a static facade (`MasterFacade`), so a JVM serves one master at a time. While a master has not been shut down, the constructor of another one, of any kind and on any port, throws `IllegalStateException` before it starts a server: `Another master is still active in this JVM: <class> serving <url>. The REST layer serves one master at a time: call shutdown() on that master before creating another, or run each master in a JVM of its own.` Once `shutdown()` has returned, another master can be built in the same JVM, for instance to run several algorithms one after another: it takes the place of the first, says so with a warning (`This JVM already ran a master (<class> serving <url>), which has been shut down; this master takes its place in the REST layer, with counters and status.json of its own`), and the facade forgets the first run, its counters, budget, start time, `status.json` writer and configuration handler. Call `MasterFacade.init` again for the new run, and `MasterFacade.setConfigurationHandler` if it has one. The workers of the first run stop after a few failed requests (section 4); until then, a new master on the same port would serve them, and they would evaluate its tasks with the problem of the first run, so give it another port (`0` picks a free one) unless both runs solve the same problem. A master whose constructor throws after the REST server has started, in a subclass of your own, keeps the REST layer, and its server, until the JVM ends, since nothing can shut it down: check the arguments before calling `super`. Up to jdisrest 1.3.0 a second master only logged a warning, and the facade could keep serving the first one: a generational master built after a steady-state one sent its workers away with `410` and waited forever for its first generation.

**Server settings.** The `.master-endpoint` file (`AbstractMaster.ENDPOINT_FILE_NAME`, `{"host":"10.0.0.1","port":8080,"url":"http://10.0.0.1:8080"}`, with an IPv6 address in brackets in the `url`) and `status.json` go to the folder named by the system property `jdisrest.dataPath` (the working directory by default), which is created if it does not exist. The REST server starts with these Spring properties as defaults:

| Property | Default | Why |
|---|---|---|
| `server.address` | `0.0.0.0` | listen on every interface |
| `spring.main.banner-mode` | `off` | |
| `spring.http.codecs.max-in-memory-size` | `16MB` (16 MiB, `AbstractMaster.DEFAULT_MAX_REQUEST_SIZE`) | the largest request body; a larger result gets `413` (section 2.3). Spring's own 256 KiB refused large Lamarckian results every time |
| `server.shutdown` | `immediate` | `shutdown()` cuts off long-polls nobody needs instead of waiting for them |

A `-D` system property (`-Dspring.http.codecs.max-in-memory-size=64MB`), an environment variable or an `application.properties` file on the class path overrides any of them, and sets any other Spring property. `server.port` always comes from the constructor.

For a problem of any encoding, `es.unex.jdisrest.config.ConfiguredMaster` runs NSGA-II, PAES, MOEA/D or SMS-EMOA from a configuration file without a `main` of your own (see [Configuration files and the launcher](#configuration-files-and-the-launcher)).

### Available algorithms

- `es.unex.jdisrest.distributed.algorithms.steadystate.NSGAII` — tournament + ranking/crowding.
- `es.unex.jdisrest.distributed.algorithms.steadystate.MOEAD` — weight-based decomposition. The weight vectors come from `MOEADWeights` (spread for any population size, or the Das–Dennis lattice), unlike jMetal and Evolver, which read those of three or more objectives from files that exist for a few sizes only. The aggregation, with the ideal and nadir points and the optional normalization, is `MOEADAggregation`. Both are Spring-free and tested (see below).
- `es.unex.jdisrest.distributed.algorithms.steadystate.SMSEMOA` — hypervolume. The population plus the newcomer is ranked with constraint-aware dominance, and the member of the last front with the smallest hypervolume contribution leaves, measured in the fixed box between an ideal and a reference point or, without them, with jMetal's PISA hypervolume (see [SMS-EMOA](#sms-emoa)). An offspring identical to a population member is discarded on arrival (it still counts as an evaluation and enters the archive).
- `es.unex.jdisrest.distributed.algorithms.steadystate.PAES` — (1+1) evolution strategy with a bounded density archive; mutation only (see below).
- `es.unex.jdisrest.local.algorithms.NSGAII` — sequential local variant (no REST), useful for debugging small problems or measuring distribution overhead. Its Python evaluators are `PythonProcessEvaluator` / `PythonSolutionListEvaluator` from the `es.unex.jdisrest.local` package ([Local mode](#local-mode)).

The four steady-state algorithms share `SteadyStateEvolutionaryAlgorithm`. `getResult()` returns the feasible solutions of the result archive, at most `populationSize` (for PAES, see below), and an empty list when there is none, also for a run stopped before its first result. `observable()` is jMetal's `Observable` of the progress attributes (`EVALUATIONS`, `POPULATION`, `COMPUTING_TIME`), notified once the run starts and after every processed result, for jMetal observers such as a progress log or a live chart: register them before `run()`. They run on the algorithm thread, so they may read the population but must not change it, and a slow observer slows the processing of results. A crossover may return one child: a second pair of parents, selected independently, is then mated for the second offspring of a task, which would otherwise be a copy of the first that only the mutation may tell apart; one that returns none makes task creation fail with `IllegalStateException`. The external archive keeps its own copies of the results, never the population's solutions.

The stopping criterion is checked after every processed result and before every task creation, on the progress attributes. jMetal's `TerminationByComputingTime` therefore fires only when a result arrives, and `TerminationByQualityIndicator` cannot be used: it requires a non-empty population, and the first check comes before any result has arrived.

### PAES

PAES (Pareto Archived Evolution Strategy) keeps a single current solution and creates offspring by mutation only, so it takes no crossover. A bounded archive is both the result and a density estimator: an offspring that dominates the current solution replaces it, a dominated one is discarded, and when neither dominates the other, the offspring enters the archive (if the archive accepts it) and replaces the current solution only if the archive is full and the offspring lies in a less crowded region. These are the rules of jMetal 7.5's `PAESSelection` and `PAESReplacement`, on which the configurable PAES of Evolver is built, ported to `PAESState` because jdisrest uses jMetal 7.1. They differ from the original PAES of Knowles and Corne, and from jMetal 7.1's own `PAES`, which compare densities on every mutually non-dominated offspring and use an adaptive grid; that archive is `new GenericBoundedArchive<>(archiveSize, new GridDensityEstimator<>(bisections, problem.numberOfObjectives()))`, which the second constructor below accepts. A real-coded master with the default settings:

```java
var problem = new ZDT1();                                    // org.uma.jmetal.problem.multiobjective.zdt
var mutation = new PolynomialMutation(1.0 / problem.numberOfVariables(), 20.0);

var algo = new PAES<>(
    "10.0.0.1", 8080,
    problem, /*archiveSize=*/ 100,
    mutation, new TerminationByEvaluations(25000),
    /*tracesFolder=*/ null);
```

The archive is a `CrowdingDistanceArchive` of 100 solutions with constraint-aware dominance, the current solution is always the parent, and `getResult()` returns the feasible members of the PAES archive. The second constructor makes every setting explicit:

```java
var algo = new PAES<>(
    "10.0.0.1", 8080, problem,
    new KNNDistanceArchive<>(100, 3),         // any jMetal BoundedArchive: AngleArchive, SpatialSpreadDeviationArchive, …
    mutation,
    /*archiveSelectionProbability=*/ 0.2,     // mutate a random archive member instead of the current solution
    PAES.ResultSource.EXTERNAL_ARCHIVE,       // or PAES_ARCHIVE
    new TerminationByEvaluations(25000),
    /*tracesFolder=*/ null);
```

`EXTERNAL_ARCHIVE` returns the archive of every non-dominated solution evaluated, reduced to `archiveSize` solutions by distance-based subset selection, as the other algorithms do. Both constructors check their arguments (a `null`, a probability outside [0, 1], an empty archive) before the REST server starts.

How PAES runs on the steady-state master:

- Every worker that asks for work gets a mutated copy of the current solution (or, with probability `archiveSelectionProbability`, of an archive member), so several offspring of the same current solution can be under evaluation at once. Each result is compared with the current solution at the moment it arrives.
- The master starts from a single solution. Workers that ask for work before its result comes back receive random solutions or, in a run started from given solutions (section 3), mutated copies of them. No spare task is queued.
- An offspring identical to its parent (for example when no variable was mutated, which happens about 36% of the time with probability `1/n` and 30 variables) is mutated again instead of wasting an evaluation, up to 1000 times; then the clone is evaluated and a warning logged. The attempts run under the population lock, so a mutation that almost never changes anything slows down task creation for every worker.
- Dominance takes constraints into account (`DominanceWithConstraintsComparator`), as in the other algorithms, and so does the default archive. An archive prunes with its own comparator, though: `GenericBoundedArchive` and `KNNDistanceArchive` always use plain Pareto dominance, and so do `AngleArchive` and `CrowdingDistanceArchive` unless a comparator is passed to them. With such an archive an infeasible member that dominates in objective space keeps feasible solutions out of the archive, the current one included, so the result can end up smaller (`getResult()` still returns feasible solutions only). For constrained problems, use the default archive or pass a constraint-aware comparator.
- Warm start and given solutions (section 3) are asked for a single solution, and the run starts from the first one they give. Every `archiveSize` evaluations, and once more when the run ends (section 7.7), the traces write the external archive to `aVAR`/`aFUN` and the PAES archive to `VAR`/`FUN`, so a run that is killed keeps the set `getResult()` returns by default.
- `reconfigure(mutation, archiveSelectionProbability, resultSource)` changes those three settings while the run goes on (`POST /api/v1/config`, section 8); the archive and its size stay. `setVariation(null, mutation)` changes only the mutation, and rejects a crossover: PAES does not cross.

### MOEA/D

`MOEAD` has two constructors. The 13-argument one of earlier versions uses spread weights and no normalization; the 15-argument one adds the weight method and the normalization before the selection operator:

```java
var problem = new DTLZ2();                                   // org.uma.jmetal.problem.multiobjective.dtlz: 12 variables, 3 objectives
var algo = new MOEAD<>(
    "10.0.0.1", 8080, problem, /*populationSize=*/ 91,
    new SBXCrossover(0.9, 20.0),
    new PolynomialMutation(1.0 / problem.numberOfVariables(), 20.0),
    new TerminationByEvaluations(50000),
    /*T=*/ 20, /*delta=*/ 0.9, MOEAD.AggregationFunction.TCHEBYCHEFF,
    /*maxReplacedSolutions=*/ 2,
    MOEADWeights.Method.LATTICE, /*normalizeObjectives=*/ true,
    /*selectionOperator=*/ null,             // MOEA/D picks its parents itself
    /*tracesFolder=*/ "traces");
```

- **Weights** (`MOEADWeights`, one vector per subproblem). `SPREAD` takes any population size: it starts from the corners of the simplex (one objective each) and adds, one after another, the candidate farthest from the vectors already picked, among 50 candidates per vector (at least 20000) drawn uniformly on the simplex with a fixed seed, so every run gets the same vectors. It costs about 10 ms for 100 vectors, 0.2 s for 1000 and 5 s for 5000. `LATTICE` is the simplex lattice of Das and Dennis, which only exists for C(H+m−1, m−1) vectors with m objectives: any size for two objectives, 66, 78, 91, 105 or 120 for three (H = 10 to 14), 84, 120 or 165 for four (H = 6 to 8). With two objectives both give the evenly spread vectors (i/(N−1), 1−i/(N−1)), a single vector is the centre of the simplex, and with a single objective every vector is [1.0]. `MOEADWeights.check(method, numberOfObjectives, populationSize)` returns why a size does not fit (naming the two closest lattice sizes), or `null`. When there is a traces folder, the vectors are written to `weights.csv` in it, one line per subproblem in population order, as soon as the master is built.
- **Aggregation** (`MOEADAggregation`). The ideal point is the minimum of each objective over every result. The nadir point is the maximum over the non-dominated results, with the feasibility-first dominance of jMetal's `NonDominatedSolutionListArchive`: once a feasible solution has arrived, infeasible ones no longer count, however good their objectives. With `normalizeObjectives`, each objective f becomes (f − z\*) / (nadir − z\* + 10⁻⁶), as jMetal's `MOEADReplacement` does; without, f − z\*. Tchebycheff multiplies an objective whose weight is 0 by 10⁻⁴ instead of 0, as jMetal does, so that it still breaks ties; PBI uses θ = 5. With normalization PBI also divides its perpendicular distance by nadir − z\* + 10⁻⁶, where jMetal 7.1 leaves the 10⁻⁶ out. The set of non-dominated points behind the nadir is unbounded and is tracked even without normalization, so that `reconfigure` can switch it on during a run.
- **Population.** Once the population is full, member `k` is the current solution of subproblem `k`. Every task records the subproblem it was created for: initial task `i` is subproblem `i`, and an offspring belongs to the subproblem whose neighbourhood (or, with probability 1 − `delta`, the whole population) supplied its parents. While the population fills, a solution takes the slot of its subproblem when it is free, otherwise the nearest free one. Workers that ask for work before the first result has arrived, including more workers than subproblems, get random solutions or, in a run started from given solutions, children of them. The initial solutions come from `createInitialSolutions(populationSize)`, so the warm start and given solutions are used (section 3). Every random draw comes from `JMetalRandom`, so its seed covers MOEA/D too. `getResult()` returns the feasible solutions of the archive, at most `populationSize`, as the other algorithms do. Replacement compares aggregated objectives only, so it ignores constraints, and the selection operator passed to the constructor is not used.
- **Validation.** Every argument is checked before the REST server starts: the weight method against the problem's number of objectives (`IllegalArgumentException`), `T` in [1, `populationSize`], `maxReplacedSolutions` in [1, `T`], `delta` in [0, 1], and no `null` crossover, mutation, termination, aggregation or weight method.
- `reconfigure(crossover, mutation, neighborhoodSelectionProbability, maxReplacedSolutions, aggregation, normalizeObjectives)` changes those settings while the run goes on; the weights, the neighbourhoods and their size stay.

Changes for code written against jdisrest 1.1, which also apply to the 13-argument constructor:

- With three or more objectives the weights are the deterministic `SPREAD` vectors instead of unseeded random ones, so runs are reproducible but not comparable with runs of 1.1. With two objectives they are the same, and with a single subproblem the vector is the centre of the simplex instead of `NaN`.
- Tchebycheff weighs a zero weight by 10⁻⁴, which changes the two corner subproblems of every two-objective run.
- A `delta` outside [0, 1] and a `null` operator, termination or aggregation are rejected at construction, before the server starts.
- `weights.csv` is written, and the traces folder created, at construction.
- The protected fields `agg` and `idealPoint` are gone: the aggregation and both points live in the protected `aggregation` field (a `MOEADAggregation`), next to the new `weightMethod`. `lambda` is no longer allocated before `initWeightVectors()`, so an override must assign a new array.
- The warm start is honoured (1.1 always started from random solutions), and `iVAR.csv` is copied into the traces folder.
- `getResult()` returns only feasible solutions; 1.1 returned the archive as it was, infeasible members included.
- Every draw comes from `JMetalRandom` instead of an unseeded `java.util.Random`, so the stochastic stream of a run changes; the protected `random` field is deprecated and unused.
- Solutions fill the slot of their subproblem instead of arriving in order, the duplicate filter stays exact when one offspring replaces several neighbours, and a worker that asks before the first result gets a random solution instead of a `500`.

### SMS-EMOA

`SMSEMOA` has two constructors. The 8-argument one of earlier versions measures the hypervolume contributions with jMetal's PISA hypervolume; the 10-argument one takes an ideal and a reference point before the traces folder and measures them in the fixed box between the two:

```java
var problem = new ZDT1();                                    // org.uma.jmetal.problem.multiobjective.zdt: 30 variables, 2 objectives
var algo = new SMSEMOA<>(
    "10.0.0.1", 8080, problem, /*populationSize=*/ 100,
    new SBXCrossover(0.9, 20.0),
    new PolynomialMutation(1.0 / problem.numberOfVariables(), 20.0),
    new TerminationByEvaluations(25000),
    /*idealPoint=*/ new double[] {0, 0},
    /*referencePoint=*/ new double[] {1.1, 1.1},
    /*tracesFolder=*/ "traces");
```

- **Replacement.** The population plus the newcomer is ranked with constraint-aware dominance, every front but the last survives, and the member of the last front with the smallest contribution leaves: what the hypervolume of that front loses without it. A last front of a single member is that member.
- **The fixed box** (`HypervolumeSelection`). Each objective is normalized as (f − ideal) / (reference − ideal), so the ideal point becomes the origin and the reference point (1, ..., 1), and every objective weighs the same whatever its scale. The box does not move with the population, so the run optimizes the same hypervolume from start to end, the one `python/tools/watch_front.py` measures in the traces with `--ideal-point` and `--reference-point`. A member beyond the reference point in some objective has no hypervolume in the box: its contribution is minus the sum of how far its normalized objectives exceed 1, so such members leave before any member inside the box, the farthest first. A member on the boundary contributes 0, and an objective that is not a number, or is infinite, puts its member infinitely far. On a tie the last of the tied members, in the order of the front, leaves, and the others keep their order. The contributions inside the box are those of jMetal's `HypervolumeContribution2D` for two objectives and `WFGHypervolume` for more (one calculation at a time, since it keeps its state in static fields); with a single objective only an unshared best value contributes.
- **Beyond the ideal point.** A value better than the ideal point is not clipped: it lies below 0 once normalized and enlarges the contribution of its member. The first feasible result with such a value is reported once per box: `SMS-EMOA: a feasible solution, [-0.1, 0.5], is better than the ideal point [0.0, 0.0] in objective 0. Values beyond the ideal point are not clipped: ...`. `watch_front.py` counts such a value as on the ideal point, so lower the ideal point until no warning appears if both must measure the same.
- **Validation.** The points are checked before the REST server starts, with an `IllegalArgumentException` when one is missing, they have no values or not as many, a value is not finite, the reference point is not greater than the ideal point in every objective, the box is too large to measure, or they do not have one value per objective of the problem (`the ideal and the reference point have 3 values, but the problem has 2 objectives`). `HypervolumeSelection.check(ideal, reference)` returns the reason, or `null`, without building anything.
- **Without the points**, the contributions are those of jMetal's `PISAHypervolume`, as up to jdisrest 1.3.0: normalized by the extremes of the joint population, with the reference point 100 units beyond its maximum in each objective, so they depend on the scale of the objectives and on the worst member of the joint population. When an objective has the same value in the whole joint population, they are undefined (PISA throws), so the member of the last front with the smallest crowding distance leaves instead, and `SMS-EMOA: objective <i> has the same value in the whole population — ...` is logged once. A seeded run selects as it did in 1.3.0.
- `reconfigure(crossover, mutation, idealPoint, referencePoint)` changes those settings while the run goes on (`POST /api/v1/config`, section 8), checked as in the constructor before anything changes; a new box applies from the next replacement on, also in a master built without the points. `hypervolumeBox()` returns the box in use, or `null` while PISA's hypervolume measures the contributions.

### Local mode

`es.unex.jdisrest.local.algorithms.NSGAII` runs NSGA-II in one process, without REST and without workers: jMetal's generational NSGA-II with the traces, the warm start (section 3) and the feasible result of the distributed algorithms. It also differs from jMetal's in three places, to behave like the distributed NSGA-II: the replacement ranks with constraint-aware dominance (`DominanceWithConstraintsComparator`), each child of the crossover is copied before it is mutated (jMetal mutates in place, and crossovers such as `NPointCrossover` or `CompositeCrossover` may return the parents themselves or share their segments), and the constructor rejects a population size below 1 or that is not a multiple of the crossover's parents (`IllegalArgumentException`: NSGA-II mates the whole population in groups of that size). `result()` is empty before `run()` and for an empty archive, and `saveTrace()` is protected. With a traces folder, the run checks the first solution of its initial population with `TraceWriter.check` (section 7.7) before evaluating it, and throws `IllegalArgumentException` with the reason if the traces cannot hold it, rather than failing at the first snapshot, after the evaluations of a whole generation. The check draws no random number, so a seeded run draws the same. It runs after the warm start, so a run it rejects may already have copied `iVAR.csv` into the traces folder.

The evaluations go through any jMetal `SolutionListEvaluator`. For an evaluator written in Python, `PythonSolutionListEvaluator` sends each solution to a `PythonProcessEvaluator`, a long-running Python child process that answers over its standard input and output:

```java
var python = new PythonProcessEvaluator(
        "python3", "evaluator.py",
        /*scriptArgs=*/ List.of("--config", "run.json"),
        /*workingDirectory=*/ Path.of("/path/to/code"),
        /*extraEnv=*/ Map.of("OMP_NUM_THREADS", "1"),
        /*timeout=*/ Duration.ofMinutes(10));         // null: wait as long as it takes
var evaluator = new PythonSolutionListEvaluator<DoubleSolution>(python);
var algo = new NSGAII<DoubleSolution>(problem, /*populationSize=*/ 100, /*maxEvaluations=*/ 25000,
        crossover, mutation, NSGAII.defaultSelection(), evaluator, /*tracesFolder=*/ "traces");
try {
    algo.run();
    TraceWriter.write(algo.result(), "VAR.csv", "FUN.csv", ",");
} finally {
    evaluator.shutdown();                           // nothing else ends the Python child
}
```

The child is started as `<python> -u <script> [scriptArgs...]`, in `workingDirectory` (the JVM's when `null`; a relative script is resolved against it) and with `extraEnv` added to its environment. Shorter constructors take `(python, script)`, `(python, script, extraEnv)` and `(python, script, extraEnv, timeout)`; `null` means the default for each argument. The child's standard error is inherited, so its tracebacks and diagnostics show up on the master's console. Without `PythonSolutionListEvaluator`, `python.evaluate(vector)` sends a vector (a `List` of numbers, an `int[]` or a `double[]`) and returns the `Result`; `python.evaluate(vector, layout)` sends the layout keys described below with it, for a layout of `SolutionVariables.layoutOf` (section 7.7).

**The child protocol.** One JSON object per line, in strict lock-step: Java writes one request and waits for exactly one answer before it writes the next.

- Handshake: the first line the child prints must be a JSON object with `"ready": true` (other fields are ignored).
- Request: `{"id": 0, "vars": [3, -1.5, ...]}`. The key is `vars`, not `variables` as in the REST payload, for compatibility with existing children, and the key order is unspecified. Integer variables are written as JSON integers and real ones as JSON floats, and a binary variable as one JSON integer `0` or `1` per bit, in the layout of `SolutionVariables.flatten` (composite segments concatenated). With the default extractor of `PythonSolutionListEvaluator`, the request also carries the layout keys of the REST payload (section 2.2), with the same names and omission rules: `segmentSizes` for a composite, `encoding` and `segmentEncodings` unless every variable is an integer one, and `bitsPerVariable` when a variable is binary, as in `{"id": 0, "vars": [3, 1, 0, 1], "segmentSizes": [1, 3], "encoding": "mixed", "segmentEncodings": ["int", "binary"], "bitsPerVariable": [3]}`. A request for a flat integer solution is still `{"id": 0, "vars": [...]}`, and a child that reads only `id` and `vars` need not change. A `null`, `NaN` or infinite variable is never sent: the call fails with `IllegalArgumentException` (`Cannot send the decision to the Python evaluator: variables[3] is not finite: NaN`) before anything is written, and the evaluator stays usable.
- Answer: `{"id": 0, "objectives": [...], "constraints": [...], "variables": [...]}`, where `id` echoes the request's, and `constraints` and `variables` are optional. Objectives and constraints must be finite numbers, as many as the problem defines (else `IOException` or `IllegalStateException`). `variables` is a repaired decision vector (Lamarckian repair), in the layout of the request; its numbers are converted to the type of each variable, and a bit must be `0` or `1`. At the positions of the binary variables of a request that carried its layout, JSON `true` and `false` are taken as `1` and `0`, since `json.dumps` writes a Python `bool` that way (it cannot write a `numpy.bool_` at all: convert such an array with `.tolist()` first); anywhere else they are not numbers, and the call fails with `IOException`. The REST master does not take them (section 2.3).
- Error: `{"id": 0, "error": "<message>"}`. The call fails with an `IOException` carrying the message, and the protocol stays in step, so the next call works. Only a non-empty string counts as an error: an `error` field that is `null`, `false`, `""` or not a string is ignored, and the answer must then carry `objectives`.
- End: Java closes the child's standard input (EOF) when it has no more requests, and the child must exit then.

**Standard output is reserved for protocol lines.** Anything else the child prints there, a debug `print()`, a library banner or warning, is read in place of the expected answer: the call fails with an `IOException` that quotes the line (cut at 500 characters), and since the real answer is still in the pipe, the evaluator refuses every later call. A line that is not a JSON object (`null`, a number, an array, or a bare `NaN` token, which `json.dumps` writes for a non-finite float) fails the same way. Diagnostics belong on standard error. A minimal child that keeps stray `print()` calls off the protocol stream (output written to file descriptor 1 by native code needs an `os.dup2` redirection instead):

```python
import json, sys

def evaluate(x):                                 # the problem: one list of objectives
    return [sum(v * v for v in x)]

protocol, sys.stdout = sys.stdout, sys.stderr    # print() now goes to stderr

def send(message):
    protocol.write(json.dumps(message, allow_nan=False) + "\n")
    protocol.flush()

send({"ready": True})
for line in sys.stdin:                           # ends at EOF, when Java closes the evaluator
    request = json.loads(line)
    try:
        send({"id": request["id"], "objectives": evaluate(request["vars"])})
    except Exception as e:                       # with allow_nan=False, a NaN objective lands here
        send({"id": request["id"], "error": f"{type(e).__name__}: {e}"})
```

A child that can import the `jdisrest` package can turn a request into the vector the Python worker hands its evaluators, with `jdisrest.DecisionVector.from_payload(request)`: the values of `vars`, with the layout of the request's keys (section 4.2), so that the child reads its input as an evaluator of the Python worker does. It raises `ValueError` for a request whose layout does not fit its values. The child still turns its result into JSON itself: `json.dumps` cannot write an `EvalResult`, a numpy array or a `numpy.bool_`, which the Python worker converts, so the answer holds plain floats, and bits as `0` and `1` or Python bools, with `.tolist()` for a numpy array. A request without layout keys gives a flat vector whose `encoding` is `"int"`: for a flat integer solution that is its encoding, but with a custom extractor (**Writing results back**, below), whose requests carry no layout keys, it only says that no layout was sent, whatever the values are.

**Time-out.** Without one, every wait for a line from the child blocks as long as it takes, so a hung evaluation blocks the run forever. A `timeout` bounds each wait, for the ready banner and for every answer, so it must also cover the child's start-up (its imports included). When it expires, the child and every process it started are destroyed, the call fails with an `IOException`, and the evaluator is unusable. Interrupting the thread that waits has the same effect (`InterruptedIOException`, with the interrupt flag kept). The time-out does not bound writing a request.

**Lifecycle.** A constructor that fails after starting the child (a wrong banner, a child that exits first, a time-out) destroys the child before it throws. After a time-out, an interrupt, a line out of step, a child that closes its standard output or stops reading its input, or `close()`, every call fails at once with `IOException` `Python evaluator is no longer usable: <reason>`; an error answer, or an invalid answer that is still a JSON object with the right `id`, leaves the evaluator usable. `close()` (or `evaluator.shutdown()`) must be called when the run ends, since nothing else stops the child: neither jMetal's NSGA-II nor the local `NSGAII` calls `shutdown()`. It closes the child's input, waits up to 10 s for it to exit, then kills it and every process it started; it is idempotent. `PythonProcessEvaluator` is not thread-safe, but `close()` may be called from another thread to end a call that waits for a hung child: the call fails once the 10 s have passed.

**Writing results back.** `PythonSolutionListEvaluator` copies the objectives and constraints into each solution, and writes a non-empty `variables` vector back first, with `SolutionVariables.apply` after a bounds check: a value outside the bounds of its variable (inclusive, without tolerance, as in section 2.3) is rejected with `IllegalArgumentException` (`variables[2] = 3.0 is outside the bounds [-2.5, 2.5] of its variable`) and nothing is written. The second constructor takes a custom `decisionExtractor` (a solution to the vector sent); a custom extractor that lays the variables out differently needs the third, which also takes the matching `variablesApplier`, otherwise a returned vector is written in the `flatten` layout. With either, the requests carry no layout keys, since the evaluator does not know the layout of the vector the extractor builds. A custom applier should check the bounds too. Local evaluation is fail-fast: the first failure (an error answer, a protocol problem as `UncheckedIOException`, a decision that cannot be sent, a count mismatch as `IllegalStateException`, a rejected repair) ends the `evaluate` call, and with it the run. The solutions before it are already updated; there is no retry or penalty, unlike the distributed mode. `PythonSolutionListEvaluator` holds a live process, so serialising it throws `NotSerializableException`.

### Extra operators

Under `es.unex.jdisrest.operator.*`:

- `IntegerSBXCrossover(probability[, distributionIndex[, randomGenerator]])` and `IntegerPolynomialMutation([probability[, distributionIndex[, repair[, randomGenerator]]]])`, or `IntegerPolynomialMutation(problem, distributionIndex)` with a probability of 1/n: jMetal's SBX crossover and polynomial mutation for `IntegerSolution`, draw for draw, with every new value rounded to the nearest integer. jMetal 7.1 has classes with the same simple names, constructors and methods, so changing the import is enough to switch, and the wrong import compiles: check that it is `es.unex.jdisrest.operator`. Their argument checks are stricter than jMetal's: a negative value gets the exception jMetal throws, but they also reject a NaN distribution index or mutation probability (the crossover with an `InvalidConditionException`), and their setters check their argument as the constructors do, where jMetal's accept any value. jMetal's classes truncate toward zero: with probability 1 and distribution index 20, jMetal's mutation of 5 in [0, 10] gives 4.50 on average and its crossover of the parents 3 and 7 in [0, 10] gives children of 4.75 on average (it crosses half of the variables and swaps the others), against 5.00 for both classes here; on a variable in [0, 1], jMetal's mutation never turns a 0 into a 1 and turns a 1 into a 0 about half of the time, and its crossover turns the parents 0 and 1 into two 0s whenever it crosses them, where the crossover here gives one child of each. The crossover also compares the parent values in `double`, where jMetal's `int` subtraction takes two values 2³¹ apart for equal and copies them, and it clamps a child after rounding it, so the child stays within the bounds even when a parent outside them (a warm start can give one) makes the spread factor NaN, which jMetal turns into a child of 0. The mutation's default repair clamps to the bounds (`RepairDoubleSolutionWithBoundValue`, as in jMetal), the rounded value is clamped to the bounds whatever the repair returns, and a variable whose lower and upper bounds are equal takes that value without calling the repair, which for jMetal's bound repair would throw. A polynomial step is a fraction of the range, so with the default distribution index of 20 a mutation of a variable in [0, 1] changes it about once in four million: `IntegerSimpleRandomMutation` suits such variables better.
- `IntegerSimpleRandomMutation(probability[, randomGenerator])`: uniform reset mutation for `IntegerSolution`, every value of `[lb, ub]` equally likely, for any `int` range. jMetal 7.1 has a class with the same simple name and constructors whose draw never produces `ub` for a non-negative range, so check that the import is `es.unex.jdisrest.operator`: the other one compiles and silently changes the search.
- `IntegerGaussianMutation(probability[, randomGenerator])`: adds Gaussian noise with σ = max(2, (ub − lb)/2) to the value, rounded and clamped to the bounds. The steps are wide (about a third of the range from mid-range), and at least half of the mutations of a value on a bound leave it there.
- `IntegerBLXCrossover(probability[, alpha[, repair[, randomGenerator]]])`: BLX-α for `IntegerSolution`; the children are rounded to the nearest integer after the repair, and a variable whose lower and upper bounds are equal keeps that value.
- `PolynomialMutationRandomProbability`, `RandomMutationWithRandomProbability`: mutations for `DoubleSolution` with a per-call randomized probability, `p + U[0,1] × jitter`. For `RandomMutationWithRandomProbability(probability, jitter, randomGenerator)` the jitter is counted in variables and divided by their number n (`DEFAULT_JITTER` = 3.5, so 1.75 extra mutated variables per call on average); for `PolynomialMutationRandomProbability(probability, distributionIndex, jitter, repair, randomGenerator)` it is a probability (`DEFAULT_JITTER` = 5/36), so its extra mutated variables grow with n. The shorter constructors use the defaults.
- `DoubleNPointCrossover(probability, points[, blockSize])`: n-point crossover for `DoubleSolution` that always makes exactly `points` distinct cuts (jMetal's `NPointCrossover` draws each point independently, so its cuts can coincide or cut nothing) and returns copies of the parents when the crossover is not applied (jMetal returns the parents themselves). With a block size b > 1 the cuts fall only between consecutive blocks of b variables, so tuples such as the (x, y, z) coordinates of each point of a shape pass whole from a parent to a child. The number of variables must be a multiple of b, there must be at least 2 blocks, and `points` must be smaller than the number of blocks. Those rules depend on the problem, so `execute()` checks them at every call, and inside a master the first crossover happens in the task request of a worker: call `DoubleNPointCrossover.check(numberOfVariables, points, blockSize)`, which returns the reason or `null`, before the run.
- `LevyFlightMutationRandomStepSize(probability, beta, maximumStepSize)`: Lévy flight mutation whose step size is drawn for every mutated solution, uniform in [0, `maximumStepSize`), so the mean step size is half the maximum; it then mutates exactly as jMetal's `LevyFlightMutation` with that step. `beta` must lie in (1, 2), and steps shrink strongly as it approaches 2. The three-argument constructor clamps values to their bounds and leaves a variable whose lower and upper bounds are equal at that value, where jMetal's default repair throws. Note that jMetal's `LevyFlightMutation` accepts `beta = 2`, where the steps of Mantegna's algorithm vanish (about 10⁻⁸ of the range) and nothing visibly mutates; this operator and the configuration files reject it.
- `NaryTournamentSelection([tournamentSize, comparator[, randomGenerator]])`: two independent tournaments that return the parent pair the steady-state algorithms need (the defaults are a size of 2 and `DominanceWithConstraintsComparator`). Each tournament draws `tournamentSize` distinct candidates, so its cost does not depend on the population size; the draws come from the optional `BoundedRandomGenerator<Integer>`, `JMetalRandom` by default. jMetal's class of the same name returns a single solution.
- `DifferentialEvolutionSelection`: DE parent selection for `DoubleSolution` populations. With the target solution excluded it needs `numberOfSolutionsToSelect + 1` solutions (4 for the default of 3) and throws on a smaller population. **Not wired into any algorithm of this release**: it needs `setIndex(i)` before every `execute()` and a DE crossover fed with the current solution, and neither the steady-state base class nor MOEA/D does that (MOEA/D builds its parents itself and ignores the selection operator). jMetal's `DifferentialEvolutionCrossover` does not fit the steady-state algorithms for the same reason. Usable only from a custom algorithm.
- `SafeCompositeCrossover(operators)`: wrapper around `CompositeCrossover` that copies the parents before delegating, because jMetal's `NPointCrossover` returns the parents themselves when it does not fire and `CompositeCrossover` puts those segments into the children, so a mutation applied in place corrupts the parents. It takes the same constructor argument and fits wherever a `CrossoverOperator<CompositeSolution>` is expected, but it is not a subclass (`instanceof CompositeCrossover` is false) and has its own `getOperators()`. It rejects parents whose number of segments differs from the number of operators, naming both. It only matters for code that mutates the crossover's output in place: jMetal's generational loops, a custom `GenerationalAlgorithm.evolution` or a `createNewTask` override that does so; the steady-state algorithms copy their offspring already.

The integer operators, the two mutations with a randomized probability and `NaryTournamentSelection` take every random number from their injected generator, `JMetalRandom` by default, so seeding `JMetalRandom` reproduces their draws; on a master the order in which the workers' requests arrive still varies from run to run.

### Configuration files and the launcher

The package `es.unex.jdisrest.config` reads the settings of a run from a Java properties file (the algorithm, the evaluation budget, the population or archive size, the traces folder, and the operators with their probabilities and parameters) for four algorithms, NSGA-II, PAES, MOEA/D and SMS-EMOA, and for problems of every encoding: real, integer and binary variables, and composites of them, whose segments each take the operators of their encoding (see "Integer, binary and composite problems" below). `es.unex.jdisrest.config.ConfiguredMaster` runs a master from such a file for a problem of any of these encodings. The crossovers take two parents and return two children, which is what the steady-state algorithms use. `examples/nsgaii.properties`, `examples/paes.properties`, `examples/moead.properties` and `examples/smsemoa.properties` list every key of a real-coded problem with its default and rules in their comments, and `examples/integer.properties` (MOEA/D for jMetal's `NMMin`, 20 integer variables), `examples/binary.properties` (NSGA-II for jMetal's `ZDT5`, 80 bits) and `examples/composite.properties` (PAES for jMetal's `MixedIntegerDoubleProblem`, an integer segment and a real one) those of the operators of the other encodings.

**Running a master.** `ConfiguredMaster` takes the fully qualified name of a jMetal `Problem` class with a public constructor without arguments, whose solutions are `DoubleSolution`s, `IntegerSolution`s, `BinarySolution`s or `CompositeSolution`s of those, then either the address, port and file of a run or `--check` and the file. With jdisrest built from source, a run of jMetal's ZDT1 (30 variables, 2 objectives) looks like this:

```bash
cd /path/to/jdisrest
mvn -q -DskipTests package dependency:copy-dependencies -DincludeScope=runtime
CP="target/classes:target/dependency/*"     # on Windows: "target\classes;target\dependency\*"

java -cp "$CP" es.unex.jdisrest.config.ConfiguredMaster \
    org.uma.jmetal.problem.multiobjective.zdt.ZDT1 --check examples/nsgaii.properties
# Configuration OK for ZDT1: NSGA-II, 25000 evaluations, population 100, crossover sbx (probability 0.9,
# distributionIndex 20), mutation polynomial (probability 0.03333, distributionIndex 20), traces in traces

java -cp "$CP" es.unex.jdisrest.config.ConfiguredMaster \
    org.uma.jmetal.problem.multiobjective.zdt.ZDT1 10.0.0.1 8080 examples/nsgaii.properties maxEvaluations=2000
```

and its workers, started from the same folder, evaluate ZDT1 in Python with the command-line worker of section 4.2:

```python
# zdt1.py
import math

def evaluate(x):
    f1 = x[0]
    g = 1 + 9 * sum(x[1:]) / (len(x) - 1)
    return [f1, g * (1 - math.sqrt(f1 / g))]
```

```bash
python -m jdisrest --evaluator zdt1:evaluate --code-dir . --endpoint .master-endpoint
```

The class path needs jdisrest, its dependencies and the problem's class. A run goes through these steps:

1. The problem is created once, and the file is read for the layout of its solutions ("Integer, binary and composite problems" below), with the `key=value` arguments after it. A `DoubleProblem` gives its layout without creating a solution, so a seeded real-coded run draws the random numbers it drew in 1.2; any other problem creates one solution to give it.
2. The algorithm is built with the operators of each segment and a `TerminationByEvaluations` of `maxEvaluations`; this starts the REST server and writes `.master-endpoint`. NSGA-II is `NSGAII`, PAES is `PAES` with a `CrowdingDistanceArchive` of `archiveSize` solutions and constraint-aware dominance, MOEA/D is the 15-argument `MOEAD` without a selection operator, and SMS-EMOA is the 10-argument `SMSEMOA` with the ideal and reference points of the file. With `stagnation.evaluations`, the algorithm also gets the `HypervolumeStagnation` of the `stagnation.*` keys (see below).
3. `MasterFacade.init` gets the same budget and writes `status.json` every 30 s.
4. The traces folder, if the file names one, receives the configuration and `configuration.log`, and the log of the results the master accepts, `results.csv.gz`, is opened there (see below), with the lineage log, `lineage.csv.gz`, if the file sets `lineage = true`.
5. An `AlgorithmReconfiguration` is registered, so `GET /api/v1/config` returns the configuration in use and `POST /api/v1/config` changes it (section 8).
6. The algorithm runs until its budget is spent, its stagnation criterion is met (see below) or `POST /api/v1/stop`, and its result is written to `VAR.csv` and `FUN.csv` (in the rows of the traces, section 7.7: comma-separated, except the `VAR.csv` rows of a composite, such as `3 -7 0.25 101 00110,[1.0  2.0],[0.0]`) in the working directory; a run stopped before its first result writes them empty. The master logs `ZDT1 finished after <evaluations> evaluations: <n> solutions written to VAR.csv and FUN.csv`.
7. The master is shut down (`shutdown()`, section 5), also when a step after the second fails: `.master-endpoint` is deleted, the REST server closes and `status.json` gets a final snapshot that reports the run as finished; the log of results and the lineage log are closed after it. Then the JVM exits. Workers that asked for a task before the close got `410` and stopped (a result they posted after the run had ended got `404` first, and was not counted); those still evaluating find the master gone and stop after their failed heartbeats or requests, typically 10 to 25 s later (section 8, `POST /api/v1/stop`). A Python worker started from the endpoint file then finds the file deleted and exits with 0, not 3 (section 4.2).

`--check` reads the file for the problem exactly as a run does (every value, the operators, which are built once, and the MOEA/D lattice size and the number of values of the SMS-EMOA points and of the stagnation points against the problem's objectives), prints `Configuration OK for <class name>: <summary>` on the standard output and exits without starting Spring, so a script can gate the submission of a job on its exit status. For a problem whose variables are not real, or whose solutions are composite, a second line gives the segments of the solutions, each with the number of values that `k/n` counts in its operators, and the keys that choose those operators; a real-coded problem gets the single line of 1.2:

```bash
java -cp "$CP" es.unex.jdisrest.config.ConfiguredMaster \
    org.uma.jmetal.problem.multiobjective.MixedIntegerDoubleProblem --check examples/composite.properties
# Configuration OK for MixedIntegerDoubleProblem: PAES, 25000 evaluations, archive 100, integer [mutation random
# (probability 0.2)], real [mutation polynomial (probability 0.1, distributionIndex 20)], archive selection
# probability 0, result paes, traces in traces
# Variables: integer (10 integer variables), real (10 real variables); operator keys integer.mutation, real.mutation
```

`NMMin` with `examples/integer.properties` gets `Variables: 20 integer variables; operator keys crossover, mutation`, and `ZDT5` with `examples/binary.properties` `Variables: 80 bits; operator keys crossover, mutation`.

The exit status is 0 when a run ends (also after `POST /api/v1/stop`) or a check passes, and 1 otherwise. A usage error prints `Invalid arguments: <reason>` and the usage text (for instance `port must be an integer in [1, 65535], got '0'`); an invalid file prints `Invalid configuration: <reason>`, such as `mutation.beta must be in (1, 2), got '2'`; a problem whose solutions the configuration files cannot configure, such as one of permutations, prints `Unsupported problem: <reason>` (`Unsupported problem: cannot configure the operators of <problem name>: its solutions are org.uma.jmetal.solution.permutationsolution.impl.IntegerPermutationSolution, where the configuration files take a DoubleSolution, an IntegerSolution, a BinarySolution or a CompositeSolution of those`); all of them go to the standard error without a stack trace. A failure while the run starts or goes on, an exception of the problem's `createSolution()` included, is logged as `<class name> failed: <exception>` with its stack trace, and still ends the JVM with status 1; a port already in use, for instance, gives `ZDT1 failed: java.lang.IllegalStateException: Could not start the REST server on port 8080 — Address already in use` (with the operating system's wording of the cause).

A problem that needs constructor arguments, or a program that wants its own command name, calls the same launcher from its own `main`, with a supplier of a problem of any encoding, and exits with the status it returns (`run` shuts the master down itself, but a failure while the algorithm is being built can leave a server that nothing can shut down, so keep the `System.exit`):

```java
public static void main(String[] args) {
    // args: <host> <port> <configFile> [key=value ...]   or   --check <configFile> [key=value ...]
    System.exit(ConfiguredMaster.run(() -> new ZDT1(50), "ZDT1 with 50 variables", List.of(args), "MyMaster"));
}
```

**Keys.** Only `algorithm` and `maxEvaluations` are required, for SMS-EMOA `idealPoint` and `referencePoint`, and with `stagnation.evaluations` its two points; the defaults are in parentheses. The operators below are those of real variables; the other encodings have their own (see "Integer, binary and composite problems" below).

| Key | Algorithm | Values (default) |
|---|---|---|
| `algorithm` | all | `nsgaii`, `paes`, `moead` or `smsemoa` (required) |
| `maxEvaluations` | all | positive integer such as `25000`; `1e5` is rejected (required) |
| `populationSize` | NSGA-II, MOEA/D, SMS-EMOA | positive integer (100) |
| `archiveSize` | PAES | positive integer: the size of the PAES archive (100) |
| `tracesFolder` | all | folder for the traces, relative to the working directory of the master; missing or empty: no traces (none) |
| `lineage` | NSGA-II, SMS-EMOA | `true` or `false`: whether the run writes the lineage log, `lineage.csv.gz`, in its traces folder, which it then needs (`false`); see below |
| `stagnation.evaluations` | all | positive integer: the run also ends once the hypervolume of the front of its results has not grown in so many evaluations (none: only the budget ends it); see below |
| `stagnation.idealPoint`, `stagnation.referencePoint` | with `stagnation.evaluations` | numbers separated by commas, one per objective: the box in which that hypervolume is measured, the reference point greater than the ideal point in every objective (required) |
| `stagnation.minImprovement` | with `stagnation.evaluations` | ≥ 0: the growth of the normalized hypervolume that an improvement exceeds (0) |
| `crossover` | NSGA-II, MOEA/D, SMS-EMOA | `sbx`, `blxAlpha`, `laplace`, `arithmetic`, `wholeArithmetic` or `nPoint` (`sbx`) |
| `crossover.probability` | NSGA-II, MOEA/D, SMS-EMOA | [0, 1] or `k/n` (0.9) |
| `crossover.distributionIndex` | `sbx` | ≥ 0; larger values give children closer to their parents (20) |
| `crossover.alpha` | `blxAlpha` | ≥ 0: how much the interval between the parents' values is widened on each side (0.5) |
| `crossover.scale` | `laplace` | > 0 (0.5) |
| `crossover.points` | `nPoint` | integer from 1 to the number of blocks minus 1 (2) |
| `crossover.blockSize` | `nPoint` | integer that divides the number of variables, with at least 2 blocks: the cuts fall only between blocks of that many consecutive variables (1) |
| `mutation` | all | `polynomial`, `linkedPolynomial`, `uniform`, `random`, `levyFlight` or `levyRandom` (`polynomial`) |
| `mutation.probability` | all | [0, 1] or `k/n`: the probability of mutating each variable (`1/n`) |
| `mutation.distributionIndex` | `polynomial`, `linkedPolynomial` | ≥ 0; larger values give smaller perturbations (20). In jMetal 7.1 `linkedPolynomial` behaves as `polynomial` on a `DoubleSolution` |
| `mutation.perturbation` | `uniform` | > 0: adds a uniform value in [−p/2, p/2), an absolute amount in the units of the variable, not a fraction of its range (0.5) |
| `mutation.beta` | `levyFlight`, `levyRandom` | in (1, 2) (1.5) |
| `mutation.stepSize` | `levyFlight`, `levyRandom` | > 0, times the range of the variable (0.01). For `levyRandom` it is the maximum of a step size drawn per mutated solution, uniform in [0, `stepSize`), so the mean step is `stepSize`/2 |
| `archiveSelectionProbability` | PAES | [0, 1] or `k/n`: probability of mutating a random archive member instead of the current solution (0.0, classic PAES) |
| `result` | PAES | `paes` (the PAES archive) or `external` (every non-dominated solution evaluated, reduced to `archiveSize`) (`paes`) |
| `weights` | MOEA/D | `spread` or `lattice` (`spread`); see [MOEA/D](#moead) for the lattice sizes |
| `neighborSize` | MOEA/D | integer from 1 to `populationSize`: the subproblems with the closest weights that form each neighbourhood (20, or `populationSize` if smaller) |
| `neighborhoodSelectionProbability` | MOEA/D | [0, 1] or `k/n`: probability of taking the parents from the neighbourhood instead of the whole population (0.9) |
| `maximumNumberOfReplacedSolutions` | MOEA/D | integer from 1 to `neighborSize`: neighbours that one offspring can replace at most (2, or `neighborSize` if smaller) |
| `aggregation` | MOEA/D | `tchebycheff`, `wsum` (weighted sum) or `pbi` (penalty-based boundary intersection, θ = 5) (`tchebycheff`) |
| `normalizeObjectives` | MOEA/D | `true` or `false`: whether the aggregation normalizes the objectives between the ideal and nadir points (`false`) |
| `idealPoint` | SMS-EMOA | numbers separated by commas, one per objective: the best value of each objective, the origin of the box in which the hypervolume contributions are measured (required); see [SMS-EMOA](#sms-emoa) |
| `referencePoint` | SMS-EMOA | numbers separated by commas, one per objective, each greater than that of `idealPoint`: the worst value of each objective that still counts (required) |

**Rules.**

- `k/n` is k divided by the number of variables of the problem (`3/n`, `0.5 / N`); the result must still lie in [0, 1]. It is allowed for every probability. For the other encodings, n counts the bits of binary variables, and in the operators of a composite only the values of their segment (see "Integer, binary and composite problems" below).
- Names of algorithms, operators and the other values (`paes`, `spread`, `pbi`, `true`...) are case-insensitive, and spaces around values are ignored; keys are case-sensitive. Numbers are plain decimals (`0.5`, `1e-3`): Java literals such as `0x1p-2` or `20d`, `NaN` and `Infinity` are rejected, and operator parameters must not be negative.
- A key that the chosen algorithm or operators do not use is an error, so a misspelt key stops the run instead of being ignored: `unknown keys for nsgaii with these operators: mutaton.probability. Valid keys: algorithm, maxEvaluations, ...`. A `crossover` key in a PAES file is such an error. A key written twice is not detected: as in any properties file, the last occurrence wins.
- Every operator parameter is checked against the problem, and every operator built once, while the file is read, so a value the operator would reject is reported with its key, for instance `crossover.blockSize: the number of variables (30) is not a multiple of the block size (4)`; a value that only a jMetal constructor rejects is reported as `crossover: <operator> cannot be built with these values: <reason>`. Every catalogue operator tolerates a variable whose lower and upper bounds are equal and keeps its value.
- With `weights = lattice`, a `populationSize` that is not a lattice size for the problem's objectives is rejected when the file is read for the problem (`--check`, a run, `POST /api/v1/config`): `populationSize: LATTICE weights for 3 objectives need C(H+2, 2) vectors, such as 91 or 105, got 100 (spread weights take any size)`.
- `idealPoint` and `referencePoint` need one value per objective of the problem, checked when the file is read for the problem (`--check`, a run, `POST /api/v1/config`): `idealPoint and referencePoint need one value per objective: the problem has 3 objectives, the points 2 values`. The reference point must be greater than the ideal point in every objective: `idealPoint and referencePoint: the reference point must be greater than the ideal point in every objective, got [0.0, 0.0] and [1.0, 0.0]`.
- Each `key=value` argument after the file replaces or adds that key, taken literally; write points without spaces (`idealPoint=0,0,0`) or quote the argument.
- The file is read as UTF-8, and a leading byte order mark is ignored; a file that is not valid UTF-8 (for instance one saved as Latin-1 with accented characters) is rejected with `it is not UTF-8 text; save it with the UTF-8 encoding`. In a properties file a backslash starts an escape sequence (`\t` is a tab), so write Windows paths with `/` or with doubled backslashes (`C:/runs/traces` or `C:\\runs\\traces`). A `tracesFolder` that can only come from single backslashes (one with a control character, or a drive letter not followed by a separator, such as `C:runs`) is rejected with that advice. A `key=value` argument has no escapes.

**Integer, binary and composite problems.** The same keys configure a problem whose solutions are an `IntegerSolution` or a `BinarySolution`, with the operators of that encoding, and a `CompositeSolution` of real, integer and binary segments, with the operators of each segment under its name. The file is read for the layout of the problem's solutions (`es.unex.jdisrest.config.SolutionLayout`): a single segment for a flat solution, one per component of a composite. The size of a segment is the number of values its operators change: its variables, or for a binary segment the bits of all its variables. The other keys (`algorithm`, `maxEvaluations`, `populationSize`...) do not change.

| Variables | `crossover` (probability 0.9 by default) | `mutation` (probability `1/n` by default) |
|---|---|---|
| real (`DoubleSolution`) | `sbx` (default), `blxAlpha`, `laplace`, `arithmetic`, `wholeArithmetic`, `nPoint`, with the parameters of the table above | `polynomial` (default), `linkedPolynomial`, `uniform`, `random`, `levyFlight`, `levyRandom`, with the parameters of the table above |
| integer (`IntegerSolution`) | `sbx` (default): `distributionIndex` ≥ 0 (20); `blxAlpha`: `alpha` ≥ 0 (0.5) | `polynomial` (default): `distributionIndex` ≥ 0 (20); `random`; `gaussian` |
| binary (`BinarySolution`) | `singlePoint` (default), `hux`, `uniform` | `bitFlip` (default) |

- The integer operators are those of `es.unex.jdisrest.operator` ([Extra operators](#extra-operators)), whose new values are integers: `sbx`, `blxAlpha`, `polynomial` and `gaussian` round the real value they compute to the nearest integer, and `random` draws one directly. `sbx` and `polynomial` are its `IntegerSBXCrossover` and `IntegerPolynomialMutation`, not jMetal's classes of the same names, which truncate toward zero; `blxAlpha` is `IntegerBLXCrossover`, `random` the uniform `IntegerSimpleRandomMutation` and `gaussian` the wide `IntegerGaussianMutation`. Each keeps a variable whose lower and upper bounds are equal at that value. A polynomial step is a fraction of the range, so on a range of a few values, such as [0, 1], `random` mutates better.
- The binary operators are jMetal's, without parameters: `singlePoint` (`SinglePointCrossover`) swaps every bit from a random position of the whole solution on, inside a variable or between two; `hux` (`HUXCrossover`) swaps each bit in which the parents differ with probability 0.5; `uniform` (`UniformCrossover`) swaps each bit with probability 0.5; `bitFlip` (`BitFlipMutation`) flips each bit with the mutation probability. n counts bits, so the default `1/n` flips one bit of the solution per mutation on average: 1/80 for jMetal's ZDT5, whose 11 variables hold 80 bits.
- In a composite, every operator key takes the name of its segment as prefix: `<segment>.crossover`, `<segment>.crossover.probability`, `<segment>.crossover.<parameter>`, `<segment>.mutation`, `<segment>.mutation.probability` and `<segment>.mutation.<parameter>`. The keys without a prefix are then unknown, so a file serves either flat problems or composites. A file whose operator keys carry the names of segments fits any composite whose segments have those names: a segment that the file does not name takes the default operators of its encoding without a warning, as any key left out takes its default. The second line of `--check` names every segment of the problem and the keys that choose its operators. PAES reads no crossover key, of any segment. A problem names its segments by implementing `es.unex.jdisrest.config.NamedSegments`; otherwise they take the names of their encodings, `real`, `integer` and `binary`, numbered from 1 when an encoding repeats (`integer1`, `real`, `integer2`). A name starts with a letter and holds only letters, digits and underscores.
- In the probability of an operator, n is the size of its segment, and the operator's own rules apply to that size (the block size of `nPoint` divides the variables of its segment). A segment of one variable therefore mutates it in every child with the default `1/n` = 1: give such a segment its probability. In `archiveSelectionProbability` and `neighborhoodSelectionProbability`, n is the size of the whole layout, the sum over the segments. For a real-coded problem both are its number of variables, as in 1.2.
- Each segment's crossover tosses its own probability, so a child can be crossed in one segment and not in another; SBX also tosses a coin per variable, which halves its effective rate on a segment of one variable. The crossover of a composite is a `SafeCompositeCrossover` of the crossovers of its segments, and its mutation a jMetal `CompositeMutation` of theirs.
- The messages name the key of the segment and the encoding whose catalogue it was looked up in: `integer.mutation must be one of polynomial, random, gaussian (integer variables), got 'levyFlight'`, `crossover must be one of singlePoint, hux, uniform (binary variables), got 'sbx'`, `binary.mutation.probability must be in [0, 1] or k/n, got '9/n' (1.125)`. An unknown key lists the valid keys segment by segment. The messages of a real-coded problem are those of 1.2.

jMetal's `MixedIntegerDoubleProblem`, whose solutions have an integer segment and a real one of 10 variables each, takes for instance the operators of `examples/composite.properties`:

```properties
algorithm = paes
maxEvaluations = 25000
archiveSize = 100
integer.mutation = random
# 2 of its 10 integer variables per mutation, on average
integer.mutation.probability = 2/n
real.mutation = polynomial
real.mutation.probability = 1/n
real.mutation.distributionIndex = 20
```

The layout comes from the problem. A `DoubleProblem` gives one real segment of its number of variables, as in 1.2, without creating a solution; any other problem creates one solution with `createSolution()`, whose type gives the layout, so reading its file draws the random numbers of that solution. Its solutions, or the components of its composites, must be `DoubleSolution`s, `IntegerSolution`s or `BinarySolution`s, the types the catalogue operators change: another type, a nested composite, a segment without variables or a binary variable of no bits is rejected with an `IllegalArgumentException` that names the problem and the reason.

**The traces folder.** Besides the trace snapshots (`aVAR_<n>.csv`/`aFUN_<n>.csv` for the archive and `VAR_<n>.csv`/`FUN_<n>.csv` for the population, or the PAES archive for PAES, every `populationSize` evaluations, or every `archiveSize` for PAES, and once more when the run ends, section 7.7) and MOEA/D's `weights.csv`, a run with a traces folder leaves there the configuration it used (`<name>` below is the name of the file without `.properties`):

- A copy of the file under its own name, with exactly one active line per key: the lines that a command-line override replaces are commented out where they are, and the overrides are appended at the end. A key that the file sets twice keeps its last line, and the earlier one is commented out as `# overridden by a later line: ...`. Editing the value where a key appears in the copy, or in the same text served by `GET /api/v1/config`, therefore changes that key:

  ```properties
  # overridden on the command line: maxEvaluations = 25000
  ...
  mutation.distributionIndex = 20

  # Command-line overrides; the lines of the file they replace are commented out above
  maxEvaluations = 2000
  ```

  When the run starts from a file that is already in the traces folder (a relaunch from the copy), that file is never rewritten: if its text differs from the effective configuration, the copy is `<name>_0.properties` (`<name>_0_2.properties` and so on if that exists).
- Every change applied with `POST /api/v1/config`, saved as `<name>_<evaluations>.properties`, named after the evaluations after which it took effect (with `_2`, `_3`... if several changes share a count).
- `configuration.log`, with a header line for every run that uses the folder (a blank line separates them) and one line per configuration: the time, the evaluations, the file and the summary of `--check`:

  ```
  # Run started 2026-10-02T10:00:00 from /shared/runs/run-01/run.properties with overrides maxEvaluations=50000
  2026-10-02T10:00:00  evaluations 0         run.properties                  NSGA-II, 50000 evaluations, population 100, ...
  2026-10-02T13:41:07  evaluations 21400     run_21400.properties            NSGA-II, 80000 evaluations, population 100, ...
  ```

The record is written after the algorithm has been built, so a run that fails to start leaves nothing in a traces folder that later runs reuse.

**The log of results.** A run with a traces folder also writes there `results.csv.gz` (`es.unex.jdisrest.distributed.ResultLog`), a gzipped CSV with a row for every result the master accepts, written when it accepts it, which tells which worker evaluated each task, where and how long it took:

```
time,task,worker,address,evaluationTimeMs
2026-10-02T10:41:07.512Z,782391042,worker-py-01,node01,61234
2026-10-02T10:41:09.033Z,782391043,worker-java-5f3a9c01,10.0.0.5,58817
```

The time is that of the master, in UTC to the millisecond; the address is that of the worker's latest heartbeat (section 2.1), empty if it has sent none yet; the evaluation time is what the worker reports, in milliseconds of its own clock, empty if it reports none. A result answered with `404` or `422` has no row. The file is replaced by the next run that uses the folder, and flushed every 1000 rows, so the rows of a run that dies stay readable up to then, although the file then lacks the end of a gzip stream (`zcat` prints them before it reports the unexpected end). If it cannot be opened or written, the run goes on without it, with a warning. A program that runs a master of its own keeps the same log with `MasterFacade.setResultLog(ResultLog.open(file))` after creating the master, and closes it once the run has ended.

**The lineage log.** With `lineage = true`, NSGA-II and SMS-EMOA also write `lineage.csv.gz` in the traces folder (`es.unex.jdisrest.distributed.Lineage`), a gzipped CSV with a row when each solution is created and another when its result is processed, from which the variation operators can be studied after the run: how often an offspring enters the population, which parent each of its values comes from, how many values the mutation changes, how long the solutions of a lineage survive. These rows, for instance, are those of an initial solution, of two offspring of the same parents, and of their results:

```
event,task,evaluation,kind,parent1,parent2,source,mutated,entered,removed,values
c,782391041,0,initial,,,,,,,0.12 0.8 0.33
c,782391046,4,offspring,782391041,782391043,12=,2,,,0.12 0.35 0.71
c,782391047,4,offspring,782391041,782391043,21=,,,,0.57 0.8 0.33
r,782391046,5,,,,,,1,782391040,0.42 1.37
r,782391047,6,,,,,,0,,0.95 0.88
```

A solution is known by the identifier of its task. A `c` row, written when the solution is created, has the results processed so far (`evaluation`) and how it was created (`kind`): `initial`, `random` (while the population holds two members or fewer) or `offspring`, with the tasks of its parents; in a run started from given solutions (section 3), the solutions created while the population holds two members or fewer are offspring of two initial solutions, possibly the same one twice. `source` has a character for each value of its flat vector (section 7.7) after the crossover: `1` or `2` for the parent it comes from, `=` if both parents have it and `0` if neither does, as when SBX combines them; `mutated` has the positions, from 0, whose value the mutation changed, separated by `;`; and `values` the vector that is evaluated. An `r` row counts the result in `evaluation`, says whether the solution is in the population afterwards (`entered`) and which members left it (`removed`), and has its objectives in `values`. Offspring that repeat a member of the population, and are therefore bred again, have no row. The file is replaced, flushed and given up as the log of results is. PAES and MOEA/D create their own solutions and keep no lineage log, so a file that sets `lineage` for them is rejected, as is `lineage = true` without a `tracesFolder`. A program that runs a master of its own opens the log with `Lineage.open(file)`, gives it to its NSGA-II or SMS-EMOA with `setLineage` before the run, and closes it once the run has ended.

**Stagnation.** With `stagnation.evaluations`, a run of any of the four algorithms also ends, as at its budget, once the hypervolume of the front of its results has not grown by more than `stagnation.minImprovement` in that many evaluations (`es.unex.jdisrest.distributed.HypervolumeStagnation`). The front holds the objectives of the feasible results that no other result equals or betters in every objective, and its hypervolume is measured in the box between `stagnation.idealPoint` and `stagnation.referencePoint`, normalized as the SMS-EMOA contributions are: 0 while no result is better than the reference point in every objective, 1 for a result on the ideal point, and more for one beyond it, since values better than the ideal point are not clipped. These points need one value per objective, and need not be those of SMS-EMOA. Every result counts, an infeasible one too, and the count starts again whenever the hypervolume grows by more than `stagnation.minImprovement` over its value when the count started: with 0, the default, any growth does; with more, a slow growth does once it adds up to more. The master logs the criterion when the run starts and the result that meets it. A run that ends on stagnation is finished as one that spends its budget: the status reports the evaluations it used, with a progress below 1. The hypervolume is computed again on the algorithm thread whenever a result joins the front, which takes longer the more objectives the problem has. A program that runs a master of its own gives a `HypervolumeStagnation` to its algorithm with `setStagnation` before the run; `setStagnation` rejects one whose box has another number of objectives than the problem.

**Changes during a run.** `POST /api/v1/config` (section 8) takes a complete file, read for the layout of the run. It can change `maxEvaluations` (to a value greater than the evaluations already done), the crossover and mutation of each segment with their probabilities and parameters (a composite needs the keys with the prefixes of its segments, and a text without them gets `422` for its unknown keys), PAES's `archiveSelectionProbability` and `result`, MOEA/D's `neighborhoodSelectionProbability`, `maximumNumberOfReplacedSolutions`, `aggregation` and `normalizeObjectives`, SMS-EMOA's `idealPoint` and `referencePoint`, and the `stagnation.*` keys of a run that has `stagnation.evaluations`. It cannot change `algorithm`; `populationSize` or `archiveSize`, which shape the population, the archive and the trace cadence; MOEA/D's `weights` and `neighborSize`, which shape the subproblems and their neighbourhoods; `tracesFolder` (`traces`, `./traces` and `traces/` count as the same folder); `lineage`; or whether the run has `stagnation.evaluations`. A change of the `stagnation.*` keys measures the front of the results in the new box, and the count of evaluations without an improvement starts again from its hypervolume there.

**From your own code.** `AlgorithmConfig.load(file, overrides, problem)` reads a file and its `key=value` overrides for a problem of any encoding, and `AlgorithmConfig.parseText(text, problem)` the text of one, both with every check above; they return an `NSGAIIConfig`, `PAESConfig`, `MOEADConfig` or `SMSEMOAConfig` record and throw `InvalidConfigurationException` (an `IllegalArgumentException`) naming the key at fault, or an `IllegalArgumentException` for a problem whose solutions cannot be configured. The overloads that take the number of variables of a real-coded problem, or a `SolutionLayout`, instead of the problem check everything but the lattice size and the number of values of the SMS-EMOA points, which the `MOEAD` and `SMSEMOA` constructors then check before their servers start. `SolutionLayout.of(problem)` gives the layout of a problem, `SolutionLayout.real(n)` that of a real-coded one, and `layout.matches(SolutionVariables.layoutOf(solution))` tells whether a layout built by hand fits a solution. `describe()` gives the one-line summary, `layout()` the layout the file was read for, and `variation()` the operators of each segment, whose `createCrossover()` and `createMutation()` build them for the algorithm: the operators of the single segment of a flat problem, or a `SafeCompositeCrossover` and a `CompositeMutation` of those of each segment. `crossover()` and `mutation()`, typed as in 1.2, give them for a real-coded problem that is not composite, and throw `IllegalStateException` for any other; `SMSEMOAConfig`, new in 1.4.0, has neither, and holds its points as lists that cannot change. `ConfiguredMaster.createAlgorithm(host, port, problem, config)` builds the algorithm as step 2 above, for a problem of any encoding, once it has checked that the configuration was read for the layout of the problem's solutions: a configuration of another encoding or of other segments gets an `IllegalArgumentException` that gives both layouts, before anything is built. The check creates one solution, unless the problem is a `DoubleProblem`, whose configuration may have been read for any number of variables, as in 1.2. `AlgorithmConfig.fixedDuringRun(current, next)` lists the changes a running algorithm cannot take.

---

## 6. SLURM deployment patterns

The master runs as one job and the workers as a job array that starts when the master's job starts. They meet in a *run folder* that every node can read: the master writes `.master-endpoint` and `status.json` there (`-Djdisrest.dataPath`), and the workers read the endpoint file to find the master. The general pattern:

1. Build jdisrest once: `mvn -q -DskipTests package dependency:copy-dependencies -DincludeScope=runtime` leaves the classes in `target/classes` and every dependency in `target/dependency`, so no fat jar is needed; add your problem's jar or classes to the class path. Install the Python client (`pip install /path/to/jdisrest/python`) in a virtual environment the compute nodes can use.
2. Create the run folder with the configuration file (`run.properties`, for instance a copy of `examples/nsgaii.properties`) and check it with `ConfiguredMaster <problemClass> --check run.properties` before queueing anything.
3. Submit the master job, then the worker array with `--dependency=after:<master job>`: `after` starts the workers once the master's job has started (`afterok` would wait for it to end).
4. Any `.master-endpoint` left by an earlier run is deleted before the jobs are submitted (and again by the master job). The master job starts the master with a routable address and a port, and the master writes `.master-endpoint` atomically. Each worker waits for that file and works until the master answers `410 Gone`, or, if the master process has already exited, until it finds no master (section 8).
5. When the run ends (its budget is spent, or `POST /api/v1/stop`), the master writes `VAR.csv` and `FUN.csv` to the run folder, shuts down (which deletes `.master-endpoint` and makes the running workers stop) and exits; the job removes `.master-endpoint` again, in case the master was killed, and cancels the worker tasks still waiting in the queue.

```json
// .master-endpoint
{ "host": "10.0.0.1", "port": 55312, "url": "http://10.0.0.1:55312" }
```

`submit.sh`, run on the login node from the run folder:

```bash
#!/bin/bash
module load java                 # site-specific: the module that provides Java 25
set -euo pipefail                # after module load, which some module systems break under set -u
JDISREST=/path/to/jdisrest
CP="$JDISREST/target/classes:$JDISREST/target/dependency/*:/path/to/my-problem.jar"

# Status 1 for a configuration the run would reject: nothing is queued then.
java -cp "$CP" es.unex.jdisrest.config.ConfiguredMaster com.example.MyProblem --check run.properties

# A worker can start as soon as the master's job does: remove a stale endpoint file now.
rm -f .master-endpoint

master=$(sbatch --parsable master.sh | cut -d';' -f1)
if ! workers=$(sbatch --parsable --dependency=after:"$master" --array=0-99 worker.sh | cut -d';' -f1); then
    scancel "$master"            # without workers the master would wait until its time limit
    exit 1
fi
echo "$workers" > worker_job     # master.sh cancels the pending ones when the run ends
echo "master $master, workers $workers"
```

`master.sh`:

```bash
#!/bin/bash
#SBATCH --job-name=jdisrest-master
#SBATCH --ntasks=1
#SBATCH --cpus-per-task=2
#SBATCH --mem=<memory>
#SBATCH --time=<time limit>
#SBATCH --output=master-%j.log
module load java                 # site-specific: the module that provides Java 25
set -euo pipefail
JDISREST=/path/to/jdisrest
CP="$JDISREST/target/classes:$JDISREST/target/dependency/*:/path/to/my-problem.jar"
RUN_DIR="$SLURM_SUBMIT_DIR"      # the run folder, shared by every node

# The address the workers use: the source address of the node's default route (8.8.8.8 is
# only looked up in the routing table; nothing is sent). A fast interface such as ib0 is not
# necessarily reachable from every node.
host=$(ip -4 route get 8.8.8.8 2>/dev/null \
    | awk '{for (i = 1; i < NF; i++) if ($i == "src") {print $(i + 1); exit}}' || true)
[[ -n "$host" ]] || host=$(hostname -I 2>/dev/null | awk '{print $1}' || true)
[[ -n "$host" ]] || host=$(hostname)
# A port above Linux's ephemeral range (32768-60999 by default, see
# /proc/sys/net/ipv4/ip_local_port_range), from which the node picks the local ports of its
# outgoing connections: a port in that range may be taken, and the master would not start.
port=$((61000 + RANDOM % 4000))

# A stale endpoint file would send the workers to a master that is gone.
rm -f "$RUN_DIR/.master-endpoint"

status=0
java -Djdisrest.dataPath="$RUN_DIR" -cp "$CP" es.unex.jdisrest.config.ConfiguredMaster \
    com.example.MyProblem "$host" "$port" "$RUN_DIR/run.properties" || status=$?

rm -f "$RUN_DIR/.master-endpoint"
if [[ -s "$RUN_DIR/worker_job" ]]; then
    scancel --state=PENDING $(cat "$RUN_DIR/worker_job") || true
fi
exit "$status"
```

`worker.sh`:

```bash
#!/bin/bash
#SBATCH --job-name=jdisrest-worker
#SBATCH --ntasks=1
#SBATCH --cpus-per-task=1
#SBATCH --mem=<memory of one evaluation>
#SBATCH --time=<time limit>
#SBATCH --output=worker-%A_%a.log
module load python               # site-specific: the module that provides Python 3.11 or later
set -euo pipefail
source /path/to/venv/bin/activate

# One thread per worker, as --cpus-per-task=1 asks, and matplotlib without a display.
export OMP_NUM_THREADS=1 OPENBLAS_NUM_THREADS=1 MKL_NUM_THREADS=1 MPLBACKEND=Agg

python -u -m jdisrest --evaluator my_problem:evaluate --code-dir /path/to/code \
    --endpoint "$SLURM_SUBMIT_DIR/.master-endpoint" --timeout 900 \
    --worker-id "worker-${SLURM_ARRAY_JOB_ID}-${SLURM_ARRAY_TASK_ID}"
```

Things to know:

- `-Djdisrest.dataPath=<dir>` controls where the master writes `.master-endpoint` and `status.json`; the master creates the directory if it is missing, and it must be visible to the worker nodes. The master deletes the `.master-endpoint` it wrote when it shuts down, but one that is killed (by `scancel` or its time limit) leaves it behind, and a worker uses an existing file at once, hence the `rm -f` in `submit.sh` and `master.sh`.
- A program with its own `main` (section 5) can replace `ConfiguredMaster` in `master.sh`: it must advertise the host and port the script computes and call `shutdown()` on the master once the result is written, because otherwise the REST server keeps the JVM alive after `run()` until the job's time limit.
- Each worker needs its own id (section 2.1). `worker.sh` builds one from the array job and task ids; a fixed `--worker-id` shared by the workers of an array would make them requeue each other's tasks.
- To stop the run early, from any machine that can reach the master: `url=$(python3 -c "import json; print(json.load(open('.master-endpoint'))['url'])")` and `curl -X POST "$url/api/v1/stop"`. The master writes `VAR.csv` and `FUN.csv` as at a normal end and exits, the workers stop (section 8), and `master.sh` cancels the pending ones. To change its settings instead, `curl -s "$url/api/v1/config" > new.properties`, edit the file and `curl --data-binary @new.properties "$url/api/v1/config"` (section 8); every change is saved in the traces folder.
- The master does not handle SIGTERM: at its time limit SLURM kills it before it writes `VAR.csv` and `FUN.csv`, and only the latest trace snapshot remains. Size `maxEvaluations` to the time limit, or stop the run with `POST /api/v1/stop` before it.
- If the port is already taken, the master fails at once without writing `.master-endpoint`: `ConfiguredMaster` logs `<problem> failed: java.lang.IllegalStateException: Could not start the REST server on port <port> — ...` and exits with status 1, and `master.sh` cancels the pending workers. Submit the run again.
- To add workers to a running master, submit another array with the same `--dependency=after:<master job>` and append its id to `worker_job`. A worker that is cancelled or preempted while evaluating posts no `/error`; the watchdog requeues its task once its heartbeats have stopped for 45 s, without counting it as a failure.
- Follow the run with `cat status.json` (written every 30 s) and, for the front itself, `python /path/to/jdisrest/python/tools/watch_front.py traces` on the login node ([`python/README.md`](../python/README.md)).
- Measure the memory and time of one evaluation (for instance with `/usr/bin/time -v`) to set `--mem` and `--time` of the workers. Each worker logs two lines per task; with thousands of workers, `--log-level WARNING` keeps the logs small.
- Workers on Windows, for instance in an HTCondor pool, need `PYTHONUTF8=1`: the worker's log lines contain non-ASCII characters (such as `→`), which a redirected cp1252 stderr writes as escapes or garbled text.

---

## 7. Internals

### 7.1 Class hierarchy

```
AbstractMaster<T, R>
│  pendingTaskQueue    — pending tasks (BlockingQueue)
│  completedTaskQueue  — evaluated tasks (BlockingQueue)
│  inFlightTasks       — assigned tasks (ConcurrentHashMap<taskId, task>)
│  workerRegistry      — known workers, when each was last heard from, and the one task it holds
│  failure limit, stop — failInFlightTask, setMaxTaskFailures, requestStop (TaskFailureTracker, StopRequest; no Spring)
│  readiness, shutdown — isReady, shutdown
│
├── GenerationalMaster<T, R>           — batch algorithms (dispatch a generation, wait for all)
│      implements GenerationalAlgorithm<T, R>   (interface with the generational loop)
│
└── SteadyStateMaster<T, R>            — on-demand algorithms (a new task whenever a worker asks)
       implements SteadyStateAlgorithm<T, R>    (interface with the steady-state loop)
    └── SteadyStateEvolutionaryAlgorithm<S>
        ├── algorithms.steadystate.NSGAII<S>
        ├── algorithms.steadystate.MOEAD<S>    — delegates weights and aggregation to MOEADWeights and MOEADAggregation (no Spring)
        ├── algorithms.steadystate.SMSEMOA<S>
        └── algorithms.steadystate.PAES<S>     — delegates its rules to PAESState (no Spring)
```

The protocol timing constants (heartbeat 15 s, worker timeout 45 s, watchdog cycle 30 s, long-poll 30 s) are centralized in `es.unex.jdisrest.util.Timings`. `RestWorker` derives its timeouts from them (`GET /next` waits for the long-poll plus 10 s; a heartbeat waits, and is retried after, a third of the heartbeat interval). The Python `Worker` cannot read them: if any of them changes, update its class constants too (`HEARTBEAT_INTERVAL`, `HEARTBEAT_TIMEOUT`, `HEARTBEAT_RETRY_DELAY` and `REQUEST_TIMEOUT`), keeping the read timeout of a task request above the long-poll (section 2.2). They are compile-time constants, so Java code compiled against them keeps the old values until it is recompiled.

`MasterFacade` (a static class) is the bridge between the Spring beans (controllers, watchdog) and the active master instance. Beans never import `SteadyStateMaster` or `GenerationalMaster` directly; they call `MasterFacade.claimNextTask()`, `submitResult()`, `failInFlightTask()`, `requestStop()`, etc., which delegate to the active instance. It also holds the `ConfigurationHandler` of `/api/v1/config` (`setConfigurationHandler`), the evaluation budget of the status report (`init`, `setMaxEvaluations`) and the `status.json` writer, which `shutdown()` stops (`stopStatusFileWriter`). The REST server starts in `AbstractMaster`'s constructor, on the calling thread, before the master has registered itself with the facade and before the subclass constructors have run; requests in that window find no master, or one that is not ready (section 7.5), and are answered accordingly.

### 7.2 Life cycle of a task

```
Master                                  REST API                  Worker
──────                                  ────────                  ──────
createInitialTasks()                    [algorithm thread]
  → pendingTaskQueue.add(task) for each
initProgress()                          (from now on isReady() is true)

                                  GET /tasks/next
                            ←──────────────────────── (long-poll 30s)

TaskController.getNextTask():           [virtual thread]
  → 410 if finished or stopped
claimNextTask(workerId)
  → request = requested(workerId)       (numbered as it arrives)
  → null (204) until isReady(), and once a stop is requested or the loop has ended
  ← pendingTaskQueue.poll()
  → if empty, still running and not given up: createNewTask()
    (two children: one returned, the spare queued)
  → if still nothing and not given up: pendingTaskQueue.poll(30s)
  → handOut(workerId, request, task):
      if the worker has sent a newer request: task back to the queue, null (204)
      inFlightTasks.put(taskId, task)
      workerRegistry[workerId].currentTaskId = taskId
      (the worker's previous task, if still in flight, is requeued)

                                  200 OK {taskId, variables}
                            ──────────────────────────────►

                                                          variables = task.variables
                                                          f = evaluate(variables)

                                  POST /tasks/{id}/result
                            ←────────────────────────────

TaskController.submitResult():          [virtual thread]
  ← inFlightTasks.get(taskId)
  → validates the payload; if invalid: 422 and failInFlightTask(taskId, workerId):
      requeued, or discarded after the failure limit (ignored if another worker holds it);
      404 and nothing counted once a stop is requested or the loop has ended
  → MasterFacade.submitResult(taskId, workerId, recorder)
     → inFlightTasks.remove(taskId)     (404 if no longer in flight)
     → currentTaskId = -1 for every worker that pointed at the task
     → if a stop is requested or the loop has ended: 404, nothing recorded
     → recorder: writes variables (optional), objectives and constraints into the solution
     → completedTaskQueue.add(task)

run() loop                              [algorithm thread]
  ← waitForComputedTask()               (completedTaskQueue; null after a stop)
  → processComputedTask(task): archive, population, ranking + crowding
  → updateProgress(): attributes for the stopping criterion, traces
  → [repeat until the stopping criterion is met or a stop is requested]
```

Task creation is demand-driven: in a steady-state master the REST thread that serves `GET /tasks/next` creates the task when the queue is empty, and `processComputedTask` never creates one. `inFlightTasks.remove(taskId)` is the single point that decides what happens to a task in flight: whichever of a result, a failure, the watchdog or a new claim of the same worker removes it first owns it, and the others find nothing to do. A result is written into the solution only after it has won that removal.

A `POST /error`, a rejected result and a task that cannot be serialized all go through `AbstractMaster.failInFlightTask(taskId, workerId)`, which ignores a report from a worker that no longer holds the task (section 2.4) and otherwise calls `failInFlightTask(taskId)`: that one requeues the task or, at the failure limit, discards it (section 2.3). Once the master needs no more results (`needsNoMoreResults()`: a stop has been requested, or `runEnded()`, which `SteadyStateEvolutionaryAlgorithm` reports once its loop has ended), it only takes the task out of flight and forgets its failures, and `failInFlightTask(taskId, workerId)` returns `false`; the same predicate makes `submitResult` refuse results, `claimNextTask` hand out nothing and the watchdog drop the tasks of silent workers. It is not `isFinished()`, which REST threads may see `true` while the loop still waits for the result that lets it notice its stopping criterion (a criterion installed with `setTermination`, section 7.5): refusing that result could hang the run. The deprecated `requeueInFlightTask(taskId)` of earlier versions delegates to `failInFlightTask(taskId)` and counts as a failure too (nothing after a stop or the end). The framework calls only `failInFlightTask`, so a subclass written for 1.1 that overrode `requeueInFlightTask` must move that code to `failInFlightTask(long)` or `onTaskDiscarded`. Likewise the REST layer calls the three-argument `submitResult(taskId, workerId, recorder)`, so an override of the two-argument `submitResult(taskId, workerId)` written for 1.1 no longer sees the workers' results and must override the three-argument one. Whenever a task leaves flight, every worker's `currentTaskId` that points at it returns to `-1`. The watchdog moves the tasks of silent workers back to the queue without counting a failure (section 7.4). A `GenerationalMaster` queues a whole generation at once (`submitTasks`), and its `claimNextTask` only polls the queue.

### 7.3 Server-side long-polling

`TaskController.getNextTask()` uses `Mono.fromCallable()` on a scheduler of virtual threads (the `virtualThreadScheduler` bean of `MasterSpringApp`, one virtual thread per call), so it never blocks the Netty event loop, and any number of long-polls can wait at once without tying up platform threads or making a result wait behind them. The handlers of `/result` and `/error` run there too.

```java
return Mono.fromCallable(() -> {
               if (MasterFacade.isFinished()) {               // finished or stopped
                   return ResponseEntity.status(410).build();
               }
               var task = MasterFacade.claimNextTask(workerId, Timings.TASK_LONGPOLL_S);
               if (task == null) {
                   return ResponseEntity.noContent().build();  // nothing in time, or not ready yet
               }
               try {
                   return ResponseEntity.ok(toPayload(task.getIdentifier(), task.getContents()));
               } catch (RuntimeException e) {                 // e.g. a NaN variable
                   MasterFacade.failInFlightTask(task.getIdentifier(), workerId);
                   return ResponseEntity.internalServerError().build();
               }
           })
           .subscribeOn(scheduler);                           // the virtual-thread scheduler
```

`SteadyStateMaster.claimNextTask()` first takes a queued task or creates one (section 7.5), so a steady-state worker practically never waits; the long-poll, `pendingTaskQueue.poll(timeout, SECONDS)` for up to 30 s, is only a fallback for when no task can be created. `GenerationalMaster.claimNextTask()` always long-polls, because only `submitTasks()` fills its queue. If no task arrives in that time, the method returns `null` → the controller responds `204`. Both return `null` at once, without a long-poll, while the master is not ready (`204`, ask again). Once it needs no more results (a stop or, for `SteadyStateEvolutionaryAlgorithm`, the end of the run) they return `null` at once and drop a task obtained meanwhile: the worker gets `204`, then `410` on its next request.

Both number each request as it arrives (`requested(workerId)`, one counter for all workers). A worker sends its next request only once the previous one has been answered or has timed out on its side, so a newer request of the same worker means that nobody waits for the answer to the older ones: they have been given up (`isGivenUp(workerId, request)`). That happens when the master is slow to serve, typically while it creates tasks for many workers that asked at once, and the workers' 40 s run out. A request given up creates no task and skips the long-poll, and a task it obtains all the same, from the queue or from the long-poll, goes back to the queue through `handOut(workerId, request, task)`, which checks and hands out in one atomic step for that worker. The worker's newer request is served as usual. Without the numbers, the older request would take a task that nobody receives, which would stay in flight until the worker's next request took it back; and if it were served after the newer request, it would also take back the task the worker is evaluating, wasting that evaluation. A subclass that writes its own `claimNextTask` should number its requests and call `handOut` too; `recordDispatch(workerId, task)`, which earlier versions called, still hands a task out, as to the worker's newest request.

### 7.4 Watchdog

`WatchdogScheduler` runs every 30 s (`Timings.WATCHDOG_INTERVAL_MS`) via `@Scheduled`:

```java
@Scheduled(fixedDelayString = "#{T(es.unex.jdisrest.util.Timings).WATCHDOG_INTERVAL_MS}")
public void checkDeadWorkers() {
    MasterFacade.requeueOrphanTasks(Timings.WORKER_TIMEOUT_S);   // 45 s without heartbeat
}
```

`requeueOrphanTasks()` looks for workers whose `lastSeen` (their last heartbeat, task request or accepted result) exceeds the threshold, moves their tasks from `inFlightTasks` back to `pendingTaskQueue`, and removes the worker from the registry. After a stop or the end of the run it drops those tasks instead, since nobody would hand them out, and logs `Dropping task 42 from dead worker w-07 — the run needs no more results`. Each removal is one atomic step, so a worker whose heartbeat or request lands at that moment is either kept or registered afresh, never removed together with a task it has just been given. When it removes workers, the master logs `Watchdog: N worker(s) removed. Active workers: ... | Pending tasks: ... | In-flight tasks: ...`, and forgets the numbers of their requests (section 7.3), so they do not pile up over a long run with many short-lived workers. If the original worker delivers the task before another worker has claimed it, it receives a `404` and should log a warning without retrying; once another worker holds the task (same id), the late result is accepted and the second worker's result gets the `404`. A `POST /error` (or a result rejected with `422`) that the original worker sends after another worker has claimed the task is ignored (section 2.4), so it cannot count against the new dispatch; a result rejected with `400`, `413` or `415` counts whoever sent it (section 2.3). These requeues do not count towards the failure limit of section 2.3, because a worker can die for reasons unrelated to its task (a preempted SLURM job, an evicted HTCondor job). A task whose evaluation itself kills the worker is therefore retried without limit, one watchdog timeout each time.

### 7.5 Steady-state synchronization

`SteadyStateMaster.claimNextTask()` uses double-checking with `synchronized` to prevent two concurrent requests from generating duplicate tasks:

```java
long request = requested(workerId);                  // numbered as it arrives (section 7.3)
if (needsNoMoreResults() || !isReady()) return null; // 410 on the next request, or 204 until ready
T task = pendingTaskQueue.poll();
if (task == null && !isGivenUp(workerId, request) && stoppingConditionIsNotMet()) {
    synchronized (taskCreationLock) {
        if (!isGivenUp(workerId, request)) {         // the worker may have asked again meanwhile
            task = pendingTaskQueue.poll();          // another thread may have queued a spare
            if (task == null && stoppingConditionIsNotMet()) {
                task = createNewTask();
            }
        }
    }
}
if (task == null && !isGivenUp(workerId, request)) {
    task = pendingTaskQueue.poll(timeoutSeconds, TimeUnit.SECONDS);   // long-poll fallback
}
if (task == null || needsNoMoreResults()) {
    return null;                                     // nothing, or a stop or the end arrived meanwhile
}
return handOut(workerId, request, task) ? task : null;  // in flight, unless given up meanwhile
```

Tasks are therefore created on the virtual threads of the REST handlers, one at a time under `taskCreationLock`, while the algorithm thread processes results. When many workers ask at once, their requests queue up for the lock, and those that wait longer than their workers' 40 s are given up by the time they get it: they create nothing, so the master does not fall further behind creating tasks nobody receives.

**Readiness.** The REST server answers from the moment the constructor starts it, but the algorithm can only serve workers once `run()` has built its initial state. `isReady()` (in `AbstractMaster`, `true` by default) tells the REST layer when that is: while it is `false`, `claimNextTask` hands out nothing (`204`), `isFinished()` is `false` without consulting the stopping condition unless a stop was requested, `GET /api/v1/status` and `status.json` report the run as running, and `POST /api/v1/config` answers `503`. `SteadyStateEvolutionaryAlgorithm` returns `false` from its constructor until `initProgress()` has filled the `attributes` its termination reads (just after the initial tasks are queued), and `true` from then on, and also once `run()` has finished, even after a failure. Until then its `stoppingConditionIsNotMet()` answers `true` on REST threads without consulting the termination, which jMetal's criteria cannot evaluate on missing attributes. An override of `isReady()` must be thread-safe, cheap and safe to call on a half-built object: REST threads call it before the subclass constructors have run. An override of `initProgress()` should call `super.initProgress()`; one that does not still makes the master ready at the algorithm thread's first check of the stopping condition. `attributes` is a `ConcurrentHashMap`, because REST threads read it while the algorithm thread writes it, so it rejects `null` values.

Inside `SteadyStateEvolutionaryAlgorithm`, `population` and `populationSignatures` are only read and changed inside `synchronized (population)`. `createNewTask()`, which runs on REST threads, reads `crossover` and `mutation` under that lock, and `setVariation(crossover, mutation)` replaces them under it, so no task mixes an old operator with a new one; tasks already created, including the spare child in the queue, keep their solutions. `setTermination(termination)` replaces the stopping criterion from the next check on. Once the loop has found the old criterion met, or `run()` has finished, it cannot reopen the run: it changes nothing and returns `false`; the two cannot cross, so a criterion installed with `true` is the one the loop checks next. A criterion that is already met stops task creation at once, but the loop only notices it with the next result, so callers that change an evaluation budget should only accept one above `getEvaluations()`, the results processed so far, which any thread can read (only the algorithm thread writes `evaluations`), and call `requestStop()` if the run reaches it while they install it. The budget of the status report is separate: `MasterFacade.setMaxEvaluations(int)` updates it, so that `progress` and the ETA follow. `AlgorithmReconfiguration` (section 5) does all of this for `POST /api/v1/config`.

### 7.6 Adding an algorithm

1. Extend `SteadyStateEvolutionaryAlgorithm<S>`. It is a complete algorithm already: `createInitialTasks()` asks for `populationSize` solutions through `createInitialSolutions(count)`, `createNewTask()` mates two parents of the selection and mutates copies of both children, filtering exact duplicates, and `processComputedTask()` keeps the best `populationSize` solutions by ranking and crowding. The selection must return two parents: `es.unex.jdisrest.operator.NaryTournamentSelection` does, jMetal's class of the same name does not.
2. Override `processComputedTask(task)` with the logic that integrates the solution into the population. It runs on the algorithm thread only, which is the only writer of `evaluations`. Change `population` inside `synchronized (population)`, because REST threads create tasks from it at the same time, and keep `populationSignatures` in step: `createNewTask()` uses it to reject duplicates, so add the key of every solution that enters and remove that of every solution that leaves (`solutionKey(s)`), or call `rebuildPopulationSignatures()` inside the lock.
3. Optionally override `createNewTask()` to customize the generation strategy. It runs on REST threads: read `crossover` and `mutation` inside `synchronized (population)`, which `setVariation` also takes. While the algorithm cannot mate yet, because too few results have come back, take the solution of the task from the protected `createStartingSolution()`, inside that lock: it gives a random solution or, in a run started from given solutions (section 3), a child of them, as in `MOEAD` and `PAES`. It may queue a spare offspring in `pendingTaskQueue`. Take the children with the protected static `child(offspring, i)`, which gives the last child when a crossover returns fewer than `i + 1` and throws `IllegalStateException` when it returns none, and mutate copies, never the crossover's output itself. jMetal's `DifferentialEvolutionCrossover` does not fit here: it needs three parents and a current solution.
4. Optionally override `createInitialTasks()` for an algorithm that does not start from `populationSize` solutions; build them with `createInitialSolutions(count)` to keep the given solutions and the warm start with its copy into the traces, both in section 3 (PAES asks for 1, and MOEA/D for `populationSize`, which it maps to its subproblems). An override that creates its solutions otherwise ignores the given solutions and has no warm start.
5. If the algorithm keeps state about tasks in flight (for example MOEA/D's map from task to subproblem), override `onTaskDiscarded(task)` to release it: a task discarded after the failure limit never reaches `processComputedTask`. It runs on the REST thread that handled the failure, concurrently with the algorithm thread, so it must be thread-safe and fast; it need not call `super`, because the framework's own accounting does not depend on it. `MOEAD` is the in-tree example.
6. The stop and the start-up window need no code. `stoppingConditionIsNotMet()` already includes the stop, the end of `run()`, the optimum the problem declares (section 3), the stagnation criterion if one is set (section 5) and readiness (section 7.5); an override should combine its own condition with `super.stoppingConditionIsNotMet()`. A subclass that overrides `waitForComputedTask()` must take its results from `super.waitForComputedTask()`, which checks each one against that optimum, and must return `null` once `isStopRequested()` is `true`, because no result arrives after a stop and a plain `take()` would hang `run()`; the default `run()` loop ends on a `null`. An override of `run()` must call `super.run()` or end its loop on a stop as well.
7. `setVariation`, `setTermination` and `getEvaluations` let a `ConfigurationHandler` change the operators and the budget of the running algorithm. Settings of your own need a method that checks every argument before it changes anything, under the population lock, as `PAES.reconfigure` and `MOEAD.reconfigure` do.
8. Keep the rules of the algorithm in a class without Spring (package-private unless users need it), as `PAESState`, `MOEADWeights`, `MOEADAggregation`, `TaskFailureTracker` and `StopRequest` do: the constructor of every master starts the REST server, so the master itself cannot be built in a unit test. Check the constructor arguments before calling `super(...)`, which starts the server, so that a wrong argument fails at once instead of leaving a live server behind (Java 25 allows statements before `super`): the program has no reference to the half-built master, so nothing can shut that server down. In this repository an integration test can build one: `EndOfRunScenario` starts a master on port `0` (a free port) and plays its workers over HTTP, and `EncodingRunScenario` runs a whole budget on such a master with two in-process `RestWorker`s and the command-line worker of the Python package, for one encoding per subclass (`DoubleRunIT`, NSGA-II on the real-coded `ZDT1` from `examples/nsgaii.properties`; `IntegerRunIT`, MOEA/D on the integer `NMMin` from `examples/integer.properties`; `BinaryRunIT`, NSGA-II on the binary `ZDT5` from `examples/binary.properties`; `MixedIntegerDoubleRunIT`, PAES on jMetal's integer and real `MixedIntegerDoubleProblem` from `examples/composite.properties`; `CompositeSmsemoaIT`, SMS-EMOA on an integer and binary composite, built by hand; `BinarySegmentsRunIT`, MOEA/D on a composite of two binary segments, which travels with `encoding` `"binary"`, from a file with the operators of each segment under its default name; `MixedRunIT`, PAES on an integer, real and binary composite from a file with the operators of each segment, whose configuration it changes with `POST /api/v1/config` before the first result). Each checks the layout of every vector the Python evaluator receives and the Python types of its values, then reads the traces with `watch_front.py --once`, which must keep their integers and bit strings as written and save their reals as Python writes them (section 7.7): the workers of `DoubleRunIT` and `MixedIntegerDoubleRunIT` set a real of 1/3000, which Java writes as `3.333333333333333E-4` and Python as `0.0003333333333333333`, to tell the two forms apart. `ConfiguredMasterRunIT` runs the launcher itself (`ConfiguredMaster.run`, section 5) on a free port for a composite whose segments have names of their own, with an in-process `RestWorker`: it changes the configuration through the handler the launcher registers, counts the solutions the launcher creates, and reads the `VAR.csv` and `FUN.csv` it writes to the working directory of the integration tests, `target/it-workdir`. The Python worker needs Python 3.11 or later with `requests` (`python3` or `python` on the `PATH`, or `-Djdisrest.test.python=<interpreter>`); without one the runs go on with the Java workers, and the tests that need Python are skipped, saying why. Their subclasses end in `IT`, which `mvn verify` runs (not `mvn test`), each class in a JVM of its own, because a master registers itself in static singletons; they run only when the system property `jdisrest.it` is `true`, which Failsafe sets (set it yourself to run one from an IDE).
9. The traces need no code either: `updateProgress()` calls the public `saveTrace()` after every processed result, and `run()` calls it once more when the loop ends, for the final snapshot (section 7.7). An override of `saveTrace()` is called that last time too. Override `populationTraceSnapshot()` instead to change what `VAR_<n>.csv` / `FUN_<n>.csv` hold (PAES writes its archive there).

```java
public class MyAlgo<S extends Solution<?>> extends SteadyStateEvolutionaryAlgorithm<S> {

    public MyAlgo(String host, int port, Problem<S> problem,
                  int populationSize, CrossoverOperator<S> crossover,
                  MutationOperator<S> mutation, Termination termination,
                  String tracesFolder) {
        super(host, port, problem, populationSize, crossover, mutation,
              new NaryTournamentSelection<>(),       // es.unex.jdisrest.operator's: two parents
              new DominanceWithConstraintsComparator<>(),
              termination, tracesFolder);
    }

    /** Fills the population, then replaces the first member the offspring dominates. */
    @Override
    @SuppressWarnings("unchecked")
    public void processComputedTask(ParallelTask<S> task) {
        evaluations++;
        S offspring = (S) task.getContents().copy();
        archive.add((S) offspring.copy());       // its own copy: the archive writes attributes outside the lock
        synchronized (population) {
            if (solutionInThePopulation(offspring)) {
                return;                          // an exact copy of a member
            }
            if (population.size() < populationSize) {
                population.add(offspring);
                populationSignatures.add(solutionKey(offspring));
                return;
            }
            for (int i = 0; i < population.size(); i++) {
                if (dominanceComparator.compare(offspring, population.get(i)) < 0) {
                    populationSignatures.remove(solutionKey(population.get(i)));
                    population.set(i, offspring);
                    populationSignatures.add(solutionKey(offspring));
                    break;
                }
            }
        }
    }
}
```

**Generational algorithms.** jdisrest ships no concrete generational algorithm; `GenerationalMaster` is the skeleton for one. Its default `run()` submits the initial tasks, waits for them, and then calls `evolution(population)` until the run is over, always with the same list, so `evolution` must update that list in place, submit the next generation with `submitTasks` and wait for it with `waitForEvaluatedTasks`. Call `submitTasks` exactly once per generation, with exactly `populationSize` tasks: the call resets the count of tasks discarded in the generation, and the wait ends when `populationSize` tasks have been evaluated or discarded. `waitForEvaluatedTasks()` can therefore return fewer than `populationSize` tasks, in completion order: one less for each task discarded after the failure limit, and only those already received when a stop is requested (it notices the stop within about a second). Do not index the results by position. The first `submitTasks` call checks the solution of its first task with `SolutionVariables.layoutOf` (section 7.7) and throws `IllegalArgumentException`, queueing nothing, when it cannot travel to the workers: otherwise every task would fail with a `500` when a worker claims it and be discarded, and a run with an evaluation budget would never end. The stop needs no code here either: `isFinished()` and the default `run()` loop check it. The default `run()` also ends, before the next `evolution()`, when its thread is interrupted, and leaves the interrupt flag set, so the caller can tell an interrupted run from a finished one.

### 7.7 Variable encodings and the wire

`es.unex.jdisrest.util.SolutionVariables` is the only place where a jMetal solution becomes a flat numeric vector or is rebuilt from one. `TaskController`, `RestWorker`, `PythonSolutionListEvaluator` and the duplicate filter (`solutionKey()`) all go through it, and so do the composite trace writer for its integer and real segments and `TraceReader`, which reads the traces back.

- `layoutOf(solution)` reads the shape of the vector as a `SolutionVariables.VectorLayout`: whether the solution is a composite, and for each segment its `Encoding` (`INT`, `DOUBLE` or `BINARY`), its width (its variables, or the bits of a binary segment) and the length of each binary variable. Every width the class uses comes from it, so the payload, the worker's check of it (section 4.1) and the conversions agree; `width()`, `wireName()`, `segmentSizes()`, `wireSegmentEncodings()` and `bitsPerVariable()` give what the payload carries (section 2.2), and `size(solution)` is its width. The length of a binary variable is `getBinarySetLength()`, the one it was created with: `BitSet.length()` would give 4 for `00110` and 0 for `00000`. A binary variable of no bits is rejected: it would take no position in the vector, and its empty token in a trace could not be told from a missing one.
- `flatten(solution)` copies the variables into a new `List<Number>`, concatenating composite segments in declaration order and keeping `Integer`/`Double` element types, so Jackson emits `5` for integer variables and `5.0` for real ones; a binary variable gives one `Integer` `0` or `1` per bit of its length, bit 0 first. A `null` variable, or one of another type than its segment's encoding, raises `IllegalArgumentException` with its position, which for a binary variable is that of its first bit. Non-finite values are copied as they are (they are valid duplicate keys and trace values); `checkFinite(values)` tells whether a vector can travel as JSON numbers, and the controller fails a task whose vector cannot (section 2.2).
- `apply(solution, values)` writes a vector back. Each value is converted to the type of the destination variable (`intValue()` / `doubleValue()`, or a bit), never trusting the type Jackson chose from the JSON text (`5` → `Integer`, `5.0` → `Double`, big values → `Long`), and each binary variable is replaced by a new `BinarySet` of its length, so a set that an operator shares with another solution is never written into. It validates first and writes afterwards, so a rejected vector leaves the solution untouched: wrong length, `null`, non-finite, non-integral for an integer variable (tolerance `1e-9`), `int` overflow and anything but 0 or 1 for a bit (`1.0` and `0.9999999999` are 1) all raise `IllegalArgumentException` with the offending index. `convert(solution, values)` does the same conversion without writing.
- `checkBounds(solution, convert(solution, values))` checks a vector that comes back from outside, such as a Lamarckian repair, against the bounds of the variables it would overwrite: inclusive, without tolerance, for `IntegerSolution` and `DoubleSolution` variables and such segments of a composite; other solution types declare no bounds, and a bit has none beyond its 0 or 1. It returns the reason or `null`; the controller (section 2.3) and the local evaluator ([Local mode](#local-mode)) reject such a vector. `apply` itself does not check bounds.
- `wireEncoding(solution)` / `segmentEncodings(solution)` produce the `encoding` and `segmentEncodings` fields of section 2.2. The controller omits both for all-integer solutions, and `bitsPerVariable` for solutions without binary variables.
- Supported types: `IntegerSolution`, `DoubleSolution`, `BinarySolution`, `CompositeSolution` of those (not nested). Any other solution is accepted only if its variables are all `Integer`, all `Double` or all `BinarySet` at runtime (integer permutations); otherwise `IllegalArgumentException` names the class. `SteadyStateEvolutionaryAlgorithm.run()` performs this check on one `problem.createSolution()` before dispatching anything, and `GenerationalMaster.submitTasks` on the first solution it queues (section 7.6), so an unsupported encoding, or a binary variable of no bits, fails at start-up rather than once per task.

**Duplicate filter.** `SteadyStateEvolutionaryAlgorithm.solutionKey()` returns `flatten(solution)` and `populationSignatures` compares keys element by element. A key is a copy of the values, the bits of a binary variable included, so a mutation that flips the bits of a population member in place, as jMetal's `BitFlipMutation` does, cannot change a key already stored; the member's `BinarySet`s would, and `BinarySet.equals` ignores the declared length besides. With integer and binary encodings this rejects every duplicate offspring. With real encodings two independently generated vectors are practically never bit-identical, so the filter only catches exact clones — offspring on which neither crossover nor mutation acted, which are the duplicates real-coded evolution actually produces. The retry loop in `createNewTask()` therefore exits on the first iteration for most real-coded offspring and `MAX_DUPLICATE_RETRIES` is never reached. Nothing else changes; a tolerance-based comparison was deliberately not added because it would need a per-variable scale.

**Traces.** A `VAR` row holds the variables of one solution, one token per jMetal variable: an integer or real variable as Java prints it (`3`, `0.25`, `1.0E-5`), a binary variable (`BinarySet`) as its bit string, bit 0 first and one character per bit of its length (`00110`). `TraceWriter` writes flat solutions with jMetal's `SolutionListOutput`, which joins the variables with the separator (a comma in every trace and result file jdisrest writes) and writes nothing else: `0.25,1.0E-5`, `3,-7` or `101,00110`. It writes composites with `CompositeSolutionListOutput`, which takes any number of segments of integer, real or binary variables, joins their variables with spaces whatever the separator, and adds the objectives and the constraints: `v0 v1 ... vN-1,[obj...],[con...]`, for instance `3 -7 0.25 101 00110,[1.0  2.0],[0.0]`. A `FUN` row holds the objectives, joined by the separator. A variable reads the same in both forms, and the rows do not depend on how the variables travel to the workers. Rows end with the platform's line separator, CRLF on Windows; the Python tools read both, and so does `TraceReader`, which reads either form back into solutions of a problem, as the warm start reads `iVAR.csv` (section 3). `TraceWriter.write` creates the folder of each of its two files, and the folders above it, when it does not exist; when it cannot, for instance because a file has the folder's name, it throws `UncheckedIOException` naming the folder and writes nothing.

`CompositeSolutionListOutput` formats every row before it opens either file, so a solution it cannot write (a segment of another type or a nested composite, a `null` variable or one of another type, a binary variable of no bits, whose empty token a reader could not tell from a missing one) throws `IllegalArgumentException`, naming the segment and counting the positions of the variables within it, before the `FUN` file is written. `TraceWriter.check(solution)` returns that reason, or `null`, without writing anything. It applies the same rules to the variables of a flat binary solution, since jMetal's writer would write a variable of no bits as an empty token (`101,,00110`); any other flat solution can be written. The local NSGA-II calls it on its first solution ([Local mode](#local-mode)). `python/tests/data/traces` holds the traces of every shape of solution, flat and composite, which `TraceWriterTest` writes and `TraceReaderTest` and the tests of the Python tools read, so the format is pinned on both sides.

With a traces folder, `saveTrace()` writes a snapshot every `populationSize × traceCadence` evaluations (`setTraceCadence(cadence)`, 1 by default; the product is computed in `long`): the archive to `aVAR_<n>.csv` / `aFUN_<n>.csv`, the distance-based subset of at most `populationSize` members the archive returns, infeasible ones included, and the population (`populationTraceSnapshot()`) to `VAR_<n>.csv` / `FUN_<n>.csv`, where `n` is the number of results processed. When the loop of `run()` ends normally (the termination is met, a stop is requested or the thread is interrupted), it writes a final snapshot whatever the count, unless that count was just written or no result was processed, so the traces end with the last state of the run even when the budget is not a multiple of the period. A run that throws writes no final snapshot, and a final snapshot that cannot be written is logged at ERROR (`Could not write the final trace snapshot (...) — the result is not affected`) without failing the run. The local NSGA-II writes the same files every `traceCadence` generations, and a final snapshot too. The final `aFUN_<n>.csv` falls between the regular ones, so a tool that only reads every `N` evaluations skips it.

---

## 8. Monitoring and control

Once the master is up, two endpoints report progress (`GET /api/v1/status` and `GET /api/v1/workers/status`), one reads and changes the configuration (`GET` and `POST /api/v1/config`) and one stops the run (`POST /api/v1/stop`). Like the rest of the protocol they have no authentication: anyone who can reach the master's port can change or stop the run. Spring Boot's `GET /actuator/health` also answers on the master's port (`{"status":"UP", ...}`), as a liveness check.

### `GET /api/v1/status`

Lightweight snapshot with global progress. Meant for monitoring scripts and external dashboards.

```json
{
  "running": true,
  "finished": false,
  "evaluations": 12500,
  "maxEvaluations": 25000,
  "progress": 0.5,
  "elapsedSeconds": 3621,
  "estimatedSecondsRemaining": 3621,
  "aliveWorkers": 42,
  "inFlightTasks": 42,
  "pendingTasks": 0,
  "discardedTasks": 0
}
```

`evaluations` counts the results the master has accepted, those still queued for the algorithm included; `finished` is `true` once the stopping criterion is met or a stop has been requested. Before the master is ready (section 7.5) the run is reported as running and not finished. Once a stop has been requested or, with the bundled algorithms (`SteadyStateEvolutionaryAlgorithm` and its subclasses), the algorithm has ended its run, the master needs no more results: a result that arrives is refused with `404` and not counted, and `evaluations` counts only the results the algorithm used. The results accepted while it was still processing earlier ones and still queued at that point, which it never processes, are left out (they still show as `queuedResults` in `GET /api/v1/workers/status`). There are usually none or a few, but possibly many when the workers together deliver results faster than the algorithm processes them (cheap evaluations, many workers), so `evaluations` can drop at that point. A run that ends on its budget therefore reports `maxEvaluations`: the results the algorithm used, which `getEvaluations()` returns and `ConfiguredMaster` logs. `progress` is `evaluations / maxEvaluations`, clamped to [0, 1], and `estimatedSecondsRemaining` extrapolates it, `elapsedSeconds / progress × (1 − progress)`: it is never negative, `0` once the accepted results have reached the budget while the run has not finished yet, and `-1` until `progress` passes 1 %, once the run has finished, or before any time has elapsed. `elapsedSeconds` counts from `MasterFacade.init`, and is `0` before it. `discardedTasks` counts the tasks discarded after reaching the failure limit (section 2.3): any value above zero means some solutions could not be evaluated, and the master log names them (`[task-42] Failed evaluation 3 of 3 — discarded; its variables were [...]`). A `discardedTasks` that keeps growing while `evaluations` stays still means that every evaluation fails, for instance because the workers evaluate another problem. Fields added in later versions go last; Java clients that bind this JSON to a class with the ten fields of jdisrest 1.1 must ignore unknown properties (Jackson 2 fails on them by default); in the other direction, `StatusSnapshot` reads the JSON of a 1.1 master, which has no `discardedTasks`, as `0`.

### `GET /api/v1/workers/status`

Per-worker details — useful for debugging workers that get stuck:

```json
{
  "aliveWorkers": 42,
  "totalEvaluations": 12500,
  "totalDispatched": 12750,
  "pendingTasks": 0,
  "inFlightTasks": 42,
  "queuedResults": 8,
  "workers": {
    "worker-py-01": { "address": "node01", "currentTaskId": 1234, "lastSeen": "2026-10-02T10:41:07.512Z", "workerId": "worker-py-01" },
    "worker-py-02": { "address": "node02", "currentTaskId": -1, "lastSeen": "2026-10-02T10:41:09.033Z", "workerId": "worker-py-02" }
  }
}
```

The keys always come in this order, and the workers are sorted by id; the registry includes workers that may now be considered dead, until the watchdog removes them. `totalEvaluations` is the `evaluations` of `GET /api/v1/status`, and `queuedResults` the results waiting for the algorithm thread: after a stop or the end of the run the algorithm never processes them, and `totalEvaluations` leaves them out. `currentTaskId = -1` indicates an idle worker (waiting for a task or between evaluations): it returns to `-1` as soon as the worker's task leaves flight (its result is accepted, or it fails). `lastSeen` is the worker's last heartbeat, task request or accepted result, and `address` is `unknown` for a worker that asked for a task before its first heartbeat. Before a master exists every count is `0` and `workers` is empty.

### `GET` and `POST /api/v1/config`

Reads and changes the configuration of the running algorithm. Every master maps the endpoints, but they only work once the program has registered a `ConfigurationHandler` with `MasterFacade.setConfigurationHandler`, because only it knows how a configuration maps onto its algorithm. `ConfiguredMaster` registers `config.AlgorithmReconfiguration`, the handler for the configuration files of section 5 (NSGA-II, PAES, MOEA/D and SMS-EMOA):

```bash
url=http://10.0.0.1:8080
curl -s "$url/api/v1/config" > new.properties    # the configuration in use
# edit new.properties, for instance maxEvaluations or mutation.probability
curl -X POST --data-binary @new.properties "$url/api/v1/config"
```

`GET` returns the configuration in use as the text of a properties file (`text/plain`), with one active line per key (section 5), so editing a value where it appears and sending the text back changes that key. After a change it returns the text applied, comments included, with the earlier lines of a key it sets twice commented out. `POST` takes a complete properties file as the body, read as UTF-8 whatever its content type (a leading byte order mark is fine, bytes that are not UTF-8 are rejected), and replaces the configuration: a key left out takes its default value, as at the start (leaving out `tracesFolder` asks for no traces, which a run cannot change to). The text is read for the run's problem: for the layout of its solutions (the operator keys of each segment, `k/n` over the size of each segment, section 5), and the MOEA/D lattice and the SMS-EMOA points against its objectives. The new operators and settings apply to the tasks created from then on, and MOEA/D's replacement settings and SMS-EMOA's box to the results that arrive. Section 5 lists what can change and what is fixed during a run.

Every change installs a `TerminationByEvaluations` with the new `maxEvaluations`, which must be greater than the evaluations already done, and passes it to `MasterFacade.setMaxEvaluations`, so the progress and the ETA of `/api/v1/status` follow it. Registering `AlgorithmReconfiguration` therefore implies an evaluation budget, whatever stopping criterion the algorithm was built with. Each change is recorded in the traces folder as `<name>_<evaluations>.properties` with a line in `configuration.log` (section 5), and logged as `Configuration changed after <evaluations> evaluations: <summary>`. The run goes on while the text is read, so its state is checked again just before the change; a new `maxEvaluations` that the run reaches while it is being installed ends the run as the budget would.

Responses of `POST`; every one but `200` has the body `{"error": "<reason>"}`:

| Status | When |
|---|---|
| `200 OK` | applied; the body is `{"applied": "<summary>"}` |
| `409 Conflict` | the run has already finished or been stopped, or has reached its budget, also when that happens while the change is being applied; nothing changes and nothing is recorded |
| `413 Content Too Large` | the body is longer than 1 MiB |
| `422 Unprocessable Content` | the configuration is wrong, changes a setting fixed during the run (`populationSize cannot change during a run (100 to 120)`), sets a `maxEvaluations` not above the evaluations already done, cannot be applied, or the body is not UTF-8; nothing changes |
| `500 Internal Server Error` | the handler failed in another way; the failure is logged |
| `501 Not Implemented` | the master registered no handler (`this master cannot change its configuration`); the body is not read |
| `503 Service Unavailable` | the master is not ready yet (`the master is not ready yet`: `run()` has not built its initial state, section 7.5); try again shortly |

`GET` answers `501` with the text `This master does not expose its configuration` when no handler is registered. The REST server starts in the algorithm's constructor, so both endpoints answer `501` until the program registers its handler; `ConfiguredMaster` does so just before `run()`.

A program that builds its algorithm from a configuration file by other means wires the same pieces before `run()`, for a problem of any encoding. `createAlgorithm` and the constructor of `AlgorithmReconfiguration` that takes any `Problem` each check that the configuration was read for the layout of the problem's solutions, creating one of them unless the problem is a `DoubleProblem`:

```java
var problem = new ZDT1();
Path file = Path.of("run.properties");
List<String> overrides = List.of();
AlgorithmConfig config = AlgorithmConfig.load(file, overrides, problem);
ConfigHistory history = ConfigHistory.of(file, overrides, config);         // throws IOException

var algorithm = ConfiguredMaster.createAlgorithm("10.0.0.1", 8080, problem, config);   // starts the REST server
MasterFacade.init(config.maxEvaluations(), 30);
history.recordStart(config);                                               // the copy and configuration.log
MasterFacade.setConfigurationHandler(new AlgorithmReconfiguration(algorithm, config, problem, history));
algorithm.run();
// then write the result and call algorithm.shutdown(), as in section 5
```

A handler of your own implements `ConfigurationHandler`: `current()` returns the text `GET` serves, and `apply(text)` validates and applies a new configuration (it gets `""` for an empty body) and returns a one-line summary. Both run on REST worker threads, off the event loop, concurrently with the algorithm and with each other, so they must be thread-safe. `apply` reports a wrong configuration with an `IllegalArgumentException` (`422`) and a run that cannot take a change any more with an `IllegalStateException` (`409`), and must change nothing then; any other exception is a `500`. `MasterFacade.setConfigurationHandler(null)` disables the endpoints again.

### `POST /api/v1/stop`

Finishes the run now, as if the stopping criterion had been met, so that it ends in order instead of being killed:

```bash
curl -X POST http://10.0.0.1:8080/api/v1/stop
```

- No more tasks are handed out: workers get `410 Gone` on their next request and shut down. A request already being served when the stop lands may still receive one task. A worker still evaluating when the master has shut down (`ConfiguredMaster` shuts it down and exits as soon as it has written the result, at a stop as at a normal end) finds no master instead: it stops after 3 failed heartbeats 5 s apart, typically 10 to 25 s after the shutdown, or after 5 failed requests 10 s apart. The command-line Python worker started from the endpoint file then exits with 0, because the shutdown deleted the file (section 4.2).
- The results of the evaluations still in flight are refused with `404`, which both bundled workers log and move past, and are not counted in `evaluations`. Results accepted before the stop that the algorithm had not processed yet are dropped, and `evaluations` leaves them out from then on. A failure report counts nothing: the task is neither requeued nor discarded, and a result that fails validation gets `404` rather than `422` (section 2.3).
- `run()` returns with the current result, exactly as at a normal end: a steady-state master stops waiting within 200 ms, a generational one within about a second, with the part of the generation it has. The caller writes the result: `ConfiguredMaster` writes `VAR.csv` and `FUN.csv` and exits with status 0; a program of your own does it as after a normal finish, for instance with `TraceWriter.write(algo.getResult(), "VAR.csv", "FUN.csv", ",")`. A stop before the first result leaves the result archive empty, and `getResult()` then returns an empty list. The steady-state algorithms write a final trace snapshot when `run()` returns (section 7.7), so the traces folder ends with the state the result comes from.

The response is `202 Accepted` with the `/api/v1/status` snapshot, already with `"finished": true`, or `503 Service Unavailable` if no master is running. Repeated requests are harmless; the master logs the first one:

```
Stop requested — finishing with the current result and discarding the 3 evaluations in flight
```

The stop does not end the process: the REST server and the `status.json` writer keep running until the program calls `shutdown()` (section 5) or exits. After a stop, `pendingTasks` can stay above zero, since tasks still queued are never handed out (after a stop nothing is requeued, neither by a late `/error` nor by the watchdog), and `POST /api/v1/config` answers `409`.

The endpoint calls `AbstractMaster.requestStop()`. `isFinished()` includes the request, so the workers are sent away whatever the algorithm's stopping condition says; `SteadyStateEvolutionaryAlgorithm`, the base of the bundled algorithms, includes it in `stoppingConditionIsNotMet()`, and the default `run()` loops of both `SteadyStateAlgorithm` and `GenerationalAlgorithm` end on it. Custom algorithms need no code of their own unless they override the waits (section 7.6).

### Startup and shutdown

The REST server starts in the algorithm's constructor, and every endpoint answers from then on. Until `run()` has built the initial state (`isReady()`, section 7.5):

- `GET /api/v1/tasks/next` answers `204` at once, and the workers ask again 5 s later;
- `GET /api/v1/status` and `status.json` report `"running": true`, `"finished": false`, with zero progress;
- `GET /api/v1/workers/status` works, and heartbeats register workers;
- `POST /api/v1/config` answers `503` (`501` until the program registers a handler);
- `POST /api/v1/stop` is taken: the run then ends as soon as it starts, and the workers get `410`.

`shutdown()` (section 5) ends the master: a run still going is stopped as by `POST /api/v1/stop`, `.master-endpoint` is deleted (if this master wrote it and no other master has replaced it), the server closes at once, cutting off the requests being served, so the workers get connection errors from then on and stop (section 4), and `status.json` gets a last snapshot with `"finished": true`. The master logs `Master endpoint <file> deleted`, `REST server closed`, and `Stop requested` only when the run was still going. From then on another master can be built in the same JVM, and takes its place (section 5, *One master at a time*).

### `status.json` file

If `MasterFacade.init(maxEvals, statusFileIntervalSec)` is called with an interval > 0, the master writes the same payload as `/api/v1/status` to `status.json` under `-Djdisrest.dataPath` (the folder is created if needed), atomically, so a reader never sees a partial file. Useful when the worker nodes have access to a shared filesystem but not to the compute node's network (the typical case on HPC clusters with login nodes). `ConfiguredMaster` writes it every 30 s. To follow the Pareto front of a run rather than its counters, `python/tools/watch_front.py` reads the traces folder (see [`python/README.md`](../python/README.md)).

The first write happens at once, inside `init`, and reports the run as running even though `run()` has not started yet (see [Startup and shutdown](#startup-and-shutdown)). A snapshot that cannot be built (for instance a stopping criterion that throws) and a file that cannot be written are each logged once, as `Could not build the status for status.json (further failures will be silent): ...` and `Could not write status.json (further failures will be silent): ...`, so a `dataPath` that cannot be written goes unreported after that warning: check that `status.json` appears. `shutdown()` writes a last snapshot, with `"finished": true`, and stops the writer, so the file ends with the final state of the run; the snapshot is taken after the REST server has closed and, with the bundled algorithms or after a stop, its `evaluations` are those the algorithm used (see `GET /api/v1/status`).

---

## 9. Changes in 1.2

What behaves differently from jdisrest 1.1. The task payload of an integer problem is still byte for byte the one of 1.0, the result body of a worker that changes no variable is unchanged, and new JSON fields are only added.

**Protocol and master**

- A task is discarded after 3 failed evaluations (`setMaxTaskFailures`) instead of being requeued forever, so a generational master can receive fewer than `populationSize` results per generation (section 7.6). `discardedTasks` is a new, last field of `GET /api/v1/status` and `status.json` (sections 2.3 and 8): Java clients that bind the status JSON to a copy of the 1.1 `StatusSnapshot` record must ignore unknown properties (Jackson 2 fails on them by default), and JSON written by 1.1 reads as `discardedTasks` `0`.
- New endpoints: `POST /api/v1/stop` and `GET`/`POST /api/v1/config` (section 8).
- Until the algorithm is ready, `GET /api/v1/tasks/next` answers `204` instead of `500`, `GET /api/v1/status` and `status.json` report the run as running, and `POST /api/v1/config` answers `503` (sections 2.2 and 7.5).
- A worker that asks for a task while its previous one is still in flight gets that one requeued, without a counted failure: worker ids must be unique per evaluation slot (sections 2.1 and 2.2).
- A failure report (`/error`, or a `422`) from a worker that no longer holds the task is ignored; a result without `workerId` is accepted; a result is written into the solution only after its task has left flight (sections 2.3 and 2.4).
- Lamarckian `variables` outside the bounds get `422` (section 2.3).
- A task whose payload cannot be built (a `null`, `NaN` or infinite variable, or any other exception) answers `500` and counts as a failed evaluation, where 1.1 sent the bad values as JSON strings or stranded the task (section 2.2).
- Request bodies up to 16 MiB (Spring's default was 256 KiB), and every Spring property can be overridden (section 5).
- The constructor throws when the REST server cannot start, instead of logging the failure and going on, and writes no `.master-endpoint`; Spring starts on the constructor's thread. A blank or wildcard host is replaced by a routable address, port `0` takes a free port, the `jdisrest.dataPath` folder is created, and `.master-endpoint` is written by Jackson, with an IPv6 address in brackets in its `url` (section 5).
- New `shutdown()`: it closes the server (at once: `server.shutdown=immediate`), writes a final `status.json` and deletes `.master-endpoint`; `ConfiguredMaster` calls it (section 5).
- Task handlers run on virtual threads instead of `boundedElastic` (section 7.3). `GET /api/v1/workers/status` has a fixed key order, sorted workers and no `500` without a master; the ETA is never negative; `currentTaskId` returns to `-1` whenever a task leaves flight; `status.json` logs snapshot and write failures separately (section 8).
- `failInFlightTask` replaces `requeueInFlightTask` (deprecated), and the REST layer calls `failInFlightTask(taskId, workerId)` and `submitResult(taskId, workerId, recorder)`: overrides of `requeueInFlightTask` and of the two-argument `submitResult(taskId, workerId)` no longer see the workers' reports, while `failInFlightTask(long)` is still called for every accepted failure (section 7.2).
- New extension points for masters and algorithms of your own: `onTaskDiscarded(task)`, to release the state kept about a task discarded after the failure limit (section 7.6); `requestStop()` and `isStopRequested()`, the stop behind `POST /api/v1/stop` ([`POST /api/v1/stop`](#post-apiv1stop) and section 7.6); `isReady()`, which keeps the workers waiting until `run()` has built its initial state (section 7.5 and [Startup and shutdown](#startup-and-shutdown)); `shutdown()` (section 5 and [Startup and shutdown](#startup-and-shutdown)); `populationTraceSnapshot()`, what the population traces hold (sections 7.6 and 7.7); and a `ConfigurationHandler`, registered with `MasterFacade.setConfigurationHandler`, which serves `GET`/`POST /api/v1/config` ([`GET` and `POST /api/v1/config`](#get-and-post-apiv1config)).
- `SolutionVariables`: a custom flat solution must hold only `Integer` or only `Double` variables, and `flatten` rejects `null` or foreign-typed variables (section 7.7).

**Algorithms**

- `getResult()` returns an empty list for an empty archive instead of throwing (every algorithm, and the local NSGA-II's `result()`).
- A final trace snapshot is written when the run ends; the trace period is computed in `long` (section 7.7).
- The external archive keeps copies of the results. A crossover that returns one child is applied to a second, independently selected pair for the second offspring; one that returns none fails with `IllegalStateException`. The duplicate-retry warning appears only when the last attempt was still a duplicate. New: `isReady()`, `observable()`, `child()`, `secondChild()`, `createInitialSolutions`, `setVariation`, `setTermination` and `getEvaluations`; `attributes` is a `ConcurrentHashMap` and rejects `null` values (sections 5 and 7.5).
- SMS-EMOA ranks with constraint-aware dominance, drops duplicates on arrival and survives a constant objective (section 5).
- MOEA/D: deterministic `SPREAD` or `LATTICE` weights in `weights.csv`, Tchebycheff's 10⁻⁴ for zero weights, optional normalization, the warm start, slot filling, `JMetalRandom`, a feasible-only result, random tasks instead of `500` before the first result, and argument checks before the server starts ([MOEA/D](#moead)). For subclasses, the protected fields `agg` and `idealPoint` are gone, replaced by `aggregation` (a `MOEADAggregation`, which holds the aggregation function and the ideal and nadir points), and the protected `random` is deprecated and no longer used: every draw comes from `JMetalRandom`.
- New distributed PAES ([PAES](#paes)).
- Local NSGA-II: constraint-aware replacement, a population size checked against the crossover, children copied before mutation, a final trace snapshot, a protected `saveTrace()` ([Local mode](#local-mode)).
- The default generational `run()` ends when its thread is interrupted (section 7.6).

**Operators** ([Extra operators](#extra-operators))

- Seeded runs draw differently: `IntegerSimpleRandomMutation` and `IntegerGaussianMutation` take every random number from the injected generator (`IntegerGaussianMutation` used an unseeded `java.util.Random`), `IntegerBLXCrossover` rounds instead of truncating, and `NaryTournamentSelection`, which the distributed NSGA-II and SMS-EMOA use, draws `tournamentSize` candidates per tournament instead of a whole permutation.
- `IntegerBLXCrossover` accepts variables with equal bounds and checks its setters; the integer mutations accept any `int` range; `IntegerSimpleRandomMutation`, `IntegerGaussianMutation` and `RandomMutationWithRandomProbability` reject a `NaN` probability and name the rejected value.
- The jitter of `RandomMutationWithRandomProbability` and `PolynomialMutationRandomProbability` is a constructor parameter.
- `NaryTournamentSelection` validates its arguments; `DifferentialEvolutionSelection` no longer loops forever on a population that is too small; `SafeCompositeCrossover` checks the number of segments and offers `getOperators()`.
- New: `DoubleNPointCrossover` and `LevyFlightMutationRandomStepSize`.

**Local evaluation** ([Local mode](#local-mode))

- `PythonProcessEvaluator`: only a non-empty string `error` fails a call; a line that is not a JSON object is an `IOException` that quotes it; after a desynchronisation, a time-out, an interrupt or `close()` every call fails at once; optional time-out, script arguments and working directory; a failed handshake destroys the child; `close()` kills the whole process tree after 10 s; a `null` or non-finite decision is an `IllegalArgumentException` before anything is sent.
- `PythonSolutionListEvaluator`: repaired variables outside the bounds are rejected; a third constructor takes the applier matching a custom extractor; `null` arguments fail at construction.

**Workers** (section 4)

- Both clients: a heartbeat answered with a status other than `2xx` fails; only a `204` or an answered task report resets the count of failed requests, so a master that hands out tasks but fails every result stops the worker; `413` and `415` on `/result` are rejections.
- `RestWorker`: unusable tasks and non-finite results go through `/error`; the segment layout is checked; changed variables are sent back; the status of `/error` is checked; a 5 s pause after two or more failed tasks in a row; timeouts derived from `Timings`; a worker-id constructor and `getWorkerId()`; `run()` runs once; a `null` URL or problem fails at construction.
- Python `Worker`: HTTP errors and tasks without an integer `taskId` count as failed requests (1.1 cleared the count before checking the status, so a master answering `5xx` kept it polling forever); failed heartbeats are retried after 5 s instead of 15 s; the `errorMessage` carries the exception type; `run()` returns why it stopped (a worker created from an endpoint file that the master's shutdown deleted counts as finished) and can run again; any object with an `evaluate` method, sequences and mappings are accepted; an empty objectives list is reported through `/error`; malformed tasks and lost results are reported through `/error`; evaluator tracebacks are logged; back-off after evaluation errors in a row; heartbeats on their own session.
- New command-line worker `python -m jdisrest` (`jdisrest-worker`), which exits with 3 when it gives the master up as lost while the endpoint file it was started from is still there; new trace tools `watch_front.py` and `plot_front_evolution.py` ([`python/README.md`](../python/README.md)).

**Configuration** (section 5)

- New: configuration files for NSGA-II, PAES and MOEA/D (`es.unex.jdisrest.config`), the `ConfiguredMaster` launcher with `--check`, changes during a run through `POST /api/v1/config`, and the record of the configuration in the traces folder; the warm-start file `iVAR.csv` is copied into the traces folder.

---

## 10. Changes in 1.2.1

What behaves differently from jdisrest 1.2.0.

**Protocol and master**

The changes at the end of a run apply to the bundled algorithms (they extend `SteadyStateEvolutionaryAlgorithm`); a master of your own that does not extend it gets them only after a stop.

- A result that arrives after a steady-state run has ended on its stopping criterion gets `404` and is not counted, as after `POST /api/v1/stop`. 1.2.0 accepted and counted it although nobody processed it, so `evaluations` in `GET /api/v1/status` and `status.json` could end above `maxEvaluations` by up to one more result per worker still evaluating at the end (sections 2.3 and 8).
- After a stop or the end of the run, `evaluations` in `GET /api/v1/status` and `status.json`, and `totalEvaluations` in `GET /api/v1/workers/status`, count only the results the algorithm used. 1.2.0 also counted the results still queued at that point, which the algorithm never processes, so with cheap evaluations and many workers a run could end far above `maxEvaluations`; now one that ends on its budget reports `maxEvaluations`, and `evaluations` (and `progress`) can decrease when the run is stopped or ends, by the results left out. Those still show as `queuedResults`, including one the algorithm was taking at the very moment of a stop, which 1.2.0 took out of the queue (section 8).
- After a stop or the end of the run, a failure report counts nothing: after a `POST /error`, or a `400`, `413` or `415` answer to a result, the task leaves flight without being requeued or discarded, and a result that fails validation gets `404` instead of `422`. 1.2.0 counted them as failed evaluations, requeueing the task into a queue nobody served, or discarding it with an ERROR line, a call to `onTaskDiscarded` and one more `discardedTasks`. The watchdog no longer requeues the task of a silent worker then either (sections 2.3, 2.4 and 7.4).
- A steady-state master hands out no task once the algorithm has ended its run, as after a stop: 1.2.0 could still give a worker that asked at that moment one of the tasks left in the queue, whose result was then accepted and counted although nobody processed it (a wasted evaluation). That worker now gets `204`, and `410` on its next request. A generational master returns at once after a stop, without taking a queued task or waiting for the long-poll (sections 7.3 and 7.5).
- New `AbstractMaster.needsNoMoreResults()`, `true` once a stop has been requested or the algorithm has ended its run, which decides all of the above (section 7.2).

---

## 11. Changes in 1.3

What behaves differently from jdisrest 1.2.1.

**Operators** ([Extra operators](#extra-operators))

- New: `IntegerSBXCrossover` and `IntegerPolynomialMutation` in `es.unex.jdisrest.operator`, jMetal's SBX crossover and polynomial mutation for `IntegerSolution` with every new value rounded to the nearest integer. jMetal's classes of the same names truncate toward zero, which moves the values they produce about half a unit toward 0 and drives a variable in [0, 1] to 0; section 3 and the minimal master of section 5 now use the new classes. They have the constructors and methods of jMetal's, so changing the import is enough. A source file that imports both `es.unex.jdisrest.operator.*` and `org.uma.jmetal.operator.crossover.impl.*` or `org.uma.jmetal.operator.mutation.impl.*` no longer compiles where it uses one of these names, which are now ambiguous, as `IntegerSimpleRandomMutation` already was: import the class by its full name.

**Traces and tools** (section 7.7)

- A binary segment of a composite is written to the `VAR` traces as one bit string per variable, bit 0 first, as jMetal writes the variables of a flat `BinarySolution`, so a `VAR` row holds one token per jMetal variable whatever the encoding. 1.2.1 could not write such a composite: `CompositeSolutionListOutput` threw once the `FUN` file was written, so the local NSGA-II with a Java evaluator, which runs such a problem, failed at its first snapshot and left a complete `aFUN` next to an empty `aVAR`.
- `CompositeSolutionListOutput` formats every row before it opens either file, so a solution it cannot write leaves both files as they were. It names the segment of the variable it cannot write and counts the position of the variable within that segment, where 1.2.1 counted it across the variables of every segment: after a segment of four variables, `segment 1: variables[1] is null` instead of `variables[5] is null`. It also rejects a binary variable of no bits. New `TraceWriter.check(solution)`, which tells whether the traces can hold a solution, a flat binary one included; with a traces folder, the local NSGA-II checks its first solution with it and throws `IllegalArgumentException` before evaluating anything ([Local mode](#local-mode)).
- `watch_front.py` keeps the variables written with digits only as they are written: the bit strings of binary variables, which 1.2.1 read as decimal numbers (`001001` became `1001.0`, and a long one `inf`), and integers, which it saved as `3.0` in `front_extremes.csv` and now saves as `3`. Real variables are read, shown and saved as before ([`python/README.md`](../python/README.md)).

**Binary variables** (sections 2.2, 2.3, 3 and 7.7)

- New: binary problems (`BinarySolution`, such as jMetal's ZDT5) and composites with binary segments run in every bundled distributed algorithm, with both workers, and in local mode with `PythonSolutionListEvaluator`. 1.2.1 rejected them: a steady-state master threw from `run()`, after which the workers got `410`, and the local evaluator threw at the first solution. Each bit travels as a JSON integer `0` or `1`, bit 0 first, in the same flat `variables` vector, and the task payload carries `"encoding": "binary"` (or `"mixed"`), `"binary"` in `segmentEncodings` and a new last field, `bitsPerVariable`, with the length of every binary variable. `segmentSizes` counts the bits of a binary segment. A result sends repaired bits back as `0` and `1`; anything else gets `422`, and JSON `true` or `false` gets `400`.
- The payloads of problems without binary variables are those of 1.2.1, byte for byte; `bitsPerVariable` is omitted for them. A `RestWorker` of 1.2 reports a binary task through `POST /error`, since `encoding` is always sent with bits; one of 1.0 or 1.1 checks no layout and must not be used with binary problems. The Python worker of 1.2 hands the bits to its evaluator as ints.
- `RestWorker` also compares `bitsPerVariable` with the lengths of its problem's variables, writes the bits into `BinarySet`s of those lengths, and reports a task whose evaluation changes the layout of the solution, for instance by replacing a variable with a `BinarySet` of another length, instead of sending its result (section 4.1).
- `SolutionVariables`: new `layoutOf(solution)` and its record `VectorLayout`, the single source of the segment widths; new `Encoding.BINARY`, so an exhaustive `switch` over `Encoding` in user code needs a case for it; `size(solution)` counts the bits of binary variables (1.2.1 counted each as one value), and rejects, as `flatten` does, a solution it cannot describe, where 1.2.1 returned the number of its variables; a binary variable of no bits is rejected everywhere; a custom flat solution may also hold only `BinarySet`s; and the message for an unsupported solution names `BinarySolution` among the supported types (section 7.7).
- `TaskPayload` has a sixth component, `bitsPerVariable`. The five-argument constructor of 1.1 and 1.2 remains, for payloads without binary variables, so only a record pattern of `TaskPayload` needs the new component.

**Local evaluation** ([Local mode](#local-mode))

- Local requests of composite or non-integer solutions carry the layout keys of the REST payload, with its names and omission rules (`segmentSizes`, `encoding`, `segmentEncodings`, `bitsPerVariable`), when `PythonSolutionListEvaluator` uses its default extractor; a request for a flat integer solution is still `{"id", "vars"}`. A child that reads only `id` and `vars` is unaffected, but one that rejects unknown keys must accept them. In the answer to such a request, JSON `true` and `false` at the positions of the binary variables are taken as `1` and `0`. New `PythonProcessEvaluator.evaluate(vector, layout)`, which sends them for any vector, and `evaluate(double[])`, next to `evaluate(int[])`.

**Protocol and master** (section 7.6)

- A `GenerationalMaster` checks the solution of the first task it is given with `SolutionVariables.layoutOf`, and its first `submitTasks` throws `IllegalArgumentException`, queueing nothing, when that solution cannot travel to the workers, much as a steady-state master's `run()` throws. Unlike that one, it does not send the workers away with `410`, so the caller must then shut the master down. 1.2.1 queued the generation: every task then failed with a `500` when a worker claimed it, and was discarded, so a run with an evaluation budget never ended.

**Python client** (section 4.2 and [`python/README.md`](../python/README.md))

- The evaluator receives a `DecisionVector`, a `list` subclass that also carries the layout of the task: `encoding`, `composite`, `segment_sizes`, `segment_encodings` and `bits_per_variable`, with `segments()`, `binary_variables()` and `copy()`, and `DecisionVector.from_payload()` for a task or a request of the local mode. Code that uses it as a list works and prints as before, but `type(variables) is list` is now false, and `list(variables)`, `list.copy()` and slices give plain lists without the layout. The vector unpickles only where jdisrest 1.3 or later can be imported, where 1.2.1 pickled a plain list: an evaluator that sends it to a process that may lack it, such as a remote Dask or Ray worker, sends `list(variables)` instead. `FunctionEvaluator`, and so the command-line worker, passes the function a copy that keeps the layout, where 1.2.1 passed `list(variables)`; any other sequence still reaches the function as a list.
- The worker checks that the layout of a task fits its vector (`segmentSizes`, `segmentEncodings`, `bitsPerVariable`), and reports one that does not through `/error` as an invalid payload, like one whose variables are not numbers; a master never sends either. A task of an encoding it does not know is evaluated, with a warning the first time, and its `segmentSizes` and `bitsPerVariable` are then not checked against its values.
- Repaired variables: at the positions of binary variables a `bool` or a `numpy.bool_`, which 1.2.1 refused, is sent as `0` or `1`, and a value that is not a bit is reported through `/error` (`variables[5] = 2 is not a bit (0 or 1) but its variable is binary`); elsewhere a `bool` is still refused. A non-empty vector whose length differs from the task's is reported through `/error` (`variables has 7 values but the task has 8`) instead of being sent for the master to answer `422`; either way the task counts a failed evaluation, and, unlike a `422` answer, the report counts toward the worker's back-off after failed evaluations (section 4.2). An empty list still keeps the variables.
- New: the `--encoding` option of the command-line worker and the `encoding` argument of `FunctionEvaluator`, checked before the function is called, like `--variables`, which counts the values of the flat vector, one per bit of a binary variable.

**Warm start** (section 3)

- New: `WarmStart.initialPopulation(problem, n)`, with which a `WarmStartCapable` problem reads `iVAR.csv` in one line, and `es.unex.jdisrest.util.TraceReader`, with which it reads it: the rows of `VAR` traces, flat or composite, of every encoding, each into a new solution of the problem, with the checks of a repaired variable. The `VAR.csv` of a run, or one of its snapshots, can therefore start another run of the same problem. 1.2.1 left each problem to parse the file itself, and the manual gave as its convention comma-separated variables, which composite traces do not follow. A file with a row that does not fit the problem is rejected as a whole, with a warning that gives the line and the reason, and the run starts from random solutions.
- `WarmStart.load` logs `Initial population loaded from iVAR.csv file` once the problem has returned its population, and not when it returns `null`. 1.2.1 logged it before asking the problem, so a file the problem then rejected was reported as loaded; what the problem logs while reading the file now comes first. `WarmStartCapable` advises returning `null` for a file that cannot be read, instead of a population of random solutions, which is reported as loaded and copied into the traces.

**Configuration** (section 5)

- New: configuration files for integer, binary and composite problems. `es.unex.jdisrest.config.SolutionLayout` describes the segments of a problem's solutions, read from the problem with `SolutionLayout.of(problem)`; `NamedSegments` lets a composite problem name its segments, which otherwise take the names of their encodings; `Variation` holds the operators of each segment and builds them; and the catalogues `IntegerCrossoverType` (`sbx`, `blxAlpha`), `IntegerMutationType` (`polynomial`, `random`, `gaussian`), `BinaryCrossoverType` (`singlePoint`, `hux`, `uniform`) and `BinaryMutationType` (`bitFlip`) join the real ones. A flat problem uses the keys of 1.2; the operator keys of a composite take the name of each segment as prefix (`integer.mutation.probability`), and those without a prefix are then unknown. In the probability of an operator, `k/n` counts the values of its segment, the bits of a binary one; elsewhere, those of every segment. A real-coded problem reads, checks and describes its files as in 1.2, and no solution of it is created to read them; any other problem creates one solution to read its layout.
- The integer `sbx` and `polynomial` build `IntegerSBXCrossover` and `IntegerPolynomialMutation` of `es.unex.jdisrest.operator`, which round, not jMetal's classes of the same names, which truncate toward zero.
- `AlgorithmConfig` gains `variation()` and `layout()`, and `load` and `parseText` gain overloads for any `Problem` and for a `SolutionLayout`. A literal `null` as their third argument no longer compiles, since it fits several overloads; cast it to the type meant.
- `NSGAIIConfig`, `PAESConfig` and `MOEADConfig` hold a `Variation` instead of their crossover and mutation. Their constructors with the components of 1.2 remain, and build the configuration of a real-coded problem that is not composite; since such a record does not know the number of variables, its `layout()` has a real segment of size 1. These constructors, like `Variation`, throw `NullPointerException` for a `null` mutation, which a record of 1.2 accepted. `crossover()` and `mutation()` keep the types of 1.2 for a real-coded problem that is not composite, and throw `IllegalStateException` for any other configuration. A record pattern of these records needs the new components, their `equals`, `hashCode` and `toString` change (a record built with a constructor of 1.2 is not equal to the one read from the same file), and a literal `null` as the third argument of the `PAESConfig` constructor no longer compiles.
- `AlgorithmReconfiguration` has a constructor for a problem of any encoding, which reads every change for the layout of the initial configuration and checks that layout against the problem once. The constructor for a `DoubleProblem` creates no solution, as in 1.2, but now rejects an initial configuration that is not that of a real-coded problem that is not composite, and a problem without variables, for which 1.2 failed at every change instead.
- `ConfiguredMaster` runs a problem of any encoding: it takes any public, non-abstract jMetal `Problem` class with a public constructor without arguments, where 1.2.1 answered `Invalid arguments: <class> is not a org.uma.jmetal.problem.doubleproblem.DoubleProblem` for any class but a `DoubleProblem`, and reads the file for the layout of its solutions, creating one solution unless the problem is a `DoubleProblem`, so a real-coded run draws the random numbers it drew in 1.2. A problem whose solutions the files cannot configure gets `Unsupported problem: <reason>` and status 1, without the usage text or a stack trace. `--check` prints a second line for a problem whose variables are not real or whose solutions are composite, with the segments, the values that `k/n` counts in each and the keys of their operators (`Variables: integer (10 integer variables), real (10 real variables); operator keys integer.mutation, real.mutation`); the output for a real-coded problem is that of 1.2.1. New examples: `examples/integer.properties`, `examples/binary.properties` and `examples/composite.properties`.
- `ConfiguredMaster.run` takes a `Supplier<? extends Problem<?>>` instead of a `Supplier<? extends DoubleProblem>`: every call of 1.2 compiles and links as it did. A new `ConfiguredMaster.createAlgorithm` overload builds the algorithm of a problem of any encoding, and both overloads check that the configuration was read for the layout of the problem's solutions, throwing `IllegalArgumentException` before building anything otherwise. The one for a `DoubleProblem` still creates no solution and accepts the configuration of a real-coded problem read for any number of variables, as in 1.2.1, but now rejects a problem without variables, for which it built the algorithm.

---

## 12. Changes in 1.4

What behaves differently from jdisrest 1.3.0.

**Workers** (sections 2.2, 4.1, 4.2 and 4.3)

- A `GET /api/v1/tasks/next` that the master took but has not answered within the worker's 40 s no longer counts towards the 5 failed requests after which a worker gives the master up as lost. The master is busy, not gone, typically creating tasks for many workers that asked at once, so `RestWorker` and the Python worker log a warning and ask again at once, neither counting the request nor clearing the count; the heartbeats tell whether the master is alive. A connection that is refused or not made in time still counts. 1.3.0 counted those timeouts, so a master that took about four minutes to serve its workers lost them although it was alive. The MATLAB skeleton of section 4.3 now does the same.

**Protocol and master** (sections 2.2, 7.2, 7.3 and 7.5)

- The master numbers the task requests of each worker as they arrive. A request whose worker has sent a newer one, having given the older one up when its 40 s ran out, creates no task and leaves the long-poll with `204` as soon as the master notices, and a task it gets all the same goes back to the queue; the newer request is served as usual. 1.3.0 served such a request: the task went to nobody and stayed in flight until the worker's newer request took it back, and an older request served after the newer one took back the task the worker was evaluating, wasting that evaluation. Workers send nothing new.
- New in `AbstractMaster`: `requested(workerId)`, `isGivenUp(workerId, request)` and `handOut(workerId, request, task)`, which the `claimNextTask` of both bundled masters use. `recordDispatch(workerId, task)` still hands a task out, as to the worker's newest request; a subclass with a `claimNextTask` of its own should number its requests and call `handOut` instead (section 7.3).
- The task a worker never reported, which goes back to the queue when the worker asks for another, is dropped instead once the master needs no more results, as the tasks of silent workers already were.
- Task identifiers start at a random value instead of 0: below 2^40 for a steady-state master, below 2^30 for a generational one. A late result of a task of an earlier run, posted by a worker that outlived its master to a new master on the same host and port, then names no task of the new run and gets `404`, instead of being recorded in another solution. Identifiers are opaque, unique within a run and below 2^53 (section 2.2). They are drawn outside `JMetalRandom`, so a seeded run draws the random numbers it drew before.

**One master at a time** (section 5)

- Creating a master while another master of the same JVM has not been shut down throws `IllegalStateException`, before a REST server is started. 1.3.0 logged a warning and went on, and its REST layer could keep serving the first master: a generational master created after a steady-state one sent its workers away with `410` and waited forever for its first generation.
- Once the first master has been shut down, another one can be created in the same JVM: it takes the place of the first, with a warning, and `MasterFacade` forgets the earlier run (new `MasterFacade.reset()`), so the program calls `MasterFacade.init` again. `SteadyStateMaster.getInstance()` and `GenerationalMaster.getInstance()` return the master the REST layer serves if it is of their kind, and `null` otherwise.

**SMS-EMOA** (section 5)

- New 10-argument constructor of `SMSEMOA`, with an ideal and a reference point, which measures the hypervolume contributions in the fixed box between them (new `HypervolumeSelection`): every objective weighs the same, and the population no longer moves the reference point. A member of the last front beyond the reference point leaves first, the farthest first. A value better than the ideal point is not clipped, and is reported once per box. The 8-argument constructor measures with PISA's hypervolume, as 1.3.0 did, and selects as it did.
- The configuration files take `algorithm = smsemoa`, with the required `idealPoint` and `referencePoint`, and `ConfiguredMaster` runs it; `POST /api/v1/config` can move the box while the run goes on (new `SMSEMOA.reconfigure`), from the next replacement on. 1.3.0 rejected the file with `algorithm must be nsgaii, paes or moead, got 'smsemoa'`. `examples/smsemoa.properties` documents every key.
- `AlgorithmConfig` permits a new record, `SMSEMOAConfig`, so a `switch` over its records that has no `default` needs a case for it.

**Log of results** (sections 2.1 and 5)

- New `ResultLog`: a gzipped CSV with a row for every result the master accepts, with the time, the task, the worker, the address of its latest heartbeat and the evaluation time the worker reports. `ConfiguredMaster` writes it as `results.csv.gz` in the traces folder of a run that has one; a program of its own sets one with the new `MasterFacade.setResultLog`. The evaluation time comes through a new overload, `MasterFacade.submitResult(taskId, workerId, evaluationTimeMs, recorder)`, which `TaskController` uses; 1.3.0 received the time and dropped it.
- The address of a worker follows its latest heartbeat that gives one (new `WorkerEntry.heard`, `WorkerEntry.knownAddress` and `WorkerEntry.UNKNOWN_ADDRESS`), so a worker that starts again on another machine with the same `workerId` is known by its new address, in the log of results and in `GET /api/v1/workers/status`, and the master logs the move. 1.3.0 kept the first address it got.

**Lineage log** (section 5)

- New `Lineage`: with `lineage = true` in its file, an NSGA-II or SMS-EMOA run writes `lineage.csv.gz` in its traces folder, a gzipped CSV with a row when each solution is created, with its parents, the parent each of its values comes from and the positions the mutation changed, and one when its result is processed, with whether it entered the population and which members left it. A program of its own gives one to the new `SteadyStateEvolutionaryAlgorithm.setLineage`, which PAES and MOEA/D refuse. `NSGAIIConfig` and `SMSEMOAConfig` get a `lineage` component (`NSGAIIConfig` keeps its constructor without it), and `AlgorithmConfig` a `lineage()` method, `false` by default.
- New `SteadyStateAlgorithm.processResult`, which the loop of `run()` now calls for each result and which calls `processComputedTask` by default, so an algorithm can wrap the processing of its results.

**Stagnation** (section 5)

- New `HypervolumeStagnation`: with `stagnation.evaluations` in its file, a run of any of the four algorithms also ends once the hypervolume of the front of its results, measured in the box of `stagnation.idealPoint` and `stagnation.referencePoint`, has not grown by more than `stagnation.minImprovement` (0 by default) in that many evaluations. A program of its own gives one to the new `SteadyStateEvolutionaryAlgorithm.setStagnation`, which rejects one whose box has another number of objectives than the problem. `POST /api/v1/config` can change its settings while the run goes on, and the count then starts again from the hypervolume of the front in the new box. New `HypervolumeSelection.hypervolume` measures a front in the box.
- The four records of `AlgorithmConfig` get a `stagnation` component, a new `AlgorithmConfig.StagnationConfig` or `null`, and `AlgorithmConfig` a `stagnation()` method. `NSGAIIConfig`, `PAESConfig` and `MOEADConfig` keep their constructors of 1.3, without it.

**Frozen segments** (section 3)

- New `Variation.createCrossover(Set)` and `Variation.createMutation(Set)`, which build the operators of a composite problem with the segments they name frozen: jMetal's `NullCrossover` and `NullMutation` in each, so that every child takes a frozen segment unchanged from one of its parents. They reject a name that is not that of a segment, the single segment of a problem that is not composite and every segment at once. A configuration file has no key for this; a probability of 0 for the crossover and the mutation of a segment, which 1.3.0 already accepted, keeps it unchanged as well.

**Initial solutions** (section 3)

- New `SteadyStateEvolutionaryAlgorithm.setInitialSolutions(solutions)`: NSGA-II, SMS-EMOA and MOEA/D start from copies of the given solutions, and PAES from the first, instead of random solutions or those of `iVAR.csv`, which is then ignored with a warning; until the algorithm can mate, its tasks hold children of them instead of random solutions. It rejects an empty list, a `null` and a solution that does not fit those of the problem with `IllegalArgumentException`.
- New protected `createStartingSolution()`, the solution of a task while the algorithm cannot mate yet: a random one, as before, or a child of the given solutions. MOEA/D and PAES call it where they created random solutions, and a subclass that overrides `createNewTask` can call it too.

**PAES** (section 5)

- `setVariation(null, mutation)` replaces the mutation of PAES, as `reconfigure` does; in 1.3.0 it changed nothing PAES used. A crossover other than `null` is rejected with `IllegalArgumentException`, because PAES does not cross.

**Problems** (section 3)

- New `KnownOptimum`. A problem whose optimum is known and attainable returns its optimal objectives, and the steady-state algorithms end the run, as at their stopping criterion, once a feasible result reaches them within 10^-9. The generational masters and the local NSGA-II do not check them.

**Traces** (section 7.7)

- `TraceWriter.write` creates the folders of its two files when they do not exist, and throws `UncheckedIOException` naming the folder, before writing anything, when it cannot create one. In 1.3.0 jMetal's writers threw `JMetalException` on a missing folder. The masters and the local NSGA-II create their traces folder themselves, so only other callers see the difference, such as a program that writes its result to a new folder.

**SLURM** (section 6)

- `master.sh` draws the master's port from 61000-64999, above Linux's ephemeral range (32768-60999), where an outgoing connection of the node could hold the port and keep the master from starting; 1.3.0 drew it from 50000-59999.

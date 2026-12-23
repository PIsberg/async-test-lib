package com.example.regressions.jberet;

import jakarta.batch.api.AbstractBatchlet;
import jakarta.batch.api.BatchProperty;
import jakarta.batch.runtime.context.JobContext;
import jakarta.inject.Inject;
import jakarta.inject.Named;

import se.deversity.asynctest.RunOutcomes;

import java.util.concurrent.atomic.AtomicReference;

/**
 * The one step of job {@code settle}: fails when the job parameter {@code fail} is {@code true},
 * otherwise records a completed payment for its job instance as a run in the current test run's
 * {@link RunOutcomes}.
 */
@Named("regressionPay")
public class Pay extends AbstractBatchlet {

    /** The outcomes of the test run in progress; each run installs its own, so a twin starts clean. */
    private static final AtomicReference<RunOutcomes> OUTCOMES = new AtomicReference<>(new RunOutcomes());

    @Inject
    JobContext context;

    @Inject
    @BatchProperty(name = "fail")
    String fail;

    @Override
    public String process() {
        if (Boolean.parseBoolean(fail)) {
            throw new IllegalStateException("the first attempt fails");
        }
        OUTCOMES.get().recordRun(context.getInstanceId());
        return "paid";
    }

    /** Starts recording completed payments into a new {@link RunOutcomes}, and returns it. */
    static RunOutcomes track() {
        RunOutcomes outcomes = new RunOutcomes();
        OUTCOMES.set(outcomes);
        return outcomes;
    }
}

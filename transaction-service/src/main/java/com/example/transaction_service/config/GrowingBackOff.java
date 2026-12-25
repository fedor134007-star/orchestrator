package com.example.transaction_service.config;

import org.springframework.util.backoff.BackOff;
import org.springframework.util.backoff.BackOffExecution;

/** BackOff с явной последовательностью растущих пауз (например, 2с, затем 4с). */
public class GrowingBackOff implements BackOff {

    private final long[] intervals;

    public GrowingBackOff(long... intervals) {
        this.intervals = intervals.clone();
    }

    @Override
    public BackOffExecution start() {
        return new BackOffExecution() {
            private int index;

            @Override
            public long nextBackOff() {
                return index < intervals.length ? intervals[index++] : BackOffExecution.STOP;
            }
        };
    }
}

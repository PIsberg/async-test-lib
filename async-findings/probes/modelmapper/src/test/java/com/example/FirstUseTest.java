package com.example;

import java.util.List;
import java.util.concurrent.atomic.LongAdder;
import org.junit.jupiter.api.AfterAll;
import org.modelmapper.ModelMapper;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.BeforeEachInvocation;

/** A fresh ModelMapper per round, mapped for the first time by eight workers at once. No assertion; results counted. */
class FirstUseTest {
    static final LongAdder ok = new LongAdder();
    static final LongAdder wrong = new LongAdder();
    static final LongAdder failed = new LongAdder();
    private volatile ModelMapper mapper;

    @BeforeEachInvocation
    void fresh() {
        mapper = new ModelMapper();
        mapper.getConfiguration().setFieldMatchingEnabled(true).setFieldAccessLevel(org.modelmapper.config.Configuration.AccessLevel.PUBLIC);
    }

    @AsyncTest(threads = 8, invocations = 1500, detectAll = true, timeoutMs = 250_000, useVirtualThreads = false)
    void mapFirstUse() {
        var p = new FirstUse.Person();
        p.firstName = "f";
        p.lastName = "l";
        p.age = 7;
        p.address = new FirstUse.Address();
        p.address.street = "s";
        p.address.city = "c";
        p.address.zip = 1234;
        p.tags = List.of("a");
        try {
            var dto = mapper.map(p, FirstUse.PersonDto.class);
            if (dto.age == 7 && "s".equals(dto.addressStreet) && dto.addressZip == 1234 && "f".equals(dto.firstName)) ok.increment();
            else wrong.increment();
        } catch (RuntimeException e) {
            failed.increment();
        }
    }

    @AfterAll
    static void report() {
        System.out.println("RESULT correct=" + ok + " wrong=" + wrong + " exceptions=" + failed);
    }
}

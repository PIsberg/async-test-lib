package com.example;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;
import org.modelmapper.ModelMapper;

/**
 * A fresh ModelMapper per round; many threads map the same source type to the same destination type for the first
 * time at once. ModelMapper documents itself as thread safe. Counts exceptions and wrong destinations.
 * {@code -Drounds=500 -Dthreads=16}
 */
public final class FirstUse {
    public static class Address {
        public String street;
        public String city;
        public int zip;
    }

    public static class Person {
        public String firstName;
        public String lastName;
        public int age;
        public Address address;
        public List<String> tags;
    }

    public static class PersonDto {
        public String firstName;
        public String lastName;
        public int age;
        public String addressStreet;
        public String addressCity;
        public int addressZip;
        public List<String> tags;
    }

    public static void main(String[] args) throws Exception {
        System.out.println("RESULT " + run(Integer.getInteger("rounds", 500), Integer.getInteger("threads", 16)));
        System.exit(0);
    }

    public static String run(int rounds, int threads) throws Exception {
        var pool = Executors.newFixedThreadPool(threads);
        var wrong = new LongAdder();
        var ok = new LongAdder();
        var errors = new ConcurrentHashMap<String, LongAdder>();
        for (int round = 0; round < rounds; round++) {
            var mapper = new ModelMapper();
            mapper.getConfiguration().setFieldMatchingEnabled(true).setFieldAccessLevel(org.modelmapper.config.Configuration.AccessLevel.PUBLIC);
            var start = new CountDownLatch(1);
            var done = new CountDownLatch(threads);
            for (int t = 0; t < threads; t++) {
                final int id = t;
                pool.execute(() -> {
                    try {
                        var p = new Person();
                        p.firstName = "f" + id;
                        p.lastName = "l" + id;
                        p.age = id;
                        p.address = new Address();
                        p.address.street = "s" + id;
                        p.address.city = "c" + id;
                        p.address.zip = 1000 + id;
                        p.tags = List.of("a" + id, "b");
                        start.await();
                        var dto = mapper.map(p, PersonDto.class);
                        if (id == dto.age && ("f" + id).equals(dto.firstName) && ("l" + id).equals(dto.lastName) && ("s" + id).equals(dto.addressStreet)
                                && ("c" + id).equals(dto.addressCity) && dto.addressZip == 1000 + id && p.tags.equals(dto.tags)) ok.increment();
                        else wrong.increment();
                    } catch (Throwable e) {
                        errors.computeIfAbsent(e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage()).split("\n")[0], k -> new LongAdder()).increment();
                    } finally {
                        done.countDown();
                    }
                });
            }
            start.countDown();
            done.await(30, TimeUnit.SECONDS);
        }
        pool.shutdownNow();
        var err = new TreeMap<String, Long>();
        errors.forEach((k, v) -> err.put(k, v.sum()));
        return rounds + " fresh mappers x " + threads + " threads: correct " + ok + ", wrong destination " + wrong + ", exceptions " + err;
    }
}

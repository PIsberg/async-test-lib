package com.example.corpus;

// caught-by #1885: DETECTOR ATOMICITY_VIOLATIONS
// caught-by #1886: DETECTOR SHARED_CHARSET_CODER

import se.deversity.asynctest.DetectorType;
import se.deversity.asynctest.diagnostics.IssueSeverity;

import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * The corpus: third-party classes whose own javadoc states a thread-safety contract.
 *
 * <p>Every row quotes that sentence and names the file and line in the library's sources jar, so
 * the ground truth can be checked without trusting this module. Line numbers are for the exact
 * versions the pom resolves; {@code CorpusEvalTest} fails if a test method has no row here, so a
 * subject cannot be exercised without a documented contract behind it.
 */
final class Corpus {

    private static final String LANG3 = "commons-lang3:3.20.0";
    private static final String COLLECTIONS4 = "commons-collections4:4.5.0";
    private static final String GUAVA = "guava:33.4.8-jre";
    private static final String JACKSON = "jackson-databind:2.22.3";
    private static final String CAFFEINE = "caffeine:3.2.4";
    private static final String NETTY = "netty-buffer:4.2.17.Final";
    private static final String SPRING = "spring-core:7.0.9";
    private static final String HIKARI = "HikariCP:7.0.2";
    private static final String GROOVY = "groovy:5.1.2";
    private static final String KOTLINX = "kotlinx-coroutines-core-jvm:1.11.0";
    private static final String JNA = "jna:5.19.1";
    private static final String POOL2 = "commons-pool2:2.13.1";
    private static final String JGROUPS = "jgroups:5.5.8.Final";
    private static final String MINA = "mina-core:2.2.10";

    /**
     * The platform itself, for subjects that ship with it.
     *
     * <p>Read from {@link Runtime#version()} rather than written down. Every other constant here
     * is a literal that has to be re-pinned when the pom moves, and one of them silently did not;
     * the JDK is the one library whose version this module can simply ask for, so it does.
     */
    private static final String JDK = "jdk:" + Runtime.version().feature();

    private static final List<Subject> SUBJECTS = List.of(

            // --- Documented NOT thread-safe: sharing one instance across threads is a real defect.

            new Subject("mutableInt_incrementAndGet", LANG3,
                    "org.apache.commons.lang3.mutable.MutableInt", Contract.NOT_THREAD_SAFE,
                    "immediately after the increment operation. This method is not thread safe.",
                    "org/apache/commons/lang3/mutable/MutableInt.java:286"),

            new Subject("mutableLong_incrementAndGet", LANG3,
                    "org.apache.commons.lang3.mutable.MutableLong", Contract.NOT_THREAD_SAFE,
                    "immediately after the increment operation. This method is not thread safe.",
                    "org/apache/commons/lang3/mutable/MutableLong.java:286"),

            new Subject("stopWatch_splitAndGet", LANG3,
                    "org.apache.commons.lang3.time.StopWatch", Contract.NOT_THREAD_SAFE,
                    "This class is not thread-safe.",
                    "org/apache/commons/lang3/time/StopWatch.java:67"),

            new Subject("lruMap_putAndGet", COLLECTIONS4,
                    "org.apache.commons.collections4.map.LRUMap", Contract.NOT_THREAD_SAFE,
                    "Note that LRUMap is not synchronized and is not thread-safe.",
                    "org/apache/commons/collections4/map/LRUMap.java:55"),

            new Subject("flat3Map_putAndGet", COLLECTIONS4,
                    "org.apache.commons.collections4.map.Flat3Map", Contract.NOT_THREAD_SAFE,
                    "Note that Flat3Map is not synchronized and is not thread-safe.",
                    "org/apache/commons/collections4/map/Flat3Map.java:72"),

            new Subject("listOrderedMap_putAndGet", COLLECTIONS4,
                    "org.apache.commons.collections4.map.ListOrderedMap", Contract.NOT_THREAD_SAFE,
                    "Note that ListOrderedMap is not synchronized and is not thread-safe.",
                    "org/apache/commons/collections4/map/ListOrderedMap.java:57"),

            new Subject("passiveExpiringMap_putAndGet", COLLECTIONS4,
                    "org.apache.commons.collections4.map.PassiveExpiringMap", Contract.NOT_THREAD_SAFE,
                    "Note that PassiveExpiringMap is not synchronized and is not thread-safe.",
                    "org/apache/commons/collections4/map/PassiveExpiringMap.java:51"),

            new Subject("arrayListMultimap_put", GUAVA,
                    "com.google.common.collect.ArrayListMultimap", Contract.NOT_THREAD_SAFE,
                    "This class is not threadsafe when any concurrent operations update the multimap.",
                    "com/google/common/collect/ArrayListMultimap.java:52"),

            new Subject("evictingQueue_addAndPoll", GUAVA,
                    "com.google.common.collect.EvictingQueue", Contract.NOT_THREAD_SAFE,
                    "This class is not thread-safe, and does not accept null elements.",
                    "com/google/common/collect/EvictingQueue.java:42"),

            new Subject("guavaStopwatch_startStop", GUAVA,
                    "com.google.common.base.Stopwatch", Contract.NOT_THREAD_SAFE,
                    "Note: This class is not thread-safe.",
                    "com/google/common/base/Stopwatch.java:80"),

            new Subject("statsAccumulator_add", GUAVA,
                    "com.google.common.math.StatsAccumulator", Contract.NOT_THREAD_SAFE,
                    "This class is not thread safe.",
                    "com/google/common/math/StatsAccumulator.java:32"),

            new Subject("hashMultimap_put", GUAVA,
                    "com.google.common.collect.HashMultimap", Contract.NOT_THREAD_SAFE,
                    "This class is not threadsafe when any concurrent operations update the multimap.",
                    "com/google/common/collect/HashMultimap.java:41"),

            new Subject("linkedListMultimap_put", GUAVA,
                    "com.google.common.collect.LinkedListMultimap", Contract.NOT_THREAD_SAFE,
                    "This class is not threadsafe when any concurrent operations update the multimap.",
                    "com/google/common/collect/LinkedListMultimap.java:88"),

            new Subject("minMaxPriorityQueue_addAndPoll", GUAVA,
                    "com.google.common.collect.MinMaxPriorityQueue", Contract.NOT_THREAD_SAFE,
                    "This class is not thread-safe, and does not accept null elements.",
                    "com/google/common/collect/MinMaxPriorityQueue.java:80"),

            new Subject("hashedMap_putAndGet", COLLECTIONS4,
                    "org.apache.commons.collections4.map.HashedMap", Contract.NOT_THREAD_SAFE,
                    "Note that HashedMap is not synchronized and is not thread-safe.",
                    "org/apache/commons/collections4/map/HashedMap.java:34"),

            new Subject("linkedMap_putAndGet", COLLECTIONS4,
                    "org.apache.commons.collections4.map.LinkedMap", Contract.NOT_THREAD_SAFE,
                    "Note that LinkedMap is not synchronized and is not thread-safe.",
                    "org/apache/commons/collections4/map/LinkedMap.java:60"),

            new Subject("multiKeyMap_putAndGet", COLLECTIONS4,
                    "org.apache.commons.collections4.map.MultiKeyMap", Contract.NOT_THREAD_SAFE,
                    "Note that MultiKeyMap is not synchronized and is not thread-safe.",
                    "org/apache/commons/collections4/map/MultiKeyMap.java:78"),

            new Subject("caseInsensitiveMap_putAndGet", COLLECTIONS4,
                    "org.apache.commons.collections4.map.CaseInsensitiveMap", Contract.NOT_THREAD_SAFE,
                    "Note that CaseInsensitiveMap is not synchronized and is not thread-safe.",
                    "org/apache/commons/collections4/map/CaseInsensitiveMap.java:63"),

            new Subject("lazyMap_get", COLLECTIONS4,
                    "org.apache.commons.collections4.map.LazyMap", Contract.NOT_THREAD_SAFE,
                    "Note that LazyMap is not synchronized and is not thread-safe.",
                    "org/apache/commons/collections4/map/LazyMap.java:56"),

            // --- Documented thread-safe: concurrent use is what the class is for, so a finding
            // --- above the noise floor is a false positive.

            new Subject("fastDateFormat_format", LANG3,
                    "org.apache.commons.lang3.time.FastDateFormat", Contract.THREAD_SAFE,
                    "FastDateFormat is a fast and thread-safe version of SimpleDateFormat.",
                    "org/apache/commons/lang3/time/FastDateFormat.java:33"),

            new Subject("atomicSafeInitializer_get", LANG3,
                    "org.apache.commons.lang3.concurrent.AtomicSafeInitializer", Contract.THREAD_SAFE,
                    "this class is based on atomic variables, so it can create an object under "
                            + "concurrent access without synchronization.",
                    "org/apache/commons/lang3/concurrent/AtomicSafeInitializer.java:31"),

            new Subject("lazyInitializer_get", LANG3,
                    "org.apache.commons.lang3.concurrent.LazyInitializer", Contract.THREAD_SAFE,
                    "The class already implements all necessary synchronization.",
                    "org/apache/commons/lang3/concurrent/LazyInitializer.java:32"),

            new Subject("synchronizedBag_addAndCount", COLLECTIONS4,
                    "org.apache.commons.collections4.bag.SynchronizedBag", Contract.THREAD_SAFE,
                    "Decorates another Bag to synchronize its behavior for a multithreaded environment.",
                    "org/apache/commons/collections4/bag/SynchronizedBag.java:25"),

            new Subject("rateLimiter_tryAcquire", GUAVA,
                    "com.google.common.util.concurrent.RateLimiter", Contract.THREAD_SAFE,
                    "RateLimiter is safe for concurrent use.",
                    "com/google/common/util/concurrent/RateLimiter.java:42"),

            new Subject("eventBus_post", GUAVA,
                    "com.google.common.eventbus.EventBus", Contract.THREAD_SAFE,
                    "This class is safe for concurrent use.",
                    "com/google/common/eventbus/EventBus.java:145"),

            new Subject("bloomFilter_putAndMightContain", GUAVA,
                    "com.google.common.hash.BloomFilter", Contract.THREAD_SAFE,
                    "As of Guava 23.0, this class is thread-safe and lock-free.",
                    "com/google/common/hash/BloomFilter.java:63"),

            new Subject("atomicLongMap_incrementAndGet", GUAVA,
                    "com.google.common.util.concurrent.AtomicLongMap", Contract.THREAD_SAFE,
                    "Instances of this class may be used by multiple threads concurrently.",
                    "com/google/common/util/concurrent/AtomicLongMap.java:46"),

            new Subject("sequenceWriter_write", JACKSON,
                    "com.fasterxml.jackson.databind.SequenceWriter", Contract.NOT_THREAD_SAFE,
                    "Instances of SequenceWriter are stateful, and not thread-safe: if used "
                            + "concurrently, external synchronization is necessary.",
                    "com/fasterxml/jackson/databind/SequenceWriter.java:23"),

            new Subject("hashBasedTable_put", GUAVA,
                    "com.google.common.collect.HashBasedTable", Contract.NOT_THREAD_SAFE,
                    "Note that this implementation is not synchronized. If multiple threads access "
                            + "this table concurrently and one of the threads modifies the table, "
                            + "it must be synchronized externally.",
                    "com/google/common/collect/HashBasedTable.java:42"),

            new Subject("guavaLoadingCache_get", GUAVA,
                    "com.google.common.cache.LoadingCache", Contract.THREAD_SAFE,
                    "Implementations of this interface are expected to be thread-safe, and can be "
                            + "safely accessed by multiple concurrent threads.",
                    "com/google/common/cache/LoadingCache.java:31"),

            new Subject("concurrentHashMultiset_add", GUAVA,
                    "com.google.common.collect.ConcurrentHashMultiset", Contract.THREAD_SAFE,
                    "A multiset that supports concurrent modifications and that provides atomic "
                            + "versions of most Multiset operations.",
                    "com/google/common/collect/ConcurrentHashMultiset.java:51"),

            new Subject("memoizedSupplier_get", GUAVA,
                    "com.google.common.base.Suppliers", Contract.THREAD_SAFE,
                    "The returned supplier is thread-safe.",
                    "com/google/common/base/Suppliers.java:100"),

            new Subject("joiner_join", GUAVA,
                    "com.google.common.base.Joiner", Contract.THREAD_SAFE,
                    "This makes joiners thread-safe, and safe to store as static final constants.",
                    "com/google/common/base/Joiner.java:50"),

            new Subject("splitter_splitToList", GUAVA,
                    "com.google.common.base.Splitter", Contract.THREAD_SAFE,
                    "Splitter instances are thread-safe immutable, and are therefore safe to store "
                            + "as static final constants.",
                    "com/google/common/base/Splitter.java:86"),

            new Subject("patternFilenameFilter_accept", GUAVA,
                    "com.google.common.io.PatternFilenameFilter", Contract.THREAD_SAFE,
                    "This class is thread-safe.",
                    "com/google/common/io/PatternFilenameFilter.java:26"),

            new Subject("fixedOrderComparator_compare", COLLECTIONS4,
                    "org.apache.commons.collections4.comparators.FixedOrderComparator", Contract.THREAD_SAFE,
                    "it is thread-safe to perform multiple comparisons after all the setup "
                            + "operations are complete.",
                    "org/apache/commons/collections4/comparators/FixedOrderComparator.java:43"),

            // --- Documented thread-safe, third wave: the synchronized-method idiom. Every field is
            // @GuardedBy("this") and every method is a synchronized method, which compiles to
            // ACC_SYNCHRONIZED and no monitor instruction. The corpus had no such subject until
            // the probe that found it drawing a HIGH finding.

            new Subject("fileBackedOutputStream_writeAndReset", GUAVA,
                    "com.google.common.io.FileBackedOutputStream", Contract.THREAD_SAFE,
                    "This class is thread-safe.",
                    "com/google/common/io/FileBackedOutputStream.java:59"),

            // --- Fourth wave (#302): four libraries outside the Apache/Guava axis the first three
            // --- waves came from, chosen for mechanisms the corpus had never exercised - a
            // --- reconfigurable mapper, a cache with its own eviction machinery, an arena
            // --- allocator and a reference map with lock-striped segments.

            new Subject("objectMapper_reconfigureWhileWriting", JACKSON,
                    "com.fasterxml.jackson.databind.ObjectMapper", Contract.NOT_THREAD_SAFE,
                    "ObjectWriters are thread-safe whereas ObjectMapper itself is only thread-safe "
                            + "when configuring methods (such as this one) are NOT called.",
                    "com/fasterxml/jackson/databind/ObjectMapper.java:2538"),

            new Subject("objectMapper_configuredThenShared", JACKSON,
                    "com.fasterxml.jackson.databind.ObjectMapper", Contract.THREAD_SAFE,
                    "Mapper instances are fully thread-safe provided that ALL configuration of the "
                            + "instance occurs before ANY read or write calls.",
                    "com/fasterxml/jackson/databind/ObjectMapper.java:83"),

            new Subject("objectReader_readValue", JACKSON,
                    "com.fasterxml.jackson.databind.ObjectReader", Contract.THREAD_SAFE,
                    "Uses \"mutant factory\" pattern so that instances are immutable (and thus "
                            + "fully thread-safe with no external synchronization);",
                    "com/fasterxml/jackson/databind/ObjectReader.java:31"),

            new Subject("objectWriter_writeValueAsString", JACKSON,
                    "com.fasterxml.jackson.databind.ObjectWriter", Contract.THREAD_SAFE,
                    "Instances are initially constructed by ObjectMapper and can be reused in "
                            + "completely thread-safe manner with no explicit synchronization",
                    "com/fasterxml/jackson/databind/ObjectWriter.java:31"),

            // The contract for the next three is stated on the type the instance is reached
            // through, which is where these libraries put it. The instance is named in the test
            // method's javadoc; the file and line below are where the sentence lives.

            new Subject("caffeineCache_getAndPut", CAFFEINE,
                    "com.github.benmanes.caffeine.cache.Cache", Contract.THREAD_SAFE,
                    "Implementations of this interface are expected to be thread-safe and can be "
                            + "safely accessed by multiple concurrent threads.",
                    "com/github/benmanes/caffeine/cache/Cache.java:34"),

            new Subject("caffeineAsMap_computeIfAbsent", CAFFEINE,
                    "com.github.benmanes.caffeine.cache.Cache", Contract.THREAD_SAFE,
                    "Returns a view of the entries stored in this cache as a thread-safe map. ... "
                            + "A computation operation, such as ConcurrentMap#compute, performs "
                            + "the entire method invocation atomically",
                    "com/github/benmanes/caffeine/cache/Cache.java:200"),

            new Subject("pooledByteBufAllocator_bufferAndRelease", NETTY,
                    "io.netty.buffer.ByteBufAllocator", Contract.THREAD_SAFE,
                    "Implementations are responsible to allocate buffers. Implementations of this "
                            + "interface are expected to be thread-safe.",
                    "io/netty/buffer/ByteBufAllocator.java:19"),

            new Subject("concurrentReferenceHashMap_putAndGet", SPRING,
                    "org.springframework.util.ConcurrentReferenceHashMap", Contract.THREAD_SAFE,
                    "This implementation follows the same design constraints as ConcurrentHashMap "
                            + "with the exception that null values and null keys are supported.",
                    "org/springframework/util/ConcurrentReferenceHashMap.java:51"),

            // --- Fifth wave: the documented-safe denominator, widened. A zero over 23 subjects
            // --- bounds the false-positive rate near 13% at 95%, and the bound is set by the size
            // --- of the denominator rather than by the run of zeroes. These subjects are chosen
            // --- for shared mutable state behind a real mechanism, never for being trivially
            // --- safe: a stateless utility class would enlarge the denominator without ever
            // --- having been able to draw a finding.
            // ---
            // --- The JDK rows cite a file and a sentence but no line. This module runs on 21, 25
            // --- and 26, the line moves between them and the sentence does not.

            new Subject("concurrentHashMap_putAndGet", JDK,
                    "java.util.concurrent.ConcurrentHashMap", Contract.THREAD_SAFE,
                    "even though all operations are thread-safe, retrieval operations do not "
                            + "entail locking",
                    "java.base/java/util/concurrent/ConcurrentHashMap.java"),

            new Subject("copyOnWriteArrayList_addAndIterate", JDK,
                    "java.util.concurrent.CopyOnWriteArrayList", Contract.THREAD_SAFE,
                    "A thread-safe variant of ArrayList in which all mutative operations are "
                            + "implemented by making a fresh copy of the underlying array.",
                    "java.base/java/util/concurrent/CopyOnWriteArrayList.java"),

            new Subject("stringBuffer_appendAndLength", JDK,
                    "java.lang.StringBuffer", Contract.THREAD_SAFE,
                    "A thread-safe, mutable sequence of characters.",
                    "java.base/java/lang/StringBuffer.java"),

            new Subject("concurrentLinkedQueue_addAndPoll", JDK,
                    "java.util.concurrent.ConcurrentLinkedQueue", Contract.THREAD_SAFE,
                    "An unbounded thread-safe queue based on linked nodes.",
                    "java.base/java/util/concurrent/ConcurrentLinkedQueue.java"),

            new Subject("linkedBlockingQueue_offerAndPoll", JDK,
                    "java.util.concurrent.BlockingQueue", Contract.THREAD_SAFE,
                    "BlockingQueue implementations are thread-safe.",
                    "java.base/java/util/concurrent/BlockingQueue.java"),

            new Subject("hashtable_putAndGet", JDK,
                    "java.util.Hashtable", Contract.THREAD_SAFE,
                    "Unlike the new collection implementations, Hashtable is synchronized.",
                    "java.base/java/util/Hashtable.java"),

            new Subject("concurrentSkipListMap_putAndGet", JDK,
                    "java.util.concurrent.ConcurrentSkipListMap", Contract.THREAD_SAFE,
                    "Insertion, removal, update, and access operations safely execute "
                            + "concurrently by multiple threads.",
                    "java.base/java/util/concurrent/ConcurrentSkipListMap.java"),

            new Subject("synchronizedList_addUnderItsMonitor", JDK,
                    "java.util.Collections", Contract.THREAD_SAFE,
                    "Returns a synchronized (thread-safe) list backed by the specified list.",
                    "java.base/java/util/Collections.java"),

            new Subject("threadLocalRandom_nextInt", JDK,
                    "java.util.concurrent.ThreadLocalRandom", Contract.THREAD_SAFE,
                    "A random number generator (with period 2^64) isolated to the current thread.",
                    "java.base/java/util/concurrent/ThreadLocalRandom.java"),

            new Subject("atomicInteger_incrementAndGet", JDK,
                    "java.util.concurrent.atomic.AtomicInteger", Contract.THREAD_SAFE,
                    "An int value that may be updated atomically.",
                    "java.base/java/util/concurrent/atomic/AtomicInteger.java"),

            // The lang3 concurrent package states its contract once, for the package, which is
            // where commons puts it. Cited as such rather than restated per class.

            new Subject("thresholdCircuitBreaker_incrementAndCheckState", LANG3,
                    "org.apache.commons.lang3.concurrent.ThresholdCircuitBreaker", Contract.THREAD_SAFE,
                    "#Thread safe#",
                    "org/apache/commons/lang3/concurrent/ThresholdCircuitBreaker.java:49"),

            new Subject("eventCountCircuitBreaker_incrementAndCheckState", LANG3,
                    "org.apache.commons.lang3.concurrent.EventCountCircuitBreaker", Contract.THREAD_SAFE,
                    "Provides support classes for multi-threaded programming. ... These classes "
                            + "are thread-safe.",
                    "org/apache/commons/lang3/concurrent/package-info.java:20"),

            new Subject("memoizer_compute", LANG3,
                    "org.apache.commons.lang3.concurrent.Memoizer", Contract.THREAD_SAFE,
                    "Provides support classes for multi-threaded programming. ... These classes "
                            + "are thread-safe.",
                    "org/apache/commons/lang3/concurrent/package-info.java:20"),

            new Subject("constantInitializer_get", LANG3,
                    "org.apache.commons.lang3.concurrent.ConstantInitializer", Contract.THREAD_SAFE,
                    "Provides support classes for multi-threaded programming. ... These classes "
                            + "are thread-safe.",
                    "org/apache/commons/lang3/concurrent/package-info.java:20"),

            new Subject("atomicInitializer_get", LANG3,
                    "org.apache.commons.lang3.concurrent.AtomicInitializer", Contract.THREAD_SAFE,
                    "Provides support classes for multi-threaded programming. ... These classes "
                            + "are thread-safe.",
                    "org/apache/commons/lang3/concurrent/package-info.java:20"),

            new Subject("range_contains", LANG3,
                    "org.apache.commons.lang3.Range", Contract.THREAD_SAFE,
                    "#ThreadSafe# if the objects and comparator are thread-safe.",
                    "org/apache/commons/lang3/Range.java:29"),

            new Subject("staticBucketMap_putAndGet", COLLECTIONS4,
                    "org.apache.commons.collections4.map.StaticBucketMap", Contract.THREAD_SAFE,
                    "A StaticBucketMap is an efficient, thread-safe implementation of "
                            + "java.util.Map that performs well in a highly thread-contentious "
                            + "environment.",
                    "org/apache/commons/collections4/map/StaticBucketMap.java:32"),

            new Subject("commonsReferenceHashMap_putAndGet", COLLECTIONS4,
                    "org.apache.commons.collections4.map.ConcurrentReferenceHashMap", Contract.THREAD_SAFE,
                    "even though all operations are thread-safe, retrieval operations do not "
                            + "entail locking",
                    "org/apache/commons/collections4/map/ConcurrentReferenceHashMap.java:88"),

            new Subject("synchronizedCollection_addAndSize", COLLECTIONS4,
                    "org.apache.commons.collections4.collection.SynchronizedCollection", Contract.THREAD_SAFE,
                    "Decorates another Collection to synchronize its behavior for a "
                            + "multithreaded environment.",
                    "org/apache/commons/collections4/collection/SynchronizedCollection.java:26"),

            new Subject("synchronizedSortedBag_addAndCount", COLLECTIONS4,
                    "org.apache.commons.collections4.bag.SynchronizedSortedBag", Contract.THREAD_SAFE,
                    "Decorates another SortedBag to synchronize its behavior for a multithreaded "
                            + "environment.",
                    "org/apache/commons/collections4/bag/SynchronizedSortedBag.java:25"),

            new Subject("synchronizedMultiSet_addAndCount", COLLECTIONS4,
                    "org.apache.commons.collections4.multiset.SynchronizedMultiSet", Contract.THREAD_SAFE,
                    "Decorates another MultiSet to synchronize its behavior for a multithreaded "
                            + "environment.",
                    "org/apache/commons/collections4/multiset/SynchronizedMultiSet.java:25"),

            new Subject("synchronizedQueue_addAndPoll", COLLECTIONS4,
                    "org.apache.commons.collections4.queue.SynchronizedQueue", Contract.THREAD_SAFE,
                    "Decorates another Queue to synchronize its behavior for a multithreaded "
                            + "environment.",
                    "org/apache/commons/collections4/queue/SynchronizedQueue.java:24"),

            new Subject("strongInterner_intern", GUAVA,
                    "com.google.common.collect.Interners", Contract.THREAD_SAFE,
                    "Returns a new thread-safe interner which retains a strong reference to each "
                            + "instance it has interned.",
                    "com/google/common/collect/Interners.java:99"),

            new Subject("weakInterner_intern", GUAVA,
                    "com.google.common.collect.Interners", Contract.THREAD_SAFE,
                    "Returns a new thread-safe interner which retains a weak reference to each "
                            + "instance it has interned.",
                    "com/google/common/collect/Interners.java:108"),

            new Subject("guavaSynchronizedQueue_addAndPoll", GUAVA,
                    "com.google.common.collect.Queues", Contract.THREAD_SAFE,
                    "Returns a synchronized (thread-safe) queue backed by the specified queue.",
                    "com/google/common/collect/Queues.java:428"),

            new Subject("guavaSynchronizedDeque_addAndPoll", GUAVA,
                    "com.google.common.collect.Queues", Contract.THREAD_SAFE,
                    "Returns a synchronized (thread-safe) deque backed by the specified deque.",
                    "com/google/common/collect/Queues.java:462"),

            new Subject("synchronizedTable_putAndGet", GUAVA,
                    "com.google.common.collect.Tables", Contract.THREAD_SAFE,
                    "Returns a synchronized (thread-safe) table backed by the specified table.",
                    "com/google/common/collect/Tables.java:671"),

            new Subject("concurrentHashSet_addAndContains", GUAVA,
                    "com.google.common.collect.Sets", Contract.THREAD_SAFE,
                    "Creates a thread-safe set backed by a hash map. The set is backed by a "
                            + "ConcurrentHashMap instance, and thus carries the same concurrency "
                            + "guarantees.",
                    "com/google/common/collect/Sets.java:271"),

            new Subject("hashFunction_hashString", GUAVA,
                    "com.google.common.hash.HashFunction", Contract.THREAD_SAFE,
                    "stateless, and therefore thread-safe.",
                    "com/google/common/hash/HashFunction.java:43"),

            new Subject("mapMakerMap_putAndGet", GUAVA,
                    "com.google.common.collect.MapMaker", Contract.THREAD_SAFE,
                    "Builds a thread-safe map.",
                    "com/google/common/collect/MapMaker.java:273"),

            new Subject("synchronizedSupplier_get", GUAVA,
                    "com.google.common.base.Suppliers", Contract.THREAD_SAFE,
                    "Returns a supplier whose get() method synchronizes on delegate before "
                            + "calling it, making it thread-safe.",
                    "com/google/common/base/Suppliers.java:390"),

            new Subject("guavaCache_getAndPut", GUAVA,
                    "com.google.common.cache.Cache", Contract.THREAD_SAFE,
                    "Implementations of this interface are expected to be thread-safe, and can be "
                            + "safely accessed by multiple concurrent threads.",
                    "com/google/common/cache/Cache.java:35"),

            new Subject("asyncCache_getAndJoin", CAFFEINE,
                    "com.github.benmanes.caffeine.cache.AsyncCache", Contract.THREAD_SAFE,
                    "Implementations of this interface are expected to be thread-safe and can be "
                            + "safely accessed by multiple concurrent threads.",
                    "com/github/benmanes/caffeine/cache/AsyncCache.java:35"),

            new Subject("asyncLoadingCache_getAndJoin", CAFFEINE,
                    "com.github.benmanes.caffeine.cache.AsyncLoadingCache", Contract.THREAD_SAFE,
                    "Implementations of this interface are expected to be thread-safe and can be "
                            + "safely accessed by multiple concurrent threads.",
                    "com/github/benmanes/caffeine/cache/AsyncLoadingCache.java:29"),

            new Subject("caffeineLoadingCache_get", CAFFEINE,
                    "com.github.benmanes.caffeine.cache.LoadingCache", Contract.THREAD_SAFE,
                    "Implementations of this interface are expected to be thread-safe and can be "
                            + "safely accessed by multiple concurrent threads.",
                    "com/github/benmanes/caffeine/cache/LoadingCache.java:31"),

            new Subject("unpooledByteBufAllocator_bufferAndRelease", NETTY,
                    "io.netty.buffer.ByteBufAllocator", Contract.THREAD_SAFE,
                    "Implementations are responsible to allocate buffers. Implementations of this "
                            + "interface are expected to be thread-safe.",
                    "io/netty/buffer/ByteBufAllocator.java:19"),

            new Subject("conversionService_convert", SPRING,
                    "org.springframework.core.convert.ConversionService", Contract.THREAD_SAFE,
                    "Call convert(Object, Class) to perform a thread-safe type conversion using "
                            + "this system.",
                    "org/springframework/core/convert/ConversionService.java:23"),

            // --- Sixth wave: the safe side widened from 60 to 100, and the unsafe side from 22
            // --- to 39. A zero over 60 bounds the false-positive rate at 5.0% at 95%; over 100,
            // --- at 3.0%. The same bar as the fifth wave: shared mutable state behind a real
            // --- mechanism, never a stateless utility.
            // ---
            // --- The list was fixed before the first run, from a survey of all eight libraries
            // --- and the JDK, and no row was added or dropped after seeing what it drew. A safe
            // --- subject kept for having stayed quiet would shrink the bound without making the
            // --- claim any stronger.
            // ---
            // --- Documented-safe, guava: synchronized decorators over structures the corpus
            // --- already shares unguarded, atomics, and cache and registry state the fourth
            // --- wave's rows never reached.

            new Subject("synchronizedBiMap_forcePutAndInverse", GUAVA,
                    "com.google.common.collect.Maps", Contract.THREAD_SAFE,
                    "Returns a synchronized (thread-safe) bimap backed by the specified bimap.",
                    "com/google/common/collect/Maps.java:1652"),

            new Subject("guavaSynchronizedNavigableMap_putAndPollFirst", GUAVA,
                    "com.google.common.collect.Maps", Contract.THREAD_SAFE,
                    "Returns a synchronized (thread-safe) navigable map backed by the specified "
                            + "navigable map.",
                    "com/google/common/collect/Maps.java:3644"),

            new Subject("guavaSynchronizedNavigableSet_addAndPollFirst", GUAVA,
                    "com.google.common.collect.Sets", Contract.THREAD_SAFE,
                    "Returns a synchronized (thread-safe) navigable set backed by the specified "
                            + "navigable set.",
                    "com/google/common/collect/Sets.java:1976"),

            new Subject("synchronizedSetMultimap_putAndRemove", GUAVA,
                    "com.google.common.collect.Multimaps", Contract.THREAD_SAFE,
                    "Returns a synchronized (thread-safe) SetMultimap backed by the specified "
                            + "multimap.",
                    "com/google/common/collect/Multimaps.java:895"),

            new Subject("synchronizedListMultimap_putAndRemove", GUAVA,
                    "com.google.common.collect.Multimaps", Contract.THREAD_SAFE,
                    "Returns a synchronized (thread-safe) ListMultimap backed by the specified "
                            + "multimap.",
                    "com/google/common/collect/Multimaps.java:981"),

            new Subject("expiringMemoizedSupplier_get", GUAVA,
                    "com.google.common.base.Suppliers", Contract.THREAD_SAFE,
                    "The returned supplier is thread-safe.",
                    "com/google/common/base/Suppliers.java:227"),

            new Subject("atomicDouble_addAndCompareAndSet", GUAVA,
                    "com.google.common.util.concurrent.AtomicDouble", Contract.THREAD_SAFE,
                    "A double value that may be updated atomically.",
                    "com/google/common/util/concurrent/AtomicDouble.java:33"),

            new Subject("atomicDoubleArray_addAndCompareAndSet", GUAVA,
                    "com.google.common.util.concurrent.AtomicDoubleArray", Contract.THREAD_SAFE,
                    "A double array in which elements may be updated atomically.",
                    "com/google/common/util/concurrent/AtomicDoubleArray.java:33"),

            new Subject("simpleStatsCounter_recordAndSnapshot", GUAVA,
                    "com.google.common.cache.AbstractCache.SimpleStatsCounter", Contract.THREAD_SAFE,
                    "A thread-safe StatsCounter implementation for use by Cache implementors.",
                    "com/google/common/cache/AbstractCache.java:205"),

            new Subject("guavaCacheAsMap_merge", GUAVA,
                    "com.google.common.cache.Cache", Contract.THREAD_SAFE,
                    "Returns a view of the entries stored in this cache as a thread-safe map.",
                    "com/google/common/cache/Cache.java:169"),

            new Subject("eventBus_registerAndUnregister", GUAVA,
                    "com.google.common.eventbus.EventBus", Contract.THREAD_SAFE,
                    "This class is safe for concurrent use.",
                    "com/google/common/eventbus/EventBus.java:145"),

            // --- Documented-safe, commons: lang3's concurrent package, whose classes own
            // --- executors and timers, and its lock visitors, which guard with j.u.c. locks
            // --- rather than monitors.

            new Subject("timedSemaphore_tryAcquire", LANG3,
                    "org.apache.commons.lang3.concurrent.TimedSemaphore", Contract.THREAD_SAFE,
                    "Provides support classes for multi-threaded programming. ... These classes "
                            + "are thread-safe.",
                    "org/apache/commons/lang3/concurrent/package-info.java:20"),

            new Subject("backgroundInitializer_startAndGet", LANG3,
                    "org.apache.commons.lang3.concurrent.BackgroundInitializer", Contract.THREAD_SAFE,
                    "Provides support classes for multi-threaded programming. ... These classes "
                            + "are thread-safe.",
                    "org/apache/commons/lang3/concurrent/package-info.java:20"),

            new Subject("basicThreadFactory_newThread", LANG3,
                    "org.apache.commons.lang3.concurrent.BasicThreadFactory", Contract.THREAD_SAFE,
                    "Provides support classes for multi-threaded programming. ... These classes "
                            + "are thread-safe.",
                    "org/apache/commons/lang3/concurrent/package-info.java:20"),

            new Subject("readWriteLockVisitor_writeAndRead", LANG3,
                    "org.apache.commons.lang3.concurrent.locks.LockingVisitors", Contract.THREAD_SAFE,
                    "Locking may be preferable to synchronization or when an application needs a "
                            + "distinction between read access (multiple threads may have read "
                            + "access concurrently) and write access (only one thread may have "
                            + "write access at any given time).",
                    "org/apache/commons/lang3/concurrent/locks/LockingVisitors.java:36"),

            new Subject("stampedLockVisitor_writeAndRead", LANG3,
                    "org.apache.commons.lang3.concurrent.locks.LockingVisitors", Contract.THREAD_SAFE,
                    "Locking may be preferable to synchronization or when an application needs a "
                            + "distinction between read access (multiple threads may have read "
                            + "access concurrently) and write access (only one thread may have "
                            + "write access at any given time).",
                    "org/apache/commons/lang3/concurrent/locks/LockingVisitors.java:36"),

            new Subject("synchronizedCircularFifoQueue_addAndPoll", COLLECTIONS4,
                    "org.apache.commons.collections4.QueueUtils", Contract.THREAD_SAFE,
                    "Returns a synchronized (thread-safe) queue backed by the given queue.",
                    "org/apache/commons/collections4/QueueUtils.java:71"),

            // --- Documented-safe, JDK: queues and deques behind locks and CAS, the synchronized
            // --- decorators the fifth wave did not take, and the two RNGs whose javadoc promises
            // --- concurrent use. Queue bodies offer before they poll and stay far below
            // --- capacity, so BlockingQueueDetector's thresholds are not what is being tested.

            new Subject("concurrentLinkedDeque_offerFirstAndPollLast", JDK,
                    "java.util.concurrent.ConcurrentLinkedDeque", Contract.THREAD_SAFE,
                    "Concurrent insertion, removal, and access operations execute safely across "
                            + "multiple threads.",
                    "java.base/java/util/concurrent/ConcurrentLinkedDeque.java"),

            new Subject("linkedBlockingDeque_offerAndPollLast", JDK,
                    "java.util.concurrent.BlockingDeque", Contract.THREAD_SAFE,
                    "Like any BlockingQueue, a BlockingDeque is thread safe, does not permit null "
                            + "elements, and may (or may not) be capacity-constrained.",
                    "java.base/java/util/concurrent/BlockingDeque.java"),

            new Subject("arrayBlockingQueue_offerAndPoll", JDK,
                    "java.util.concurrent.BlockingQueue", Contract.THREAD_SAFE,
                    "BlockingQueue implementations are thread-safe. All queuing methods achieve "
                            + "their effects atomically using internal locks or other forms of "
                            + "concurrency control.",
                    "java.base/java/util/concurrent/BlockingQueue.java"),

            new Subject("priorityBlockingQueue_offerAndPoll", JDK,
                    "java.util.concurrent.BlockingQueue", Contract.THREAD_SAFE,
                    "BlockingQueue implementations are thread-safe. All queuing methods achieve "
                            + "their effects atomically using internal locks or other forms of "
                            + "concurrency control.",
                    "java.base/java/util/concurrent/BlockingQueue.java"),

            new Subject("linkedTransferQueue_offerAndPoll", JDK,
                    "java.util.concurrent.BlockingQueue", Contract.THREAD_SAFE,
                    "BlockingQueue implementations are thread-safe. All queuing methods achieve "
                            + "their effects atomically using internal locks or other forms of "
                            + "concurrency control.",
                    "java.base/java/util/concurrent/BlockingQueue.java"),

            new Subject("concurrentSkipListSet_addAndContains", JDK,
                    "java.util.concurrent.ConcurrentSkipListSet", Contract.THREAD_SAFE,
                    "Insertion, removal, and access operations safely execute concurrently by "
                            + "multiple threads.",
                    "java.base/java/util/concurrent/ConcurrentSkipListSet.java"),

            new Subject("copyOnWriteArraySet_addAndIterate", JDK,
                    "java.util.concurrent.CopyOnWriteArraySet", Contract.THREAD_SAFE,
                    "A Set that uses an internal CopyOnWriteArrayList for all of its operations. "
                            + "... It is thread-safe.",
                    "java.base/java/util/concurrent/CopyOnWriteArraySet.java"),

            new Subject("vector_addAndGet", JDK,
                    "java.util.Vector", Contract.THREAD_SAFE,
                    "Unlike the new collection implementations, Vector is synchronized.",
                    "java.base/java/util/Vector.java"),

            new Subject("synchronizedMap_putAndGet", JDK,
                    "java.util.Collections", Contract.THREAD_SAFE,
                    "Returns a synchronized (thread-safe) map backed by the specified map.",
                    "java.base/java/util/Collections.java"),

            new Subject("synchronizedNavigableMap_putAndCeilingKey", JDK,
                    "java.util.Collections", Contract.THREAD_SAFE,
                    "Returns a synchronized (thread-safe) navigable map backed by the specified "
                            + "navigable map.",
                    "java.base/java/util/Collections.java"),

            new Subject("synchronizedSet_addAndContains", JDK,
                    "java.util.Collections", Contract.THREAD_SAFE,
                    "Returns a synchronized (thread-safe) set backed by the specified set.",
                    "java.base/java/util/Collections.java"),

            new Subject("random_nextInt", JDK,
                    "java.util.Random", Contract.THREAD_SAFE,
                    "Instances of java.util.Random are threadsafe.",
                    "java.base/java/util/Random.java"),

            new Subject("secureRandom_nextBytes", JDK,
                    "java.security.SecureRandom", Contract.THREAD_SAFE,
                    "SecureRandom objects are safe for use by multiple concurrent threads.",
                    "java.base/java/security/SecureRandom.java"),

            new Subject("properties_setPropertyAndGetProperty", JDK,
                    "java.util.Properties", Contract.THREAD_SAFE,
                    "This class is thread-safe: multiple threads can share a single Properties "
                            + "object without the need for external synchronization.",
                    "java.base/java/util/Properties.java"),

            new Subject("atomicLong_incrementAndGet", JDK,
                    "java.util.concurrent.atomic.AtomicLong", Contract.THREAD_SAFE,
                    "A long value that may be updated atomically.",
                    "java.base/java/util/concurrent/atomic/AtomicLong.java"),

            new Subject("atomicReference_updateAndGet", JDK,
                    "java.util.concurrent.atomic.AtomicReference", Contract.THREAD_SAFE,
                    "An object reference that may be updated atomically.",
                    "java.base/java/util/concurrent/atomic/AtomicReference.java"),

            // --- Documented-safe, jackson, caffeine and netty: eviction, interning and
            // --- allocation state the fourth and fifth waves' single-key bodies never reach.

            new Subject("jacksonLruMap_putAndEvict", JACKSON,
                    "com.fasterxml.jackson.databind.util.LRUMap", Contract.THREAD_SAFE,
                    "Is thread-safe and does NOT require external synchronization",
                    "com/fasterxml/jackson/databind/util/LRUMap.java:22"),

            new Subject("caffeineStrongInterner_intern", CAFFEINE,
                    "com.github.benmanes.caffeine.cache.Interner", Contract.THREAD_SAFE,
                    "Returns a new thread-safe interner that retains a strong reference to each "
                            + "instance it has interned, thus preventing these instances from "
                            + "being garbage-collected.",
                    "com/github/benmanes/caffeine/cache/Interner.java:61"),

            new Subject("caffeineWeakInterner_intern", CAFFEINE,
                    "com.github.benmanes.caffeine.cache.Interner", Contract.THREAD_SAFE,
                    "Returns a new thread-safe interner that retains a weak reference to each "
                            + "instance it has interned, and so does not prevent these instances "
                            + "from being garbage-collected.",
                    "com/github/benmanes/caffeine/cache/Interner.java:72"),

            new Subject("caffeineBoundedCache_evictUnderPressure", CAFFEINE,
                    "com.github.benmanes.caffeine.cache.Cache", Contract.THREAD_SAFE,
                    "Implementations of this interface are expected to be thread-safe and can be "
                            + "safely accessed by multiple concurrent threads.",
                    "com/github/benmanes/caffeine/cache/Cache.java:34"),

            new Subject("asyncCacheSynchronous_asMapMerge", CAFFEINE,
                    "com.github.benmanes.caffeine.cache.AsyncCache", Contract.THREAD_SAFE,
                    "a thread-safe synchronous view of this cache",
                    "com/github/benmanes/caffeine/cache/AsyncCache.java:208"),

            new Subject("concurrentStatsCounter_recordAndSnapshot", CAFFEINE,
                    "com.github.benmanes.caffeine.cache.stats.ConcurrentStatsCounter",
                    Contract.THREAD_SAFE,
                    "A thread-safe StatsCounter implementation for use by Cache implementors.",
                    "com/github/benmanes/caffeine/cache/stats/ConcurrentStatsCounter.java:28"),

            new Subject("adaptiveByteBufAllocator_bufferAndRelease", NETTY,
                    "io.netty.buffer.ByteBufAllocator", Contract.THREAD_SAFE,
                    "Implementations are responsible to allocate buffers. Implementations of this "
                            + "interface are expected to be thread-safe.",
                    "io/netty/buffer/ByteBufAllocator.java:19"),

            // --- Documented NOT thread-safe, JDK. Six of these are the first lane-one subjects
            // --- whose misuse an agent-fed detector other than AtomicityValidator and
            // --- SharedCollectionDetector models: StringBuilder, SimpleDateFormat (directly and
            // --- through DateFormat), Matcher, DecimalFormat and Formatter.

            new Subject("stringBuilder_appendAndLength", JDK,
                    "java.lang.StringBuilder", Contract.NOT_THREAD_SAFE,
                    "Instances of StringBuilder are not safe for use by multiple threads.",
                    "java.base/java/lang/StringBuilder.java"),

            new Subject("simpleDateFormat_format", JDK,
                    "java.text.SimpleDateFormat", Contract.NOT_THREAD_SAFE,
                    "Date formats are not synchronized. It is recommended to create separate "
                            + "format instances for each thread. If multiple threads access a "
                            + "format concurrently, it must be synchronized externally.",
                    "java.base/java/text/SimpleDateFormat.java"),

            new Subject("dateFormat_formatThroughSupertype", JDK,
                    "java.text.DateFormat", Contract.NOT_THREAD_SAFE,
                    "Date formats are not synchronized. It is recommended to create separate "
                            + "format instances for each thread. If multiple threads access a "
                            + "format concurrently, it must be synchronized externally.",
                    "java.base/java/text/DateFormat.java"),

            new Subject("matcher_resetFindAndGroup", JDK,
                    "java.util.regex.Matcher", Contract.NOT_THREAD_SAFE,
                    "Instances of this class are not safe for use by multiple concurrent threads.",
                    "java.base/java/util/regex/Matcher.java"),

            new Subject("decimalFormat_format", JDK,
                    "java.text.DecimalFormat", Contract.NOT_THREAD_SAFE,
                    "Decimal formats are generally not synchronized. It is recommended to create "
                            + "separate format instances for each thread. If multiple threads "
                            + "access a format concurrently, it must be synchronized externally.",
                    "java.base/java/text/DecimalFormat.java"),

            new Subject("formatter_format", JDK,
                    "java.util.Formatter", Contract.NOT_THREAD_SAFE,
                    "Formatters are not necessarily safe for multithreaded access. Thread safety "
                            + "is optional and is the responsibility of users of methods in this "
                            + "class.",
                    "java.base/java/util/Formatter.java"),

            new Subject("arrayDeque_offerAndPoll", JDK,
                    "java.util.ArrayDeque", Contract.NOT_THREAD_SAFE,
                    "They are not thread-safe; in the absence of external synchronization, they "
                            + "do not support concurrent access by multiple threads.",
                    "java.base/java/util/ArrayDeque.java"),

            new Subject("priorityQueue_offerAndPoll", JDK,
                    "java.util.PriorityQueue", Contract.NOT_THREAD_SAFE,
                    "Note that this implementation is not synchronized. Multiple threads should "
                            + "not access a PriorityQueue instance concurrently if any of the "
                            + "threads modifies the queue.",
                    "java.base/java/util/PriorityQueue.java"),

            // --- Documented NOT thread-safe, libraries: sorted and linked multimaps and tables,
            // --- builders, a stopwatch and a token buffer, each an unguarded shape the corpus
            // --- did not yet hold.

            new Subject("treeMultimap_putAndRemove", GUAVA,
                    "com.google.common.collect.TreeMultimap", Contract.NOT_THREAD_SAFE,
                    "This class is not threadsafe when any concurrent operations update the "
                            + "multimap.",
                    "com/google/common/collect/TreeMultimap.java:64"),

            new Subject("linkedHashMultimap_putAndRemove", GUAVA,
                    "com.google.common.collect.LinkedHashMultimap", Contract.NOT_THREAD_SAFE,
                    "This class is not threadsafe when any concurrent operations update the "
                            + "multimap.",
                    "com/google/common/collect/LinkedHashMultimap.java:70"),

            new Subject("treeBasedTable_putAndRemove", GUAVA,
                    "com.google.common.collect.TreeBasedTable", Contract.NOT_THREAD_SAFE,
                    "Note that this implementation is not synchronized. If multiple threads "
                            + "access this table concurrently and one of the threads modifies the "
                            + "table, it must be synchronized externally.",
                    "com/google/common/collect/TreeBasedTable.java:63"),

            new Subject("pairedStatsAccumulator_add", GUAVA,
                    "com.google.common.math.PairedStatsAccumulator", Contract.NOT_THREAD_SAFE,
                    "This class is not thread safe.",
                    "com/google/common/math/PairedStatsAccumulator.java:28"),

            new Subject("hashSetValuedHashMap_put", COLLECTIONS4,
                    "org.apache.commons.collections4.multimap.HashSetValuedHashMap",
                    Contract.NOT_THREAD_SAFE,
                    "Note that HashSetValuedHashMap is not synchronized and is not thread-safe.",
                    "org/apache/commons/collections4/multimap/HashSetValuedHashMap.java:34"),

            new Subject("hashCodeBuilder_appendAndHash", LANG3,
                    "org.apache.commons.lang3.builder.HashCodeBuilder", Contract.NOT_THREAD_SAFE,
                    "These classes are not thread-safe.",
                    "org/apache/commons/lang3/builder/package-info.java:20"),

            new Subject("springStopWatch_startStop", SPRING,
                    "org.springframework.util.StopWatch", Contract.NOT_THREAD_SAFE,
                    "Note that this object is not designed to be thread-safe and does not use "
                            + "synchronization.",
                    "org/springframework/util/StopWatch.java:34"),

            new Subject("linkedMultiValueMap_addAndRemove", SPRING,
                    "org.springframework.util.LinkedMultiValueMap", Contract.NOT_THREAD_SAFE,
                    "This Map implementation is generally not thread-safe. It is primarily "
                            + "designed for data structures exposed from request objects, for use "
                            + "in a single thread only.",
                    "org/springframework/util/LinkedMultiValueMap.java:29"),

            new Subject("tokenBuffer_writeNumber", JACKSON,
                    "com.fasterxml.jackson.databind.util.TokenBuffer", Contract.NOT_THREAD_SAFE,
                    "Note: instances are not synchronized, that is, they are not thread-safe if "
                            + "there are concurrent appends to the underlying buffer.",
                    "com/fasterxml/jackson/databind/util/TokenBuffer.java:243")
    );

    /**
     * The agent-pair lane's subjects: JDK types, with bodies that record nothing.
     *
     * <p>These detectors are fed by a call site the agent substitutes, so there is no
     * {@code record*} call that could stand in for the feed and no way to reach them from the
     * recording lane. Each pair is therefore written the way the bug is actually written: one
     * instance in a static field that every thread calls, against one instance per thread. The
     * two bodies are otherwise the same code, which is what makes the silent half evidence -
     * every substitution the firing half goes through, the confined half goes through too, and
     * the detector still has to tell them apart.
     */
    private static final List<RecordingSubject> AGENT_SUBJECTS = List.of(

            // --- The shared-instance family. Seven JDK types that keep mutable state across a
            //     call, are documented as unsafe to share, and are expensive enough to build that
            //     caching one in a field is the normal thing to do. That is the whole bug: the
            //     field outlives the confinement its author assumed.

            new RecordingSubject("agent_simpleDateFormat_oneInstanceForEveryThread", JDK,
                    "java.text.SimpleDateFormat",
                    DetectorType.SIMPLE_DATE_FORMAT, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "format() writes into the instance's own Calendar before reading it back, so "
                            + "two threads in one instance interleave a write with a read. The "
                            + "class javadoc says to synchronize or give each thread its own",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_simpleDateFormat_oneInstancePerThread", JDK,
                    "java.text.SimpleDateFormat",
                    DetectorType.SIMPLE_DATE_FORMAT, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the ThreadLocal supplier is the fix the javadoc names. The call site the "
                            + "agent substitutes is the same one, so a finding here would mean "
                            + "the detector reports the type rather than the sharing"),

            new RecordingSubject("agent_matcher_oneInstanceForEveryThread", JDK,
                    "java.util.regex.Matcher",
                    DetectorType.SHARED_MATCHER, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a Matcher carries the append position and the group bounds of the last "
                            + "match, so find() on a shared one leaves group() reading another "
                            + "thread's result. Pattern is thread-safe and Matcher is not",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_matcher_oneInstancePerThread", JDK,
                    "java.util.regex.Matcher",
                    DetectorType.SHARED_MATCHER, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "each thread calls matcher() on the shared Pattern, which is the documented "
                            + "way to use one. Sharing the Pattern and not the Matcher must read "
                            + "as correct or the detector is flagging the regex package"),

            new RecordingSubject("agent_messageDigest_oneInstanceForEveryThread", JDK,
                    "java.security.MessageDigest",
                    DetectorType.SHARED_MESSAGE_DIGEST, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "update() accumulates into the instance and digest() drains it, so two "
                            + "threads sharing one produce a hash over an interleaving of both "
                            + "inputs. This one is silent in production: the digest is wrong, "
                            + "not absent",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_messageDigest_oneInstancePerThread", JDK,
                    "java.security.MessageDigest",
                    DetectorType.SHARED_MESSAGE_DIGEST, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "getInstance() per thread is the documented pattern and the JCA is built "
                            + "for it. The threads still all call update() and digest(), so the "
                            + "substituted call sites see the same traffic as the firing row"),

            new RecordingSubject("agent_mac_oneInstanceForEveryThread", JDK,
                    "javax.crypto.Mac",
                    DetectorType.SHARED_STATEFUL_CRYPTO, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "update() folds bytes into the instance's running state and doFinal() "
                            + "finishes and resets it, so two threads sharing one Mac compute a "
                            + "tag over an interleaving of both inputs or throw from inside the "
                            + "provider. No recording call: the woven call sites are the feed "
                            + "(#1321)",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_mac_oneInstancePerThread", JDK,
                    "javax.crypto.Mac",
                    DetectorType.SHARED_STATEFUL_CRYPTO, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "a Mac per thread, initialised with the same key. The threads still all call "
                            + "update() and doFinal(), so the substituted call sites see the same "
                            + "traffic as the firing row"),

            new RecordingSubject("agent_calendar_oneInstanceForEveryThread", JDK,
                    "java.util.Calendar",
                    DetectorType.CALENDAR, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "get() computes the whole field set from the instance's time on first call "
                            + "and caches it, so a set() from another thread invalidates a read "
                            + "already in flight. Calendar's own javadoc states no thread-safety "
                            + "contract, so the ground truth here is that field cache, not a "
                            + "quoted sentence",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_calendar_oneInstancePerThread", JDK,
                    "java.util.Calendar",
                    DetectorType.CALENDAR, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "getInstance() returns a fresh Calendar, so the confined body does the same "
                            + "get/set traffic against state no other thread can see"),

            new RecordingSubject("agent_stringBuilder_oneInstanceForEveryThread", JDK,
                    "java.lang.StringBuilder",
                    DetectorType.STRING_BUILDER, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "append() reads count, writes the array and then writes count back, "
                            + "unsynchronized by design - StringBuffer exists because "
                            + "StringBuilder dropped the locking. A shared one loses appends or "
                            + "throws from the array copy",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_stringBuilder_oneInstancePerThread", JDK,
                    "java.lang.StringBuilder",
                    DetectorType.STRING_BUILDER, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "a StringBuilder local to the body is the overwhelmingly common use, and the "
                            + "one the compiler itself emits for string concatenation. A finding "
                            + "here would fire on most Java ever written"),

            new RecordingSubject("agent_decimalFormat_oneInstanceForEveryThread", JDK,
                    "java.text.DecimalFormat",
                    DetectorType.SHARED_DECIMAL_FORMAT, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "DecimalFormat inherits NumberFormat's mutable digit list and formats "
                            + "through it, so a shared instance interleaves two numbers into one "
                            + "buffer. NumberFormat's javadoc states formats are not "
                            + "synchronized",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_decimalFormat_oneInstancePerThread", JDK,
                    "java.text.DecimalFormat",
                    DetectorType.SHARED_DECIMAL_FORMAT, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the ThreadLocal twin is the documented remedy, and the pattern string is "
                            + "identical, so nothing but the sharing separates the two rows"),

            new RecordingSubject("agent_formatter_oneInstanceForEveryThread", JDK,
                    "java.util.Formatter",
                    DetectorType.SHARED_FORMATTER, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a Formatter appends into the Appendable it was constructed over and keeps "
                            + "the last IOException, so sharing one interleaves output as well "
                            + "as error state. Its javadoc requires external synchronization",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_formatter_oneInstancePerThread", JDK,
                    "java.util.Formatter",
                    DetectorType.SHARED_FORMATTER, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "each thread formats through its own Formatter over its own StringBuilder, "
                            + "which is what String.format does internally on every call"),

            // --- The coordination and lock families. These types are thread-safe and sharing
            //     them is the point, so nothing here turns on which object is the receiver. What
            //     the detector reports is protocol: a permit that never came back, an await whose
            //     false return was discarded, two locks nested both ways round. The correct twin
            //     is the same protocol, completed.

            new RecordingSubject("agent_semaphore_permitNeverReturned", JDK,
                    "java.util.concurrent.Semaphore",
                    DetectorType.SEMAPHORE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the body acquires and never releases, so acquireCount exceeds releaseCount. "
                            + "A leaked permit is the semaphore bug that does not announce "
                            + "itself: the pool just gets smaller until it is empty",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_semaphore_permitReturnedInFinally", JDK,
                    "java.util.concurrent.Semaphore",
                    DetectorType.SEMAPHORE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "acquire-try-finally-release is the documented shape and leaves the two "
                            + "counts equal. Both rows go through the same substituted call "
                            + "sites, so a finding here would mean the detector counts calls "
                            + "rather than balance"),

            new RecordingSubject("agent_countDownLatch_awaitTimedOut", JDK,
                    "java.util.concurrent.CountDownLatch",
                    DetectorType.COUNTDOWN_LATCH, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "await(1, MILLISECONDS) on a latch nothing counts down must return false, and "
                            + "the discarded false is the finding. The count is one and no thread "
                            + "in the run can reach it, so the timeout is structural rather than "
                            + "a race the scheduler might win",
                    IssueSeverity.CRITICAL),

            new RecordingSubject("agent_countDownLatch_awaitSawItsCount", JDK,
                    "java.util.concurrent.CountDownLatch",
                    DetectorType.COUNTDOWN_LATCH, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same thread counts the latch down before awaiting it, so the timed await "
                            + "returns true with no timing assumption at all. Same await(long, "
                            + "TimeUnit) call site, opposite outcome"),

            // --- The two coordination detectors that were classified AGENT-fed and could not
            //     report there. Every record path on both resolved through a registry only the
            //     public register* methods populated, and no hook called one, so both iterated an
            //     empty map whatever the woven call sites delivered (#436). The hooks now register
            //     on first observation, inferring the latch's starting count and the queue's bound
            //     from the object itself, and these four rows are what says so: written as
            //     agent-lane rows, they cannot reach a register* call even if they wanted to.
            //
            //     Both subjects are created inside the body, like the semaphore above. Each body
            //     execution therefore gets its own, so a row's arithmetic is over its own calls
            //     and cannot depend on how the 240 executions interleaved.

            new RecordingSubject("agent_latchMisuse_countedDownPastItsCount", JDK,
                    "java.util.concurrent.CountDownLatch",
                    DetectorType.LATCH_MISUSE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a latch of two counted down three times is the extraCountDowns condition exactly. "
                            + "Nothing declares the count here: it has to be read off getCount() "
                            + "before the first countDown, which is the inference this row "
                            + "measures. If each call stands for one arrival, the latch opened "
                            + "early. A latch of one cannot, so it is never reported (#1767)",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_latchMisuse_oneSignalSentTwice", JDK,
                    "java.util.concurrent.CountDownLatch",
                    DetectorType.LATCH_MISUSE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "a latch of one counted down on the success path and again in finally. At zero "
                            + "countDown() does nothing, so nothing can go wrong (#1767)"),

            new RecordingSubject("agent_latchMisuse_countedDownExactly", JDK,
                    "java.util.concurrent.CountDownLatch",
                    DetectorType.LATCH_MISUSE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same latch and the same two call sites, counted down twice. Neither "
                            + "condition holds: two is not above two, and two is not below two. "
                            + "An inferred count that came out too small would fire here, which "
                            + "is what makes this row the evidence and not the ceremony"),

            new RecordingSubject("agent_blockingQueue_filledToCapacity", JDK,
                    "java.util.concurrent.ArrayBlockingQueue",
                    DetectorType.BLOCKING_QUEUE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a queue of two put and offered to before anything is polled peaks at two of "
                            + "two, which is the 90% saturation threshold. The bound is nowhere in "
                            + "the body: remainingCapacity() + size() is where it comes from. One "
                            + "thread's own queue, so the peak is arithmetic rather than a race",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_blockingQueue_drainedAsItFilled", JDK,
                    "java.util.concurrent.ArrayBlockingQueue",
                    DetectorType.BLOCKING_QUEUE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same three call sites on the same bound, with a poll between the put and "
                            + "the offer, so the peak never leaves one. A queue that keeps up with "
                            + "its producer is the ordinary case and must not read as saturated"),

            new RecordingSubject("agent_blockingQueue_rejectionDiscarded", JDK,
                    "java.util.concurrent.ArrayBlockingQueue",
                    DetectorType.BLOCKING_QUEUE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "two puts fill a queue of two, then an offer as a statement: the false it "
                            + "returns is popped before anything can read it, and that element "
                            + "is gone with nothing in the program knowing. The weaver reads the "
                            + "POP after the call and hands the popped boolean to the detector "
                            + "(#454); the finding is the drop, not the rejection",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_blockingQueue_discardedOfferAccepted", JDK,
                    "java.util.concurrent.ArrayBlockingQueue",
                    DetectorType.BLOCKING_QUEUE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same puts and the same offer-as-a-statement, with a poll after each put, "
                            + "so the offer is accepted and the popped boolean is true. Offering "
                            + "into a queue with room and not looking is the commonest shape in "
                            + "production; a lookahead that reported every popped result would "
                            + "fire here, and the peak never leaves one so saturation cannot "
                            + "carry it either"),

            new RecordingSubject("agent_sleep_whileHoldingTheMonitor", JDK,
                    "java.lang.Thread",
                    DetectorType.SLEEP_IN_LOCK, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "sleeping inside a synchronized method holds the monitor for the whole "
                            + "duration, so every other thread waits on a lock whose holder is "
                            + "doing nothing. Whether a sleep is a bug depends entirely on that, "
                            + "which is why the substitution carries the monitor with it",
                    IssueSeverity.MEDIUM),

            new RecordingSubject("agent_sleep_holdingNothing", JDK,
                    "java.lang.Thread",
                    DetectorType.SLEEP_IN_LOCK, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same Thread.sleep(1) with no monitor held. A sleep is not a finding, and "
                            + "a detector that reported this one would fire on every backoff loop "
                            + "and every poll interval ever written"),

            new RecordingSubject("agent_blockingIo_fileReadHoldingTheMonitor", JDK,
                    "java.nio.file.Files",
                    DetectorType.BLOCKING_IO_UNDER_LOCK, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "reading a file inside a synchronized method holds the monitor for the whole "
                            + "read, so every other caller waits on the disk. The woven "
                            + "Files.readString asks the woven lockset, which knows the monitor "
                            + "(#2185)",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_blockingIo_fileReadBeforeTheMonitor", JDK,
                    "java.nio.file.Files",
                    DetectorType.BLOCKING_IO_UNDER_LOCK, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same Files.readString made before the monitor is taken, only to publish "
                            + "what was read. Reading a file is not the finding; holding a lock "
                            + "across the read is"),

            new RecordingSubject("agent_contextLoss_auditTaskReadsTheInheritableTenant", JDK,
                    "java.lang.InheritableThreadLocal",
                    DetectorType.ASYNC_CONTEXT_PROPAGATION_LOSS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a request sets its tenant in an InheritableThreadLocal and audits on a pool whose "
                            + "worker started before any tenant was set, so the audit task finds none. "
                            + "The woven submit carries the tenant the submitter set, and the woven get "
                            + "inside the task is compared with it (#2187)",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_contextLoss_auditTaskRestoresTheTenant", JDK,
                    "java.lang.InheritableThreadLocal",
                    DetectorType.ASYNC_CONTEXT_PROPAGATION_LOSS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same audit task sets the tenant its submitter captured before reading it, "
                            + "as a propagating executor wrapper does"),

            new RecordingSubject("agent_deadline_attemptWritesAfterItsOrTimeout", JDK,
                    "java.util.concurrent.CompletableFuture",
                    DetectorType.DEADLINE_OUTLIVED_MUTATION, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a payment attempt bounded by orTimeout outlives its deadline and merges into the "
                            + "ledger it was handed after the caller gave up, so a retry and the "
                            + "timed-out attempt can both apply. The woven orTimeout puts the deadline "
                            + "on the task the woven supplyAsync handed over (#2186)",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_deadline_attemptChecksItsFutureFirst", JDK,
                    "java.util.concurrent.CompletableFuture",
                    DetectorType.DEADLINE_OUTLIVED_MUTATION, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same attempt asks its bounded future before writing and stops once the "
                            + "caller gave up: the cooperative-cancellation fix"),

            new RecordingSubject("agent_alienCall_listenerNotifiedUnderTheBusMonitor", JDK,
                    "java.util.function.Consumer",
                    DetectorType.ALIEN_CALL_UNDER_LOCK, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the open-call rule of Java Concurrency in Practice 10.1.4: a bus notifies a "
                            + "listener declared in another package while holding its own monitor, and the "
                            + "listener takes a lock of its own, so one call in the other order "
                            + "deadlocks the two. The woven Consumer.accept opens the frame and the "
                            + "listener's monitor is taken inside it (#2184)",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_alienCall_listenerNotifiedAfterTheMonitor", JDK,
                    "java.util.function.Consumer",
                    DetectorType.ALIEN_CALL_UNDER_LOCK, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same bus and listener, notified from a copy taken under the monitor after "
                            + "it was released: the open-call fix"),

            new RecordingSubject("agent_mappedBuffer_unmapsOnceTheReaderLooksDone", JDK,
                    "java.nio.MappedByteBuffer",
                    DetectorType.MAPPED_BYTE_BUFFER_LIFECYCLE_RACE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a closer unmaps a mapped segment through Unsafe.invokeCleaner once its reader "
                            + "has set an opaque flag: no synchronization action orders the "
                            + "unmap after the read, so the woven read and cleaner call share no "
                            + "happens-before edge (#2191)",
                    IssueSeverity.CRITICAL),

            new RecordingSubject("agent_mappedBuffer_unmapsAfterJoiningTheReader", JDK,
                    "java.nio.MappedByteBuffer",
                    DetectorType.MAPPED_BYTE_BUFFER_LIFECYCLE_RACE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same segment, reader and wait, after Thread.join, which orders the "
                            + "unmap after the read"),

            new RecordingSubject("agent_asyncChannel_everyThreadWritesTheSocket", JDK,
                    "java.nio.channels.AsynchronousSocketChannel",
                    DetectorType.NIO_ASYNC_CHANNEL_CONCURRENCY, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "AsynchronousSocketChannel's javadoc: at most one write operation may be "
                            + "outstanding at any time, or WritePendingException is thrown. Every "
                            + "thread writing a frame with nothing ordering it after the others' "
                            + "overlaps when they meet; the woven writes find neither a "
                            + "happens-before edge nor a lock in common (#2190)",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_asyncChannel_writesUnderOneLock", JDK,
                    "java.nio.channels.AsynchronousSocketChannel",
                    DetectorType.NIO_ASYNC_CHANNEL_CONCURRENCY, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same awaited writes, each inside one ReentrantLock every thread shares, so the "
                            + "next write starts only after the previous one completed"),

            new RecordingSubject("agent_selector_everyThreadTicksTheLoop", JDK,
                    "java.nio.channels.Selector",
                    DetectorType.NIO_SELECTOR_CONCURRENCY, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "Selector's javadoc: its key sets are not safe for use by multiple concurrent "
                            + "threads. Every thread selecting and clearing the selected keys of one "
                            + "selector corrupts the set or throws ConcurrentModificationException; "
                            + "the woven selectNow and selectedKeys find no lock in common (#2189)",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_selector_ticksUnderOneMonitor", JDK,
                    "java.nio.channels.Selector",
                    DetectorType.NIO_SELECTOR_CONCURRENCY, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same select-and-clear ticks, each inside one monitor every thread shares, "
                            + "so no key-set use meets a selection without the lock in common"),

            new RecordingSubject("agent_fileLock_ownChannelPerThread", JDK,
                    "java.nio.channels.FileChannel",
                    DetectorType.NIO_FILE_LOCK_CONCURRENCY, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a FileLock is held for the whole JVM, so two threads locking one file through "
                            + "channels of their own throw OverlappingFileLockException whenever "
                            + "their holds meet; FileChannel's javadoc says file locks are not for "
                            + "coordinating threads. The woven lock reads the channel's file and "
                            + "finds no JVM lock in common (#2188)",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_fileLock_underOneJvmLock", JDK,
                    "java.nio.channels.FileChannel",
                    DetectorType.NIO_FILE_LOCK_CONCURRENCY, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same file locks, each taken inside a ReentrantLock every thread shares, "
                            + "which is how an embedded store pairs file locks with an in-JVM lock "
                            + "table; no two holds can meet"),

            new RecordingSubject("agent_jctoolsHandOff_offererWritesAfterTheOffer", NETTY,
                    "io.netty.util.internal.shaded.org.jctools.queues.MpscArrayQueue",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the real JCTools MpscArrayQueue, netty's shaded copy, handing an object from "
                            + "its offerer to whoever polls it. The offerer writes to it again "
                            + "after the offer, in the generation the taker now owns, so two "
                            + "threads write one field with nothing in common. The woven "
                            + "MessagePassingQueue.offer and poll are what name the two owners "
                            + "(#664, #692)",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_jctoolsHandOff_offererLetsGo", NETTY,
                    "io.netty.util.internal.shaded.org.jctools.queues.MpscArrayQueue",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same offer and the same poll, and the offerer does not touch the object "
                            + "again. Two threads still write the one field, the offerer before "
                            + "the offer and the taker after the poll, which is a hand-off"),

            new RecordingSubject("agent_referenceCount_freedOneReleaseEarly", JDK,
                    "java.util.concurrent.atomic.AtomicInteger",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a buffer retained by five workers and written by all six, reset by the one whose "
                            + "release leaves one reference: the last holder may still be writing "
                            + "its part, and nothing orders the two (#2266)",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_referenceCount_freedByTheLastRelease", JDK,
                    "java.util.concurrent.atomic.AtomicInteger",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same buffer reset by the release that leaves none, which comes after every "
                            + "other holder's in any schedule (#2266)"),

            new RecordingSubject("agent_wait_behindAnIf", JDK,
                    "java.lang.Object",
                    DetectorType.MISSED_SIGNAL, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "every thread signals and then waits behind an if. The first notifyAll of a "
                            + "round finds nobody waiting and the last wait of the round receives "
                            + "none, so it needed a signal that was already gone. Both calls are "
                            + "seen by the woven hooks under the monitor they hold (#694)",
                    IssueSeverity.CRITICAL),

            new RecordingSubject("agent_wait_insideAPredicateLoop", JDK,
                    "java.lang.Object",
                    DetectorType.MISSED_SIGNAL, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same notifyAll and the same timed wait, inside while (!handedOff). The "
                            + "wait runs out after a lost notify exactly as its twin's does; the "
                            + "backward jump around it is what the weaver marks, and a loop "
                            + "re-tests the state a lost notify announced"),

            new RecordingSubject("agent_wait_gateCheckedOnce", JDK,
                    "java.lang.Object",
                    DetectorType.SPURIOUS_WAKEUP_HAZARD, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the body waits for its gate behind an if, so when the wait returns it "
                            + "proceeds without re-testing the flag; Object.wait's javadoc says a "
                            + "wait may return spuriously and belongs in a loop. Nothing is "
                            + "recorded: the woven wait returns and no back-edge follows (#1255)",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_wait_gateRecheckedInALoop", JDK,
                    "java.lang.Object",
                    DetectorType.SPURIOUS_WAKEUP_HAZARD, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same gate and timed wait inside while (!gate.open), bounded at two "
                            + "polls: every wakeup reaches the backward jump the weaver marks"),

            new RecordingSubject("agent_condition_awaitedOnce", JDK,
                    "java.util.concurrent.locks.Condition",
                    DetectorType.CONDITION_VARIABLES, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "every thread signals a Condition and then awaits it behind an if. The first "
                            + "signalAll of a round finds nobody waiting and the last await of the "
                            + "round receives none, so it needed a signal that was already gone. "
                            + "Both calls are seen by the woven hooks under the lock (#1255)",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_condition_awaitedInALoop", JDK,
                    "java.util.concurrent.locks.Condition",
                    DetectorType.CONDITION_VARIABLES, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same signalAll and the same timed await, inside while (!handedOff). The "
                            + "await runs out after a lost signal exactly as its twin's does; the "
                            + "backward jump around it is what the weaver marks"),

            new RecordingSubject("agent_abaStack_nodePushedBackAfterTheRead", JDK,
                    "java.util.concurrent.atomic.AtomicReference",
                    DetectorType.ABA_PROBLEM, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "five workers read a stack head and its next, a sixth pops two nodes and "
                            + "pushes the first back over the third, and the first of the five to "
                            + "swap the head for the next it read succeeds and puts a popped node "
                            + "back on the stack. Nothing is recorded: the woven get, "
                            + "compareAndSet and set run through the detector, which records each "
                            + "inside its operation (#817) and reads the node's next at the read "
                            + "and at the swap (#1325)",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_abaStack_nodePushedBackBeforeTheRead", JDK,
                    "java.util.concurrent.atomic.AtomicReference",
                    DetectorType.ABA_PROBLEM, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same pops, push back, reads and swaps, with the pops and push back "
                            + "before the reads, so every premise is read after the toggle. "
                            + "Recorded by hand that history reads as its twin (#810); woven, the "
                            + "records are in the order the operations ran"),

            new RecordingSubject("agent_abaStack_freshNodePushedAndPoppedAfterTheRead", JDK,
                    "java.util.concurrent.atomic.AtomicReference",
                    DetectorType.ABA_PROBLEM, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the firing row's reads and swaps, with the head taken away and brought back "
                            + "between them by a push of a new node and a pop of it. That is the "
                            + "stack of Java Concurrency in Practice listing 15.6, which never "
                            + "pushes a node twice: the head is the node the swap read and its "
                            + "next is what the swap read, so the swap is right (#1325)"),

            new RecordingSubject("agent_abaStack_twoPoppedAfterTheSecondNodeMoved", JDK,
                    "java.util.concurrent.atomic.AtomicReference",
                    DetectorType.ABA_PROBLEM, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "five workers read a stack head and head.next.next, a sixth pops three nodes "
                            + "and pushes the second and then the first back over the fourth, and "
                            + "the first of the five to install the node it read puts the popped "
                            + "third back. The head's own next never differs; the woven get "
                            + "remembers what the head led to two references deep (#1326)",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_abaStack_onePoppedAfterTheSecondNodeMoved", JDK,
                    "java.util.concurrent.atomic.AtomicReference",
                    DetectorType.ABA_PROBLEM, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same pops, push backs and reads, with the swap installing head.next, "
                            + "which is what it read, so the swap is right whatever changed behind "
                            + "that node (#1326)"),

            new RecordingSubject("agent_synchronized_onALockOneOwnerReassigns", JDK,
                    "java.lang.Object",
                    DetectorType.SYNCHRONIZED_NON_FINAL, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "every worker enters synchronized (lock) on one shared holder, and one worker "
                            + "a round replaces the holder's lock, so threads either side of the "
                            + "swap hold different monitors and exclude nobody. Nothing is "
                            + "recorded: the woven monitor entry names the holder it read the "
                            + "field from (#793)",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_synchronized_onALockPerOwner", JDK,
                    "java.lang.Object",
                    DetectorType.SYNCHRONIZED_NON_FINAL, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same holder class, swap and synchronized (lock), with a holder per "
                            + "worker whose swap lands before its first entry. The field is not "
                            + "final, so recorded without its owner this is undecidable (#793); "
                            + "the owner the weaver passes shows one monitor per holder"),

            new RecordingSubject("agent_concurrentMap_containsKeyThenPutRacing", JDK,
                    "java.util.concurrent.ConcurrentHashMap",
                    DetectorType.CONCURRENT_MAP_CHECK_THEN_ACT, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "six workers check a round's key with containsKey, all find it absent, and "
                            + "each puts an object of its own, so five of the six objects are "
                            + "dropped. Each call is atomic and the pair is not. Nothing is "
                            + "recorded: the woven containsKey and put are paired by the hooks "
                            + "per thread, map and key",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_concurrentMap_containsKeyThenPutUnderItsMonitor", JDK,
                    "java.util.concurrent.ConcurrentHashMap",
                    DetectorType.CONCURRENT_MAP_CHECK_THEN_ACT, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same containsKey and put on the round's key, under the map's own "
                            + "monitor, so the first worker's put is what every later check "
                            + "sees and no value is dropped"),

            new RecordingSubject("agent_cacheMap_putBackOverAnInvalidation", JDK,
                    "java.util.concurrent.ConcurrentHashMap",
                    DetectorType.CONCURRENT_MAP_CHECK_THEN_ACT, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "one worker misses the round's key, the others remove it, finding nothing, or "
                            + "clear the map, and the first then puts what it loaded before that, "
                            + "so the invalidation is lost. Nothing is recorded: the hooks order "
                            + "the miss, the removal and the put (#1945)",
                    IssueSeverity.MEDIUM),

            new RecordingSubject("agent_cacheMap_loadedAgainAfterAnInvalidation", JDK,
                    "java.util.concurrent.ConcurrentHashMap",
                    DetectorType.CONCURRENT_MAP_CHECK_THEN_ACT, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same calls, and the loader reads the key again after the removals, so the "
                            + "value it puts was loaded after them (#1945)"),

            new RecordingSubject("agent_sessionMap_walkedThenCleared", JDK,
                    "java.util.concurrent.ConcurrentHashMap",
                    DetectorType.CONCURRENT_MAP_CHECK_THEN_ACT, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "one worker closes every session in the map and then clears it, and the others "
                            + "open one each between the two, which the clear throws away unclosed. "
                            + "Nothing is recorded: the hooks order the view, the puts and the clear "
                            + "(#2013)",
                    IssueSeverity.MEDIUM),

            new RecordingSubject("agent_sessionMap_walkedAndClearedUnderTheLock", JDK,
                    "java.util.concurrent.ConcurrentHashMap",
                    DetectorType.CONCURRENT_MAP_CHECK_THEN_ACT, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same sessions, walked and cleared under a lock that opening one takes too, so "
                            + "every session the clear removes was closed first (#2013)"),

            new RecordingSubject("agent_executor_createdAndLeftRunning", JDK,
                    "java.util.concurrent.Executors",
                    DetectorType.EXECUTOR_SHUTDOWN, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "one worker a round creates a pool through Executors, hands it a task and "
                            + "leaves it running past the end of the run. Nothing is recorded: the "
                            + "woven factory declares the pool as the run's own, which is what "
                            + "separates it from a pool the code was handed (#387)",
                    IssueSeverity.MEDIUM),

            new RecordingSubject("agent_executor_createdAndShutDown", JDK,
                    "java.util.concurrent.Executors",
                    DetectorType.EXECUTOR_SHUTDOWN, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same pool, task and get, closed with shutdown and awaitTermination "
                            + "before the body ends, so the pool the run owned is terminated "
                            + "when it is judged"),

            new RecordingSubject("agent_future_failingSubmitDiscarded", JDK,
                    "java.util.concurrent.ExecutorService",
                    DetectorType.FUTURE_IGNORED, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "every worker submits a task that throws and drops the future, so the "
                            + "exception is held by an object nothing can reach. Nothing is "
                            + "recorded: the weaver turns the POP after submit into the discard "
                            + "hook, and the detector reads the failure from the future",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_future_failingSubmitInspected", JDK,
                    "java.util.concurrent.ExecutorService",
                    DetectorType.FUTURE_IGNORED, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same failing submit with the future kept and its exception read "
                            + "through get, so the failure reached the caller"),

            new RecordingSubject("agent_future_failingScheduleDiscarded", JDK,
                    "java.util.concurrent.ScheduledExecutorService",
                    DetectorType.FUTURE_IGNORED, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "every worker schedules a one-shot task that throws and drops the future: the "
                            + "weaver turns the POP after schedule into the discard hook, as for "
                            + "submit (#1281)",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_future_failingScheduleInspected", JDK,
                    "java.util.concurrent.ScheduledExecutorService",
                    DetectorType.FUTURE_IGNORED, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same failing scheduled task with the future kept and its exception read "
                            + "through get"),

            new RecordingSubject("agent_future_periodicTaskThrows", JDK,
                    "java.util.concurrent.ScheduledExecutorService",
                    DetectorType.FUTURE_IGNORED, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "every worker schedules a heartbeat at a fixed rate that throws on its first "
                            + "run, so the executor cancels every later run and the exception sits "
                            + "in a ScheduledFuture nothing reads. Nothing is recorded: the woven "
                            + "scheduleAtFixedRate hands the future to the detector (#1254)",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_future_periodicTaskCatches", JDK,
                    "java.util.concurrent.ScheduledExecutorService",
                    DetectorType.FUTURE_IGNORED, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same heartbeat catching its own exception, so the schedule keeps running "
                            + "until the body cancels it; its future is dropped, as every periodic "
                            + "task's is"),

            new RecordingSubject("agent_completableFuture_failingRunAsyncDiscarded", JDK,
                    "java.util.concurrent.CompletableFuture",
                    DetectorType.COMPLETABLE_FUTURE_EXCEPTIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "every worker starts a runAsync whose task throws and drops the future, so no "
                            + "handler, join or get can ever see the failure. Nothing is recorded: "
                            + "the POP after the woven runAsync hands the future to the detector, "
                            + "which reads the failure from it",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_completableFuture_failingRunAsyncJoined", JDK,
                    "java.util.concurrent.CompletableFuture",
                    DetectorType.COMPLETABLE_FUTURE_EXCEPTIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same failing runAsync with the future kept and its failure read through "
                            + "get, so it reached the caller"),

            // --- Common mistakes whose detector only had a recorded pair: nothing showed the
            //     woven path tell the mistake from its fix.

            new RecordingSubject("agent_threadLocal_leftSetOnAPoolThread", JDK,
                    "java.lang.ThreadLocal",
                    DetectorType.THREAD_LOCAL_LEAKS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "pooled tasks set a per-request value and never remove it, so a later task on "
                            + "that thread reads the earlier request's. The ThreadLocal javadoc "
                            + "ties a value to its thread's life, and a pool thread outlives the "
                            + "request",
                    IssueSeverity.MEDIUM),

            new RecordingSubject("agent_threadLocal_removedInAFinally", JDK,
                    "java.lang.ThreadLocal",
                    DetectorType.THREAD_LOCAL_LEAKS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same read and set with remove in a finally block, so each task starts "
                            + "clean. The pair separates on that one call"),

            new RecordingSubject("agent_threadPool_rejectionCaughtAndDropped", JDK,
                    "java.util.concurrent.ThreadPoolExecutor",
                    DetectorType.THREAD_POOL, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a third task submitted while one runs and one fills a queue of one. The "
                            + "default handler throws, the caller catches and drops it, and the "
                            + "task is lost with nothing else to show for it (#1055)",
                    IssueSeverity.MEDIUM),

            new RecordingSubject("agent_threadPool_queueHasRoom", JDK,
                    "java.util.concurrent.ThreadPoolExecutor",
                    DetectorType.THREAD_POOL, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same three submits with a queue of two, so nothing is refused"),

            new RecordingSubject("agent_completableFuture_failurePathLeavesItPending", JDK,
                    "java.util.concurrent.CompletableFuture",
                    DetectorType.COMPLETABLE_FUTURE_COMPLETION_LEAKS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a future built by hand is completed on success and forgotten on failure, so "
                            + "whoever joins it on that path waits forever (#1054)",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_completableFuture_failurePathCompletesIt", JDK,
                    "java.util.concurrent.CompletableFuture",
                    DetectorType.COMPLETABLE_FUTURE_COMPLETION_LEAKS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same future with completeExceptionally on the failure path, so every "
                            + "path completes it"),

            new RecordingSubject("agent_executor_taskWaitsOnItsOwnPool", JDK,
                    "java.util.concurrent.Executors",
                    DetectorType.EXECUTOR_DEADLOCK, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a task submits to its own single-thread pool and waits for the result. The "
                            + "nested task can only run on the thread that is waiting for it (#1160)",
                    IssueSeverity.CRITICAL),

            new RecordingSubject("agent_executor_taskWaitsOnAnotherPool", JDK,
                    "java.util.concurrent.Executors",
                    DetectorType.EXECUTOR_DEADLOCK, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same wait on a second pool, so the nested task has a thread of its own"),

            new RecordingSubject("agent_atomicInteger_everyThreadGetsThenSets", JDK,
                    "java.util.concurrent.atomic.AtomicInteger",
                    DetectorType.ATOMIC_NON_ATOMIC_UPDATE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "set(get() + 1) from every thread: each call is atomic and the pair is not, so "
                            + "two threads reading one value lose an increment (#1157)",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_atomicInteger_oneWriterGetsThenSets", JDK,
                    "java.util.concurrent.atomic.AtomicInteger",
                    DetectorType.ATOMIC_NON_ATOMIC_UPDATE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same get and set from one writer a round while the others read. With one "
                            + "writer there is no update to lose"),

            new RecordingSubject("agent_atomicInteger_lockFreeReadThenLockedGetAndSet", JDK,
                    "java.util.concurrent.atomic.AtomicInteger",
                    DetectorType.ATOMIC_NON_ATOMIC_UPDATE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "every thread reads lock-free and then gets and sets under one lock. The first "
                            + "draft of this feed judged the whole instance and drew VERDICT/HIGH "
                            + "on Spring and Jackson, which keep their counts this way"),

            new RecordingSubject("agent_atomicReference_everyThreadBuildsFromAGet", JDK,
                    "java.util.concurrent.atomic.AtomicReference",
                    DetectorType.ATOMIC_NON_ATOMIC_UPDATE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "every thread builds a new list from get and stores it with set, so one thread's "
                            + "element can overwrite another's (#1174)",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_atomicReference_oneWriterBuildsFromAGet", JDK,
                    "java.util.concurrent.atomic.AtomicReference",
                    DetectorType.ATOMIC_NON_ATOMIC_UPDATE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same get and set from one writer a round while the others read"),

            new RecordingSubject("agent_atomicLong_everyThreadGetsThenSets", JDK,
                    "java.util.concurrent.atomic.AtomicLong",
                    DetectorType.ATOMIC_NON_ATOMIC_UPDATE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same two calls from every thread on an AtomicLong (#1157)",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_atomicLong_oneWriterGetsThenSets", JDK,
                    "java.util.concurrent.atomic.AtomicLong",
                    DetectorType.ATOMIC_NON_ATOMIC_UPDATE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same get and set from one writer a round on an AtomicLong"),

            new RecordingSubject("agent_completableFuture_callbackJoinsAPendingFuture", JDK,
                    "java.util.concurrent.CompletableFuture",
                    DetectorType.COMPLETABLE_FUTURE_BLOCKING_CALLBACK, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a thenApply callback joins a second future that is completed only after the "
                            + "callback has started, so the thread running the callback parks "
                            + "inside it. Nothing is recorded: the woven stage marks the callback "
                            + "and the woven join finds its future not done",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_completableFuture_callbackJoinsADoneFuture", JDK,
                    "java.util.concurrent.CompletableFuture",
                    DetectorType.COMPLETABLE_FUTURE_BLOCKING_CALLBACK, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same callback and join, with the second future completed before the "
                            + "first, so the join returns at once: the allOf-then-join idiom"),

            new RecordingSubject("agent_completableFuture_sleepsOnTheCommonPool", JDK,
                    "java.util.concurrent.CompletableFuture",
                    DetectorType.CF_COMMON_POOL_BLOCKING, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "every worker hands the common ForkJoinPool a supplier that sleeps, which "
                            + "parks a worker of the pool every parallel stream in the JVM "
                            + "shares. Nothing is recorded: the woven supplyAsync marks the task "
                            + "and the woven sleep inside it is seen there",
                    IssueSeverity.MEDIUM),

            new RecordingSubject("agent_completableFuture_sleepsOnADedicatedPool", JDK,
                    "java.util.concurrent.CompletableFuture",
                    DetectorType.CF_COMMON_POOL_BLOCKING, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same sleeping supplier handed a pool of its own, which is the fix"),

            new RecordingSubject("agent_interrupt_swallowedByAHandler", JDK,
                    "java.lang.InterruptedException",
                    DetectorType.INTERRUPT_SWALLOWING, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "every worker calls a method whose catch of InterruptedException neither "
                            + "rethrows nor restores the flag, so an interrupt arriving there "
                            + "would be lost. No interrupt arrives: the weaver judged the handler "
                            + "from its bytecode and the method's entry names it",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_interrupt_restoredByAHandler", JDK,
                    "java.lang.InterruptedException",
                    DetectorType.INTERRUPT_SWALLOWING, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same poll, through a handler that calls "
                            + "Thread.currentThread().interrupt()"),

            new RecordingSubject("agent_interrupt_mishandledByAHandler", JDK,
                    "java.lang.Thread",
                    DetectorType.INTERRUPT_MISHANDLING, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the swallowing shape again, for the interrupt detector the default preset "
                            + "runs: a handler that clears a queue and goes on",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_interrupt_rethrownByAHandler", JDK,
                    "java.lang.Thread",
                    DetectorType.INTERRUPT_MISHANDLING, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same poll, through a handler that restores the flag and rethrows"),

            new RecordingSubject("agent_synchronizedList_iteratedWithoutItsLock", JDK,
                    "java.util.Collections",
                    DetectorType.SYNCHRONIZED_COLLECTION_ITERATION, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "every worker walks a Collections.synchronizedList in a for-each loop with "
                            + "no lock held, which its javadoc forbids: each call is synchronized "
                            + "and the walk between them is not. Nothing is recorded: the woven "
                            + "iterator() asks Thread.holdsLock of the list",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_synchronizedList_iteratedUnderItsLock", JDK,
                    "java.util.Collections",
                    DetectorType.SYNCHRONIZED_COLLECTION_ITERATION, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same walk inside synchronized (list), as the javadoc requires"),

            new RecordingSubject("agent_systemProperty_setByEveryWorker", JDK,
                    "java.lang.System",
                    DetectorType.SYSTEM_PROPERTY_MUTATION, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "every worker writes one system property with no lock held, so what any "
                            + "thread in the JVM reads for it depends on the schedule. Nothing is "
                            + "recorded: the woven System.setProperty records the write with the "
                            + "locks the thread holds",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_systemProperty_setUnderTheTablesLock", JDK,
                    "java.lang.System",
                    DetectorType.SYSTEM_PROPERTY_MUTATION, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same writes under synchronized (System.getProperties()), so the workers "
                            + "take turns"),

            new RecordingSubject("agent_process_waitedForBeforeDraining", JDK,
                    "java.lang.Process",
                    DetectorType.PROCESS_STREAM_STARVATION, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "every worker waits for a child process whose merged output is a pipe nobody "
                            + "has taken, and reads it only after the wait. A child that writes a "
                            + "pipe's worth blocks and the wait never returns; java -version is quiet "
                            + "enough that it does. Nothing is recorded: the woven waitFor asks the "
                            + "Process which outputs are pipes",
                    IssueSeverity.MEDIUM),

            new RecordingSubject("agent_process_drainedWhileWaiting", JDK,
                    "java.lang.Process",
                    DetectorType.PROCESS_STREAM_STARVATION, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same child, with a thread draining its output started before the wait, "
                            + "as the Process javadoc asks"),

            new RecordingSubject("agent_nettyThread_sleepsOnAnEventLoopThread", NETTY,
                    "io.netty.util.concurrent.FastThreadLocalThread",
                    DetectorType.BLOCKING_ON_NON_BLOCKING_THREAD, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "each worker starts a Netty FastThreadLocalThread, the class Netty's event loops "
                            + "run on, which does not permit blocking calls, and sleeps on it. The "
                            + "woven start in the body attributes the thread to the run, which is the "
                            + "includes= rule the detector documents (#991)",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_nettyThread_sleepsOnAnOrdinaryThread", NETTY,
                    "io.netty.util.concurrent.FastThreadLocalThread",
                    DetectorType.BLOCKING_ON_NON_BLOCKING_THREAD, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same start and the same sleep on a FastThreadLocalThread built to permit "
                            + "blocking calls, as Netty's blocking executors are: blocking is that "
                            + "thread's job"),

            new RecordingSubject("agent_nettyThread_runBlockingOnAnEventLoopThread", NETTY,
                    "io.netty.util.concurrent.FastThreadLocalThread",
                    DetectorType.BLOCKING_ON_NON_BLOCKING_THREAD, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "each worker starts a Netty FastThreadLocalThread that does not permit blocking "
                            + "calls and enters kotlinx's runBlocking on it, the Ktor-on-Netty "
                            + "handler that parks its event loop until a coroutine finishes. The "
                            + "call site is compiled against kotlinx 1.11's real BuildersKt and woven "
                            + "by name (#1007)",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_nettyThread_runBlockingOnAnOrdinaryThread", NETTY,
                    "io.netty.util.concurrent.FastThreadLocalThread",
                    DetectorType.BLOCKING_ON_NON_BLOCKING_THREAD, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same start and the same runBlocking on a FastThreadLocalThread built to "
                            + "permit blocking calls: bridging blocking code to suspending code is "
                            + "what runBlocking is for"),

            new RecordingSubject("agent_kotlinMutex_lockedAgainByItsHolder", KOTLINX,
                    "kotlinx.coroutines.sync.Mutex",
                    DetectorType.KOTLIN_MUTEX_REENTRANCY, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "each worker's coroutine locks a fresh kotlinx Mutex and locks it again before "
                            + "unlocking. Mutex is not reentrant, so the second lock suspends on "
                            + "its own holder and would never return; the body then lets the outer "
                            + "hold go so the round ends. The call sites are compiled against "
                            + "kotlinx 1.11's real Mutex and woven by name (#1007)",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_kotlinMutex_unlockedBetweenLocks", KOTLINX,
                    "kotlinx.coroutines.sync.Mutex",
                    DetectorType.KOTLIN_MUTEX_REENTRANCY, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same coroutine, the same fresh mutex and the same two locks, with an "
                            + "unlock between them: the second lock finds the mutex free"),

            new RecordingSubject("agent_coroutineLaunch_globalScopeOutlivesTheTest", KOTLINX,
                    "kotlinx.coroutines.BuildersKt",
                    DetectorType.UNSTRUCTURED_COROUTINE_LEAK, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "each worker launches on GlobalScope a coroutine that waits until it is cancelled, "
                            + "and nothing in the test awaits or cancels it, so it is still active after "
                            + "the test's teardown. Nothing is recorded: the woven launch hands its Job "
                            + "to the detector (#2193)",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_coroutineLaunch_childOfRunBlocking", KOTLINX,
                    "kotlinx.coroutines.BuildersKt",
                    DetectorType.UNSTRUCTURED_COROUTINE_LEAK, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same woven launch, as a child of runBlocking, which returns only once its "
                            + "children have finished: structured concurrency leaves nothing behind"),

            new RecordingSubject("agent_flowEmit_twoLaunchesIntoOneCollector", KOTLINX,
                    "kotlinx.coroutines.flow.FlowCollector",
                    DetectorType.KOTLIN_FLOW_AND_CHANNEL_CONCURRENCY, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "two launches inside runBlocking emit into one hand-written collector whose emit "
                            + "suspends, so the second enters emit while the first is still inside it. "
                            + "Nothing is recorded: the woven emit stays open until the woven coroutine "
                            + "step resumes it (#2194)",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_flowEmit_oneCollectorPerLaunch", KOTLINX,
                    "kotlinx.coroutines.flow.FlowCollector",
                    DetectorType.KOTLIN_FLOW_AND_CHANNEL_CONCURRENCY, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same two launches through the same woven emit, each into a collector of its "
                            + "own: no collector has two emitters inside it"),

            new RecordingSubject("agent_jniCall_sleepOnTheVirtualWorker", JNA, "com.sun.jna.Native",
                    DetectorType.VIRTUAL_THREAD_NATIVE_CARRIER_HOLD, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "every virtual worker calls a native method JNA direct mapping bound to usleep (or "
                            + "kernel32's Sleep) for 20 ms, which never parks, so the worker keeps its carrier "
                            + "for the whole call in every round. Nothing is recorded: the woven call is an "
                            + "invokedynamic the library times (#2195)",
                    IssueSeverity.MEDIUM),

            new RecordingSubject("agent_jniCall_sleepOnAPlatformThread", JNA, "com.sun.jna.Native",
                    DetectorType.VIRTUAL_THREAD_NATIVE_CARRIER_HOLD, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same woven native call, run on a fixed pool of platform threads while the "
                            + "virtual worker waits for its result and parks: no carrier is held"),

            new RecordingSubject("agent_genericObjectPool_readAfterReturn", POOL2,
                    "org.apache.commons.pool2.impl.GenericObjectPool",
                    DetectorType.POOLED_OBJECT_USE_AFTER_RETURN, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "each worker borrows a connection, returns it and then reads its field, which is "
                            + "idle again or already another worker's lease. Nothing is recorded: the "
                            + "woven borrowObject, returnObject and field read are the feed (#2183)",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_genericObjectPool_readBeforeReturn", POOL2,
                    "org.apache.commons.pool2.impl.GenericObjectPool",
                    DetectorType.POOLED_OBJECT_USE_AFTER_RETURN, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same borrow, write and return with the read before the return; the factory "
                            + "still writes the connection in passivateObject on the returning thread, "
                            + "inside returnObject, which is the pool's write. The pair separates on "
                            + "which side of the return the read sits"),

            new RecordingSubject("agent_monitor_onALockAlsoLocked", JDK,
                    "java.util.concurrent.locks.ReentrantLock",
                    DetectorType.INTRINSIC_MONITOR_ON_SYNCHRONIZER, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "every worker counts once under synchronized (lock) and once under lock.lock() on one "
                            + "shared ReentrantLock. Nothing is recorded: the woven monitor entry and "
                            + "lock call name the same object (#2231)",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_monitor_onAnObjectBesideTheLock", JDK,
                    "java.util.concurrent.locks.ReentrantLock",
                    DetectorType.INTRINSIC_MONITOR_ON_SYNCHRONIZER, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same two regions, the monitor a plain Object guarding its own counter. The pair "
                            + "separates on what the monitor belongs to"),

            new RecordingSubject("agent_submit_aFullPoolDiscards", JDK,
                    "java.util.concurrent.ThreadPoolExecutor",
                    DetectorType.DISCARDED_TASK_FUTURE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "each worker fills a pool of one thread and one queue slot, submits a third task and "
                            + "waits for its future, which DiscardPolicy left incomplete for good. Nothing is "
                            + "recorded: the woven submit and get are the feed (#2232)",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_submit_aPoolWithRoomQueues", JDK,
                    "java.util.concurrent.ThreadPoolExecutor",
                    DetectorType.DISCARDED_TASK_FUTURE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same policy, submissions and timed-out wait, with a second queue slot: the third "
                            + "task runs once the first is done. The pair separates on the drop alone"),

            new RecordingSubject("agent_serviceLoader_sharedByEveryThread", JDK,
                    "java.util.ServiceLoader",
                    DetectorType.SHARED_SERVICE_LOADER, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "every thread asks one ServiceLoader for its first provider. Nothing is recorded: the "
                            + "woven findFirst is the feed (#2235)",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_serviceLoader_onePerThread", JDK,
                    "java.util.ServiceLoader",
                    DetectorType.SHARED_SERVICE_LOADER, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same call on a loader each body makes"),

            new RecordingSubject("agent_pool_unboundedQueueKeepsItAtCoreSize", JDK,
                    "java.util.concurrent.ThreadPoolExecutor",
                    DetectorType.UNREACHABLE_MAX_POOL_SIZE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "each worker gives a pool of 1 to 4 threads three tasks that hold their threads, and "
                            + "the pool's unbounded queue keeps it at one. Nothing is recorded: the woven "
                            + "execute is the feed (#2234)",
                    IssueSeverity.MEDIUM),

            new RecordingSubject("agent_pool_boundedQueueLetsItGrow", JDK,
                    "java.util.concurrent.ThreadPoolExecutor",
                    DetectorType.UNREACHABLE_MAX_POOL_SIZE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same pool and tasks on a queue with room for one task"),

            new RecordingSubject("agent_cleaner_actionSleepsOnItsThread", JDK,
                    "java.lang.ref.Cleaner",
                    DetectorType.BLOCKING_CLEANER_ACTION, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "an action that sleeps, run by the Cleaner after its object was collected. Nothing "
                            + "is recorded: the woven register and sleep are the feed (#2233)",
                    IssueSeverity.MEDIUM),

            new RecordingSubject("agent_cleaner_actionSleepsOnTheCaller", JDK,
                    "java.lang.ref.Cleaner",
                    DetectorType.BLOCKING_CLEANER_ACTION, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same action, run by the caller through clean()"),

            new RecordingSubject("agent_files_bothThreadsWriteTheMissingFile", JDK,
                    "java.nio.file.Files",
                    DetectorType.FILE_CHECK_THEN_ACT, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "two threads find no file, wait for each other, and both write it in place. Nothing "
                            + "is recorded: the woven Files.exists and Files.write are the feed (#2034)",
                    IssueSeverity.MEDIUM),

            new RecordingSubject("agent_files_oneLockOverCheckAndWrite", JDK,
                    "java.nio.file.Files",
                    DetectorType.FILE_CHECK_THEN_ACT, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same check and write under one lock: the second thread finds the file"),

            new RecordingSubject("agent_concurrentHashMap_functionSleeps", JDK,
                    "java.util.concurrent.ConcurrentHashMap",
                    DetectorType.CONCURRENT_MAP_BLOCKING_COMPUTE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the function of computeIfAbsent sleeps, on a map every thread computes on. Nothing "
                            + "is recorded: the woven computeIfAbsent and sleep are the feed (#2325)",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_concurrentHashMap_sleepsBeforeTheCall", JDK,
                    "java.util.concurrent.ConcurrentHashMap",
                    DetectorType.CONCURRENT_MAP_BLOCKING_COMPUTE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same sleep before the call, which then only stores the value"),

            new RecordingSubject("agent_completableFuture_completedUnderTheLock", JDK,
                    "java.util.concurrent.CompletableFuture",
                    DetectorType.COMPLETABLE_FUTURE_COMPLETE_UNDER_LOCK, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "complete inside a synchronized block, and the thenAccept it runs takes another lock. "
                            + "Nothing is recorded: the woven calls are the feed (#2327)",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_completableFuture_completedAfterTheLock", JDK,
                    "java.util.concurrent.CompletableFuture",
                    DetectorType.COMPLETABLE_FUTURE_COMPLETE_UNDER_LOCK, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same complete and the same thenAccept, after the block"),

            new RecordingSubject("agent_unmodifiableList_readWhileItsListChanges", JDK,
                    "java.util.Collections$UnmodifiableRandomAccessList",
                    DetectorType.UNMODIFIABLE_VIEW_BACKING_MUTATION, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a get through Collections.unmodifiableList and a set on the ArrayList behind it, with "
                            + "no lock. Nothing is recorded: the woven calls are the feed (#2323)",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_unmodifiableList_readUnderTheListsLock", JDK,
                    "java.util.Collections$UnmodifiableRandomAccessList",
                    DetectorType.UNMODIFIABLE_VIEW_BACKING_MUTATION, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same get and the same set, both with the list's monitor held"),

            new RecordingSubject("agent_contextClassLoader_leftOnAPoolThread", JDK,
                    "java.lang.Thread",
                    DetectorType.THREAD_CONTEXT_CLASSLOADER_LEAK, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a task on a fixed pool sets the context class loader of its thread and ends. Nothing is "
                            + "recorded: the task and the call are woven (#2326)",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_contextClassLoader_putBackByTheTask", JDK,
                    "java.lang.Thread",
                    DetectorType.THREAD_CONTEXT_CLASSLOADER_LEAK, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same task, with the old class loader put back in a finally"),

            new RecordingSubject("agent_cleanerAction_holdsItsObject", JDK,
                    "java.lang.ref.Cleaner",
                    DetectorType.CLEANER_SELF_REFERENCE_LEAK, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "an object is registered with a Cleaner under a method reference to itself. Nothing is "
                            + "recorded: Cleaner.register is woven (#2324)",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_cleanerAction_holdsOnlyTheHandle", JDK,
                    "java.lang.ref.Cleaner",
                    DetectorType.CLEANER_SELF_REFERENCE_LEAK, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same object under an action that holds the handle and nothing else"),

            new RecordingSubject("agent_sslEngine_wrapsOnManyThreads", JDK,
                    "javax.net.ssl.SSLEngine",
                    DetectorType.SHARED_SSL_ENGINE, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "every thread wraps with one engine. Nothing is recorded: the call is woven (#2328)",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_sslEngine_wrapsUnderALock", JDK,
                    "javax.net.ssl.SSLEngine",
                    DetectorType.SHARED_SSL_ENGINE, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same calls, under one lock that covers the queue of records as well"),

            new RecordingSubject("agent_lockSupport_parkedWithALock", JDK,
                    "java.util.concurrent.locks.LockSupport",
                    DetectorType.LOCK_SUPPORT_MISUSE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a thread parks for a moment inside a ReentrantLock. Nothing is recorded: the lock and the "
                            + "park are woven (#2331)",
                    IssueSeverity.MEDIUM),

            new RecordingSubject("agent_lockSupport_parkedAfterReleasing", JDK,
                    "java.util.concurrent.locks.LockSupport",
                    DetectorType.LOCK_SUPPORT_MISUSE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same park, after the lock was released"),

            new RecordingSubject("agent_atomicReference_swapExpectsANewBox", JDK,
                    "java.util.concurrent.atomic.AtomicReference",
                    DetectorType.ATOMIC_REFERENCE_VALUE_IDENTITY_CAS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a swap expects the number 1000, boxed for the call. Nothing is recorded: the swap is woven (#2332)",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_atomicReference_swapExpectsWhatItRead", JDK,
                    "java.util.concurrent.atomic.AtomicReference",
                    DetectorType.ATOMIC_REFERENCE_VALUE_IDENTITY_CAS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "all threads store an equal number in turn, each expecting the object it read: some swaps lose to "
                            + "an equal value, and the loop is right"),

            new RecordingSubject("agent_classLoader_sharedAndNotRegistered", JDK,
                    "java.lang.ClassLoader",
                    DetectorType.NON_PARALLEL_CAPABLE_CLASSLOADER, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "every thread loads a class with one loader that never registered as parallel capable. Nothing is "
                            + "recorded: loadClass is woven (#2329)",
                    IssueSeverity.MEDIUM),

            new RecordingSubject("agent_classLoader_sharedAndRegistered", JDK,
                    "java.lang.ClassLoader",
                    DetectorType.NON_PARALLEL_CAPABLE_CLASSLOADER, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same with a loader that did"),

            new RecordingSubject("agent_shutdownHook_leftRegistered", JDK,
                    "java.lang.Runtime",
                    DetectorType.SHUTDOWN_HOOK_MISUSE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "each body registers a shutdown hook and leaves it there. Nothing is recorded: addShutdownHook is "
                            + "woven (#2330)",
                    IssueSeverity.MEDIUM),

            new RecordingSubject("agent_shutdownHook_removedAgain", JDK,
                    "java.lang.Runtime",
                    DetectorType.SHUTDOWN_HOOK_MISUSE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same, and each body removes its own"),

            new RecordingSubject("agent_zipFile_readAfterAnotherWorkerClosedIt", JDK, "java.util.zip.ZipFile",
                    DetectorType.CONCURRENT_CLOSE_RACE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "one worker closes the round's shared ZipFile and the others read it after the "
                            + "close returned, the use after close Axon's closed stream showed "
                            + "(async-findings #1893). Nothing is recorded: the woven getEntry and "
                            + "close() bracket themselves (#2180)",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_zipFile_everyReadEndsBeforeAnyClose", JDK, "java.util.zip.ZipFile",
                    DetectorType.CONCURRENT_CLOSE_RACE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same zip and the same claimed close, with every read ended at a barrier "
                            + "before it, and the other workers closing again after it: the JDK's "
                            + "close is idempotent, so six closes are one teardown and no read "
                            + "follows it. The pair separates on whether a read can start after a "
                            + "close"),

            new RecordingSubject("agent_channelSend_leftWaiting", KOTLINX,
                    "kotlinx.coroutines.channels.Channel",
                    DetectorType.KOTLIN_FLOW_AND_CHANNEL_CONCURRENCY, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a coroutine suspends in send on a rendezvous channel nobody receives from and "
                            + "nobody closes, and is still suspended when the run ends. Nothing is "
                            + "recorded: the woven send stays open until a step resumes it (#2194)",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_channelSend_channelCancelled", KOTLINX,
                    "kotlinx.coroutines.channels.Channel",
                    DetectorType.KOTLIN_FLOW_AND_CHANNEL_CONCURRENCY, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same sender through the same woven send, and the worker cancels the channel, "
                            + "which resumes the sender and marks the channel closed"),

            new RecordingSubject("agent_coroutineCancel_caughtAndReturned", KOTLINX,
                    "kotlinx.coroutines.Job",
                    DetectorType.COROUTINE_CANCELLATION_SWALLOWING, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "each worker's coroutine cancels its own Job, catches the CancellationException "
                            + "ensureActive() throws and returns normally: a cancelled coroutine that "
                            + "swallows its cancellation goes on to run work nobody wants. The "
                            + "handler is woven in the block, and kotlin stdlib's coroutine step "
                            + "settles it (#2192)",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_coroutineCancel_caughtAndRethrown", KOTLINX,
                    "kotlinx.coroutines.Job",
                    DetectorType.COROUTINE_CANCELLATION_SWALLOWING, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same cancelled coroutine and the same catch, which rethrows what it caught, "
                            + "so the cancellation leaves the step"),

            new RecordingSubject("agent_pipe_bothEndsOnOneThread", JDK,
                    "java.io.PipedInputStream",
                    DetectorType.PROCESS_STREAM_STARVATION, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "each worker writes into a pipe and reads it back itself. The PipedInputStream "
                            + "javadoc warns that using both ends from a single thread may deadlock "
                            + "it, once a write fills the buffer with no other thread to read (#994)",
                    IssueSeverity.MEDIUM),

            new RecordingSubject("agent_pipe_oneThreadPerEnd", JDK,
                    "java.io.PipedInputStream",
                    DetectorType.PROCESS_STREAM_STARVATION, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same pipe, with its writer on a thread of its own, the javadoc's own "
                            + "pattern"),

            new RecordingSubject("agent_thread_startedWithNoDaemonDecision", JDK,
                    "java.lang.Thread",
                    DetectorType.DAEMON_THREAD_HYGIENE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a worker thread is started with no daemon decision and left running. It is "
                            + "daemon here only because the runner's worker is, so its flag says "
                            + "nothing; the woven new Thread and start say nobody decided, and "
                            + "started from main the same code keeps the JVM from exiting (#736)",
                    IssueSeverity.MEDIUM),

            new RecordingSubject("agent_thread_markedDaemonBeforeStart", JDK,
                    "java.lang.Thread",
                    DetectorType.DAEMON_THREAD_HYGIENE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same worker, left running as long, given setDaemon(true) before it "
                            + "starts. The pair separates on the decision alone: both threads are "
                            + "daemon, and both are alive when the run is judged"),

            new RecordingSubject("agent_guavaService_startedAndLeftRunning", GUAVA,
                    "com.google.common.util.concurrent.AbstractExecutionThreadService",
                    DetectorType.DAEMON_THREAD_HYGIENE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a service is started and never stopped. Its default executor runs it on a "
                            + "thread from Executors.defaultThreadFactory, which is never daemon, "
                            + "and Guava's own Thread.start is the woven call, so a program that "
                            + "forgets stopAsync hangs at exit (#736)",
                    IssueSeverity.MEDIUM),

            new RecordingSubject("agent_guavaService_stoppedBeforeTheRunEnds", GUAVA,
                    "com.google.common.util.concurrent.AbstractExecutionThreadService",
                    DetectorType.DAEMON_THREAD_HYGIENE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same service on the same non-daemon thread, stopped and awaited before "
                            + "the run ends. Guava starts the thread the same way; what separates "
                            + "the pair is whether it is still alive when the run is judged"),

            new RecordingSubject("agent_guavaService_leavesItsThreadAlive", GUAVA,
                    "com.google.common.util.concurrent.AbstractExecutionThreadService",
                    DetectorType.THREAD_LEAKS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a service is started and never stopped. Guava's own Thread.start is the woven "
                            + "call that tells ThreadLeakDetector about the thread, and the thread "
                            + "is still alive when the run is analysed (#1056)",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_guavaService_stoppedSoItsThreadEnds", GUAVA,
                    "com.google.common.util.concurrent.AbstractExecutionThreadService",
                    DetectorType.THREAD_LEAKS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same service, started the same way and stopped and awaited before the run "
                            + "ends, so its thread has ended when the run is analysed"),

            new RecordingSubject("agent_sleepStamped_whileHoldingTheWriteStamp", JDK,
                    "java.util.concurrent.locks.StampedLock",
                    DetectorType.SLEEP_IN_LOCK, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a one-millisecond sleep with a write stamp held, so every reader and writer "
                            + "of the lock waits on a thread doing nothing. StampedLock records no "
                            + "owner; the finding rests on the thread's own lockset entry and the "
                            + "lock being write-locked, which is the shape #543 made reportable",
                    IssueSeverity.MEDIUM),

            new RecordingSubject("agent_sleepStamped_afterReleasingTheWriteStamp", JDK,
                    "java.util.concurrent.locks.StampedLock",
                    DetectorType.SLEEP_IN_LOCK, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same stamp and the same sleep, with the unlockWrite before the sleep. "
                            + "The lockset entry is gone and the lock is free, so a finding here "
                            + "would mean a released stamp still reads as held"),

            new RecordingSubject("agent_lockOrder_nestedBothWays", JDK,
                    "java.util.concurrent.locks.ReentrantLock",
                    DetectorType.LOCK_ORDER, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the body nests B inside A and then A inside B, which puts both edges in the "
                            + "pooled graph and closes a two-cycle. That is the deadlock, "
                            + "recorded without having to suffer one",
                    IssueSeverity.CRITICAL),

            new RecordingSubject("agent_lockOrder_nestedOneWay", JDK,
                    "java.util.concurrent.locks.ReentrantLock",
                    DetectorType.LOCK_ORDER, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same two locks, always A then B. A consistent global order is the "
                            + "textbook remedy and yields the single edge A to B, so a finding "
                            + "here would mean nesting itself reads as a defect"),

            new RecordingSubject("agent_monitorOrder_nestedBothWays", JDK,
                    "java.lang.Object",
                    DetectorType.LOCK_ORDER, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the ReentrantLock row's inversion written with nested synchronized blocks, "
                            + "the commoner way to write it. The woven MONITORENTER reaches the "
                            + "validator since #1243; before, this drew nothing",
                    IssueSeverity.CRITICAL),

            new RecordingSubject("agent_monitorOrder_nestedOneWay", JDK,
                    "java.lang.Object",
                    DetectorType.LOCK_ORDER, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same two monitors, always A then B: one edge and no cycle"),

            new RecordingSubject("agent_lock_acquiredAndNeverReleased", JDK,
                    "java.util.concurrent.locks.ReentrantLock",
                    DetectorType.LOCK_LEAKS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "lock() with no unlock() leaves acquireCount above releaseCount and the lock "
                            + "held at analysis. This is the bug an early return or a thrown "
                            + "exception writes for you when the unlock is not in a finally",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_lock_releasedInFinally", JDK,
                    "java.util.concurrent.locks.ReentrantLock",
                    DetectorType.LOCK_LEAKS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "lock-try-finally-unlock, which is what the ReentrantLock javadoc's own "
                            + "example shows. Balanced counts, and nothing held when the run ends"),

            new RecordingSubject("agent_tryLock_unlockedAfterFailing", JDK,
                    "java.util.concurrent.locks.StampedLock",
                    DetectorType.TRY_LOCK_MISUSE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the body unlocks after a tryLock that returned false, releasing a lock this "
                            + "call never took. StampedLock is not reentrant, so a write lock the "
                            + "thread already holds refuses its own tryLock every time - the "
                            + "failure is a property of the type, not of who else is running",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_tryLock_unlockedOnlyWhenAcquired", JDK,
                    "java.util.concurrent.locks.StampedLock",
                    DetectorType.TRY_LOCK_MISUSE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same lock, unlock and tryLock call sites, with the unlock inside the "
                            + "branch the tryLock guards. That is the whole rule, and the row "
                            + "matters because the detector keys on the thread's last outcome for "
                            + "the lock and could convict a later honest unlock instead"),

            new RecordingSubject("agent_readWriteLock_upgradedUnderRead", JDK,
                    "java.util.concurrent.locks.ReentrantReadWriteLock",
                    DetectorType.LOCK_UPGRADE_DEADLOCK, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a read-through cache tries for the write lock while still holding the read "
                            + "lock, and ReentrantReadWriteLock never grants the write lock to a "
                            + "reader, so the try fails every time and the cache is never filled. "
                            + "Nothing is recorded: the woven tryLock asks the lock for the "
                            + "caller's read hold (#1255)",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_readWriteLock_releasedBeforeWriting", JDK,
                    "java.util.concurrent.locks.ReentrantReadWriteLock",
                    DetectorType.LOCK_UPGRADE_DEADLOCK, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same cache releasing the read lock before trying for the write lock, "
                            + "the order of the ReentrantReadWriteLock javadoc's CachedData "
                            + "example; the body asserts the fill ran"),

            // --- Through library bytecode. The pairs above call the JDK type from the test, so
            //     the substituted call site is one this module wrote. These call a public method
            //     of Guava, Jackson or HikariCP, and the JDK call that feeds the detector is an
            //     instruction inside that library's own class file. The body is the same bug and
            //     the same fix; what changes is that nobody here compiled the call the agent had
            //     to find. LibraryReach counts what this reaches, and says why the rest cannot be.

            new RecordingSubject("agent_guavaHasher_oneHasherForEveryThread", GUAVA,
                    "com.google.common.hash.Hasher",
                    DetectorType.SHARED_MESSAGE_DIGEST, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "HashFunction.newHasher() is documented to return \"an initialized, stateful "
                            + "Hasher\", and the SHA-256 one keeps that state in a cloned "
                            + "MessageDigest. Every thread puts into the one hasher, so every "
                            + "thread's update lands on the same digest from inside Guava",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_guavaHasher_oneHasherPerHash", GUAVA,
                    "com.google.common.hash.Hasher",
                    DetectorType.SHARED_MESSAGE_DIGEST, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "a fresh hasher per hash, which clones a fresh digest. The same "
                            + "MessageDigestHasher.update call site is reached on every execution, "
                            + "so a finding here would mean the detector reports Guava's call "
                            + "site rather than a digest two threads touched"),

            new RecordingSubject("agent_guavaHmacHasher_oneHasherForEveryThread", GUAVA,
                    "com.google.common.hash.Hasher",
                    DetectorType.SHARED_STATEFUL_CRYPTO, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "Hashing.hmacSha256(key).newHasher() returns a stateful Hasher that keeps "
                            + "its state in one Mac. Every thread puts into the one hasher, so "
                            + "every thread's update lands on the same Mac from inside Guava "
                            + "(#1321)",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_guavaHmacHasher_oneHasherPerTag", GUAVA,
                    "com.google.common.hash.Hasher",
                    DetectorType.SHARED_STATEFUL_CRYPTO, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "a fresh hasher per tag, each with a Mac of its own. The same "
                            + "MacHasher.update call site is reached on every execution, so a "
                            + "finding here would mean the detector reports Guava's call site "
                            + "rather than a Mac two threads touched"),

            new RecordingSubject("agent_jacksonStdDateFormat_oneFormatForEveryThread", JACKSON,
                    "com.fasterxml.jackson.databind.util.StdDateFormat",
                    DetectorType.CALENDAR, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "StdDateFormat caches a cloned Calendar in a field on first use and reads "
                            + "every date field back out of it; its own javadoc says the blueprint "
                            + "Calendar \"Cannot be used as is, due to thread-safety issues\". One "
                            + "shared instance puts every thread on that one Calendar",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_jacksonStdDateFormat_oneFormatPerCall", JACKSON,
                    "com.fasterxml.jackson.databind.util.StdDateFormat",
                    DetectorType.CALENDAR, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "an instance per call caches its own Calendar, which no other thread can "
                            + "reach. Same _format method, same Calendar.get call sites"),

            new RecordingSubject("agent_jacksonSignature_oneBuilderForEveryThread", JACKSON,
                    "com.fasterxml.jackson.databind.JavaType",
                    DetectorType.STRING_BUILDER, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a resolved JavaType is shared freely - TypeFactory caches them - but the "
                            + "StringBuilder getGenericSignature appends into is the caller's, and "
                            + "every thread passes the same one. The appends are in "
                            + "TypeBase._classSignature, not in this module",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_jacksonSignature_oneBuilderPerCall", JACKSON,
                    "com.fasterxml.jackson.databind.JavaType",
                    DetectorType.STRING_BUILDER, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same shared JavaType and the same signature, into a builder the call "
                            + "made. Sharing the type is correct; only the builder was ever the bug"),

            // --- Through a wider static type (#542): these libraries hold the JDK object as a
            //     DateFormat, a NumberFormat they parse with, or an Appendable, which the weaver
            //     did not match until the wider entries existed.

            new RecordingSubject("agent_jacksonRfc1123Parse_oneFormatForEveryThread", JACKSON,
                    "com.fasterxml.jackson.databind.util.StdDateFormat",
                    DetectorType.SIMPLE_DATE_FORMAT, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "StdDateFormat parses RFC 1123 text with a SimpleDateFormat it clones into a "
                            + "field typed DateFormat, and its javadoc says the blueprint formats "
                            + "\"cannot be used as is, due to thread-safety issues\". One shared "
                            + "instance puts every thread in that one SimpleDateFormat's parse",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_jacksonRfc1123Parse_oneFormatPerCall", JACKSON,
                    "com.fasterxml.jackson.databind.util.StdDateFormat",
                    DetectorType.SIMPLE_DATE_FORMAT, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "an instance per call clones its own SimpleDateFormat. Same DateFormat.parse "
                            + "call site in Jackson, reached on every execution"),

            new RecordingSubject("agent_springParseNumber_oneFormatForEveryThread", SPRING,
                    "org.springframework.util.NumberUtils",
                    DetectorType.SHARED_DECIMAL_FORMAT, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "NumberUtils is a stateless utility, but parseNumber(String, Class, "
                            + "NumberFormat) parses with the format the caller hands it, and every "
                            + "thread hands it the same DecimalFormat. The parse is Spring's",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_springParseNumber_oneFormatPerCall", SPRING,
                    "org.springframework.util.NumberUtils",
                    DetectorType.SHARED_DECIMAL_FORMAT, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same Spring call with a DecimalFormat built for it, so no two threads "
                            + "parse with one instance"),

            new RecordingSubject("agent_guavaJoinerAppendTo_oneBuilderForEveryThread", GUAVA,
                    "com.google.common.base.Joiner",
                    DetectorType.STRING_BUILDER, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "Joiner documents itself as thread-safe and is, but appendTo(StringBuilder, "
                            + "Iterable) writes into the caller's builder through Appendable, and "
                            + "every thread passes the same one",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_guavaJoinerAppendTo_oneBuilderPerCall", GUAVA,
                    "com.google.common.base.Joiner",
                    DetectorType.STRING_BUILDER, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same shared Joiner and the same parts, into a builder the call made"),

            new RecordingSubject("agent_lang3FormattableAppend_oneFormatterForEveryThread", LANG3,
                    "org.apache.commons.lang3.text.FormattableUtils",
                    DetectorType.SHARED_FORMATTER, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "FormattableUtils is a stateless helper, but append(seq, formatter, ...) pads the "
                            + "text and calls formatter.format on the Formatter it is handed, and "
                            + "every thread hands it the same one. The format call is commons-lang3's",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_lang3FormattableAppend_oneFormatterPerCall", LANG3,
                    "org.apache.commons.lang3.text.FormattableUtils",
                    DetectorType.SHARED_FORMATTER, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same commons-lang3 call into a Formatter this call built and closes"),

            new RecordingSubject("agent_groovyMatcherCount_oneMatcherForEveryThread", GROOVY,
                    "org.codehaus.groovy.runtime.StringGroovyMethods",
                    DetectorType.SHARED_MATCHER, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "getCount(Matcher) resets the Matcher it is handed and calls find() on it until "
                            + "it fails, in Groovy's class file, and every thread hands it the same "
                            + "one. Groovy states no contract; Matcher's javadoc does: not safe for "
                            + "use by multiple concurrent threads (#545)",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_groovyMatcherCount_oneMatcherPerCall", GROOVY,
                    "org.codehaus.groovy.runtime.StringGroovyMethods",
                    DetectorType.SHARED_MATCHER, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same Groovy call on a Matcher this call took from the shared Pattern, "
                            + "which is how the regex API is meant to be used"),
            new RecordingSubject("agent_guavaMonitorTryEnter_leftAfterFailing", GUAVA,
                    "com.google.common.util.concurrent.Monitor",
                    DetectorType.TRY_LOCK_MISUSE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the Monitor javadoc says a boolean enter \"should always appear as the "
                            + "condition of an if statement\". This one does not: tryEnter fails "
                            + "on a monitor another thread occupies, and leave() unlocks a lock "
                            + "the worker never took. Both lock calls are Guava's",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_guavaMonitorTryEnter_leftOnlyWhenEntered", GUAVA,
                    "com.google.common.util.concurrent.Monitor",
                    DetectorType.TRY_LOCK_MISUSE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the javadoc's shape, on the occupied monitor and on one the call can enter, "
                            + "so this half reaches a successful tryLock and its unlock as well as "
                            + "the failure. Leaving only when entered is the whole rule"),

            new RecordingSubject("agent_guavaMonitorEnter_neverLeft", GUAVA,
                    "com.google.common.util.concurrent.Monitor",
                    DetectorType.LOCK_LEAKS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "enter() with no leave(). The Monitor javadoc says a void enter \"should "
                            + "always be followed immediately by a try/finally block\"; without "
                            + "one, the ReentrantLock inside the monitor stays held",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_guavaMonitorEnter_leftInFinally", GUAVA,
                    "com.google.common.util.concurrent.Monitor",
                    DetectorType.LOCK_LEAKS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "enter, try, finally leave: the first snippet in the Monitor javadoc. Guava's "
                            + "lock and unlock balance, and nothing is held at analysis"),

            new RecordingSubject("agent_guavaMonitorOrder_nestedBothWays", GUAVA,
                    "com.google.common.util.concurrent.Monitor",
                    DetectorType.LOCK_ORDER, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "B entered inside A, then A inside B. Monitor.enter is a ReentrantLock.lock "
                            + "in Guava's class file, so the two edges come from there and close "
                            + "the same two-cycle the ReentrantLock row writes by hand",
                    IssueSeverity.CRITICAL),

            new RecordingSubject("agent_guavaMonitorOrder_nestedOneWay", GUAVA,
                    "com.google.common.util.concurrent.Monitor",
                    DetectorType.LOCK_ORDER, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same two monitors, always A then B: one edge and no cycle"),

            new RecordingSubject("agent_hikariSleep_whileOccupyingAMonitor", HIKARI,
                    "com.zaxxer.hikari.util.UtilityElf",
                    DetectorType.SLEEP_IN_LOCK, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "HikariCP's quietlySleep, a stateless static helper, called while a Guava "
                            + "monitor is occupied. The lock is recorded from Guava's woven lock "
                            + "and the sleep from HikariCP's woven Thread.sleep, and neither "
                            + "library's code knows about the other",
                    IssueSeverity.MEDIUM),

            new RecordingSubject("agent_hikariSleep_afterLeavingTheMonitor", HIKARI,
                    "com.zaxxer.hikari.util.UtilityElf",
                    DetectorType.SLEEP_IN_LOCK, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same monitor traffic and the same sleep, with the sleep after the "
                            + "leave, so the lockset is empty when HikariCP's sleep asks it"),

            new RecordingSubject("agent_guavaLatchAwait_timedOut", GUAVA,
                    "com.google.common.util.concurrent.Uninterruptibles",
                    DetectorType.COUNTDOWN_LATCH, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "awaitUninterruptibly makes the timed await itself, on a latch of one that "
                            + "nothing counts down, so the await Guava made times out and the "
                            + "body drops the false Guava returns",
                    IssueSeverity.CRITICAL),

            new RecordingSubject("agent_guavaLatchAwait_sawItsCount", GUAVA,
                    "com.google.common.util.concurrent.Uninterruptibles",
                    DetectorType.COUNTDOWN_LATCH, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same Guava await on a latch this thread already counted down, which "
                            + "returns true with no timing assumption"),

            new RecordingSubject("agent_guavaLatchAwait_neverCountedDown", GUAVA,
                    "com.google.common.util.concurrent.Uninterruptibles",
                    DetectorType.LATCH_MISUSE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the await Guava makes on a latch of one never returns true and nothing ever "
                            + "counts it down, which is LatchMisuseDetector's missing-countdown "
                            + "condition: a gate its author believed would open. The detector needs "
                            + "no library countDown for it, only Guava's await (#545)",
                    IssueSeverity.CRITICAL),

            new RecordingSubject("agent_guavaLatchAwait_countedDownBeforeTheAwait", GUAVA,
                    "com.google.common.util.concurrent.Uninterruptibles",
                    DetectorType.LATCH_MISUSE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same Guava await after the body counted the latch down to zero: the "
                            + "await returns, and a returned await settles the latch"),

            new RecordingSubject("agent_guavaQueuePut_filledToCapacity", GUAVA,
                    "com.google.common.util.concurrent.Uninterruptibles",
                    DetectorType.BLOCKING_QUEUE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "two putUninterruptibly calls into a queue of two before any take, so the "
                            + "peak Guava's woven put observes reaches the bound. The bound is "
                            + "read off the queue, not written in the body",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_guavaQueuePut_drainedAsItFilled", GUAVA,
                    "com.google.common.util.concurrent.Uninterruptibles",
                    DetectorType.BLOCKING_QUEUE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same Guava puts and takes, alternated, so the peak never leaves one of "
                            + "two"),

            new RecordingSubject("agent_guavaSemaphore_permitNeverReturned", GUAVA,
                    "com.google.common.util.concurrent.Uninterruptibles",
                    DetectorType.SEMAPHORE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "tryAcquireUninterruptibly takes the permit with Guava's woven tryAcquire, "
                            + "and nothing releases it, so acquisitions exceed releases",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_guavaSemaphore_permitReturnedInFinally", GUAVA,
                    "com.google.common.util.concurrent.Uninterruptibles",
                    DetectorType.SEMAPHORE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same Guava acquisition, released in a finally when it succeeded. The "
                            + "release is written in the body, because Guava has no release "
                            + "helper; the acquisition the leak is made of is Guava's in both"),

            // --- Virtual-thread pinning. Fed by the JVM's own jdk.VirtualThreadPinned event
            //     through the runner's JFR stream, so, like the deadlock rows below, the input is
            //     the JVM rather than a woven call site (#984).

            new RecordingSubject("agent_virtualThreadPinning_blocksInsideAnInitializer", JDK,
                    "java.lang.Thread",
                    DetectorType.VIRTUAL_THREAD_PINNING, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a virtual thread that blocks while running a class initializer cannot unmount, "
                            + "on JDK 21, 25 and 26 alike, and the JVM says so with "
                            + "jdk.VirtualThreadPinned. A fresh copy of the class per execution "
                            + "makes the same initializer pin in every round, which is what "
                            + "separates it from one-time class-loading warm-up",
                    IssueSeverity.MEDIUM),

            new RecordingSubject("agent_virtualThreadPinning_blocksOutsideAnInitializer", JDK,
                    "java.lang.Thread",
                    DetectorType.VIRTUAL_THREAD_PINNING, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same fresh class load in every round and the same sleep, after the "
                            + "initializer returns, where the virtual thread unmounts and the JVM "
                            + "emits nothing. A finding here would mean the detector reports "
                            + "blocking or class loading rather than pinning"),

            new RecordingSubject("agent_virtualThreadPinning_waitsForADifferentInitializerEachRound", JDK,
                    "java.lang.Class",
                    DetectorType.VIRTUAL_THREAD_PINNING, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "one Class.forName line initializes a different class in each of four rounds, "
                            + "and the other workers wait for its initializer, which computes "
                            + "without blocking. On JDK 24 and 25 every wait pins at the same native "
                            + "frame, but a class initializes once, so the four are warm-up, not "
                            + "one pin recurring (#1038)"),

            // --- Deadlock. The one detector here whose input is the JVM rather than a woven call
            //     site, and the one whose MUST_FIRE row leaves the JVM permanently changed: a real
            //     deadlock does not end. Both rows are therefore ordered last, and the silent row
            //     asserts it ran while the JVM was still clean rather than assuming it.

            // --- The last refusals in this lane.

            new RecordingSubject("agent_systemGc_collectionRequestedByTheBody", JDK,
                    "java.lang.System",
                    DetectorType.EXPLICIT_GC, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the body calls System.gc and the weave reports the call site. Its "
                            + "javadoc calls it a hint for a full collection, which stops every thread "
                            + "the run is measuring",
                    IssueSeverity.LOW),

            new RecordingSubject("agent_systemGc_ownHousekeepingAndAHeapRead", JDK,
                    "java.lang.System",
                    DetectorType.EXPLICIT_GC, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "a gc method of the code's own and a read of Runtime.freeMemory, so the "
                            + "pair shows the weave matching the JDK owner and not a name or a "
                            + "neighbouring Runtime call"),

            new RecordingSubject("agent_obtrudeValue_overwritesAPublishedValue", JDK,
                    "java.util.concurrent.CompletableFuture",
                    DetectorType.COMPLETABLE_FUTURE_OBTRUDE_ABUSE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a value is published and then overwritten by obtrudeValue, whose javadoc "
                            + "says it is for error recovery and that later dependents may see the new "
                            + "value while earlier ones saw the old",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_obtrudeValue_completeLeavesThePublishedValue", JDK,
                    "java.util.concurrent.CompletableFuture",
                    DetectorType.COMPLETABLE_FUTURE_OBTRUDE_ABUSE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same second write through complete, which is woven too and returns "
                            + "false, leaving what was published. The pair separates on the one call "
                            + "that overwrites"),

            new RecordingSubject("agent_retryLoop_permitNeverReleased", JDK,
                    "java.util.concurrent.atomic.AtomicBoolean",
                    DetectorType.LIVELOCKS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a retry loop on a permit nobody releases never finishes, so both workers "
                            + "are running when the round times out, which is what livelock is and all "
                            + "this detector decides on",
                    IssueSeverity.CRITICAL),

            new RecordingSubject("agent_retryLoop_permitReleasedByItsHolder", JDK,
                    "java.util.concurrent.atomic.AtomicBoolean",
                    DetectorType.LIVELOCKS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same retry loop on a permit its holder gives back, so every worker "
                            + "finishes every round. A round that finished is never reported, however "
                            + "the threads looked along the way"),

            new RecordingSubject("agent_byteBuffer_oneInstanceForEveryThread", JDK,
                    "java.nio.ByteBuffer",
                    DetectorType.SHARED_BYTE_BUFFER, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "every thread moves the one buffer's cursor through woven clear and "
                            + "putInt calls. The Buffer javadoc says buffers are not safe for use by "
                            + "multiple concurrent threads",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_byteBuffer_oneInstancePerThread", JDK,
                    "java.nio.ByteBuffer",
                    DetectorType.SHARED_BYTE_BUFFER, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same calls on a buffer each thread allocated. The pair separates on "
                            + "which object is the receiver"),

            new RecordingSubject("agent_charsetEncoder_oneInstanceForEveryThread", JDK,
                    "java.nio.charset.CharsetEncoder",
                    DetectorType.SHARED_CHARSET_CODER, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "every thread encodes through the one encoder, whose javadoc says "
                            + "instances are not safe for use by multiple concurrent threads",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_charsetEncoder_oneInstancePerThread", JDK,
                    "java.nio.charset.CharsetEncoder",
                    DetectorType.SHARED_CHARSET_CODER, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same encode on an encoder each thread made. The pair separates on "
                            + "which object is the receiver"),

            new RecordingSubject("agent_checksum_oneInstanceForEveryThread", JDK,
                    "java.util.zip.CRC32",
                    DetectorType.SHARED_CHECKSUM, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "every thread updates the one CRC32, so its value is no thread's "
                            + "checksum. The woven Checksum.update reports the receiver",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_checksum_oneInstancePerThread", JDK,
                    "java.util.zip.CRC32",
                    DetectorType.SHARED_CHECKSUM, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same update on a CRC32 each thread made. The pair separates on which "
                            + "object is the receiver"),

            new RecordingSubject("agent_deflater_oneInstanceForEveryThread", JDK,
                    "java.util.zip.Deflater",
                    DetectorType.SHARED_DEFLATER, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "every thread resets and feeds the one deflater, whose native stream "
                            + "state nothing synchronizes. The woven calls report the receiver",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_deflater_oneInstancePerThread", JDK,
                    "java.util.zip.Deflater",
                    DetectorType.SHARED_DEFLATER, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same calls on a deflater each thread made and ended. The pair "
                            + "separates on which object is the receiver"),

            new RecordingSubject("agent_splittableRandom_oneInstanceForEveryThread", JDK,
                    "java.util.SplittableRandom",
                    DetectorType.SHARED_SPLITTABLE_RANDOM, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "every thread draws from the one generator, whose javadoc says instances "
                            + "are not thread-safe, through a woven nextInt with nothing recorded",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_splittableRandom_oneInstancePerThread", JDK,
                    "java.util.SplittableRandom",
                    DetectorType.SHARED_SPLITTABLE_RANDOM, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same draw from a generator each thread made, which is the use its "
                            + "javadoc describes. The pair separates on which object is the receiver"),

            // --- Confirmed third-party defects (#1707): the library's own bug, not a body written
            //     to have one. DataSketches compact(), which no detector names, is pinned as a
            //     miss in LibraryDefectKnownMissTest.

            new RecordingSubject("agent_jgroupsSend_everyThreadBumpsTheCounter", JGROUPS,
                    "org.jgroups.protocols.pbcast.NAKACK2",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "NAKACK2.down counts a sent message with num_messages_sent++ on a plain int, "
                            + "in the thread that calls JChannel.send. Every thread sends through "
                            + "the one channel, so increments are lost: 631 to 1108 of 40000 "
                            + "without the agent (async-findings report 34)",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_jgroupsSend_oneSenderAtATime", JGROUPS,
                    "org.jgroups.protocols.pbcast.NAKACK2",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same send with every sender under one monitor, so the counter's reads "
                            + "and writes are ordered. A finding here would mean the detector "
                            + "reports the increment rather than the missing lock"),

            new RecordingSubject("agent_minaTextLine_oneSessionForEveryThread", MINA,
                    "org.apache.mina.filter.codec.textline.TextLineEncoder",
                    DetectorType.SHARED_CHARSET_CODER, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "TextLineEncoder keeps one CharsetEncoder in a session attribute and encodes "
                            + "in the thread that calls IoSession.write, and IoSession's javadoc "
                            + "says a session is thread-safe. Every thread encodes for the one "
                            + "session, so they share the encoder: 3 to 8 of 40000 lines are "
                            + "lost without the agent (async-findings report 35)",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_minaTextLine_oneSessionPerCall", MINA,
                    "org.apache.mina.filter.codec.textline.TextLineEncoder",
                    DetectorType.SHARED_CHARSET_CODER, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same encode for a session each call made, so each CharsetEncoder stays "
                            + "with one thread. The pair separates on who shares the session"),

            new RecordingSubject("agent_mdc_leftSetOnAPoolThread", JDK,
                    "org.slf4j.MDC",
                    DetectorType.MDC_CONTEXT_LEAK, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "pooled tasks put a request key and leave it, so the next task on that "
                            + "thread logs under an earlier request. The woven submit snapshots the "
                            + "real MDC at the start and end of each task",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_mdc_removedInAFinally", JDK,
                    "org.slf4j.MDC",
                    DetectorType.MDC_CONTEXT_LEAK, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same put with remove in a finally block, so each task ends as it "
                            + "started. The pair separates on that one call"),

            new RecordingSubject("agent_entityManager_oneInstanceForEveryThread", JDK,
                    "jakarta.persistence.EntityManager",
                    DetectorType.JDBC_CONNECTION_SHARED, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "every thread calls the one EntityManager, as a field in a singleton bean "
                            + "does, which JPA says is not required to be threadsafe. Matched by name "
                            + "at the woven call site, with nothing recorded",
                    IssueSeverity.HIGH),

            new RecordingSubject("agent_entityManager_oneInstancePerThread", JDK,
                    "jakarta.persistence.EntityManager",
                    DetectorType.JDBC_CONNECTION_SHARED, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same call on a handle each thread got. The pair separates on which "
                            + "object is the receiver"),

            new RecordingSubject("agent_deadlock_noThreadBlockedOnAnother", JDK,
                    "java.lang.Thread",
                    DetectorType.DEADLOCKS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the detector samples ThreadMXBean.findDeadlockedThreads() on every analysis "
                            + "whether or not anything called it, so this silence is a decision "
                            + "rather than an absent call. Nothing in the JVM is deadlocked when "
                            + "this row runs, and its premise gate asserts exactly that"),

            new RecordingSubject("agent_deadlock_twoThreadsBlockedOnEachOther", JDK,
                    "java.lang.Thread",
                    DetectorType.DEADLOCKS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "two daemon threads take two monitors in opposite order and stay there. "
                            + "findDeadlockedThreads() reports any deadlocked thread in the JVM, "
                            + "not only a worker, which is what lets the corpus write a real "
                            + "deadlock without the workers being the ones stuck in it",
                    IssueSeverity.CRITICAL)
    );

    /**
     * The recording lane's subjects: the same libraries, with bodies that cooperate.
     *
     * <p>Every row is a both-directions pair with its twin, because one direction on its own
     * proves nothing. A detector that fires on everything passes a MUST_FIRE row; a detector
     * that was never wired up passes a MUST_STAY_SILENT row. Only the pair says the model works.
     */
    private static final List<RecordingSubject> RECORDING_SUBJECTS = List.of(

            // --- LatchMisuse and BlockingQueue. Both are classified AGENT-fed and neither can
            //     report in an agent-only run, because every record path resolves through a
            //     registry only register* populates and no hook calls it (#436). That makes them
            //     unreachable *there*, not unreachable: a recording body may call register*
            //     itself, which is the whole point of this lane. Both verdicts are pure counter
            //     arithmetic over the calls made, with no clock and no blocking anywhere in them.
            //
            //     Every subject is created inside the body on purpose. One AsyncTestContext
            //     serves all invocations x threads executions, so an instance held in a field
            //     would accumulate 240 executions' worth of counts against one registration and
            //     report for arithmetic that has nothing to do with the row.

            new RecordingSubject("recorded_latch_countedDownPastItsCount", JDK,
                    "java.util.concurrent.CountDownLatch",
                    DetectorType.LATCH_MISUSE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the latch is registered with a count of two and counted down three times, which is "
                            + "the extraCountDowns condition exactly. If each call stands for one "
                            + "arrival, the latch opened early (#1767)",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_latch_countedDownExactly", JDK,
                    "java.util.concurrent.CountDownLatch",
                    DetectorType.LATCH_MISUSE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same registration and the same await, counted down twice. Neither "
                            + "condition holds: two is not above two, and two is not below two. "
                            + "The rows differ by a single recorded call"),

            new RecordingSubject("recorded_blockingQueue_filledToCapacity", JDK,
                    "java.util.concurrent.ArrayBlockingQueue",
                    DetectorType.BLOCKING_QUEUE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "five offers into a queue registered with capacity five and nothing taken "
                            + "out, so the observed peak reaches the 90% saturation threshold. "
                            + "Nothing drains it, which is what makes the peak monotone and the "
                            + "outcome independent of how the threads interleaved",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_blockingQueue_drainedAsItFilled", JDK,
                    "java.util.concurrent.ArrayBlockingQueue",
                    DetectorType.BLOCKING_QUEUE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same registered capacity, with every offer followed by a poll, so the "
                            + "peak never leaves one. A queue that keeps up with its producer is "
                            + "the ordinary case and must not read as saturated"),

            // --- The rest of the shared-instance family. Five detectors refused at wave 15 for
            //     want of a corpus library class with a documented contract - which was the wrong
            //     question. Each keeps its state per instance identity, so the pair is the same
            //     one the agent lane writes: one instance every thread records against, versus
            //     one per thread. The subject is the JDK type the detector models.
            //
            //     Only two of the five can cite the JDK. SHARED_KDF's detector quotes
            //     javax.crypto.KDF verbatim, and DocumentBuilderFactory's javadoc says outright
            //     that it "is not guaranteed to be thread safe". For CRC32, Deflater and TimeZone
            //     the JDK states no thread-safety contract at all, and the detectors' own javadoc
            //     asserts one without quoting a source. Those three rows therefore rest on
            //     documented *statefulness* - update/getValue, setRawOffset - rather than on a
            //     documented guarantee, and the NOT_THREAD_SAFE label on them is the corpus's
            //     reading rather than the JDK's word. Recorded here rather than left implied,
            //     because an unattributed contract sitting unremarked in this corpus is the same
            //     defect the netty ByteBuf note already calls out. See #437.

            new RecordingSubject("recorded_checksum_sharedAcrossThreads", JDK,
                    "java.util.zip.CRC32",
                    DetectorType.SHARED_CHECKSUM, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "every thread records against the one CRC32, with nothing held, so the "
                            + "instance's thread set exceeds one and its lockset is empty. update "
                            + "accumulates into the instance and getValue reads it back, so a "
                            + "shared one checksums an interleaving of everybody's bytes",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_checksum_oneInstancePerThread", JDK,
                    "java.util.zip.CRC32",
                    DetectorType.SHARED_CHECKSUM, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "a CRC32 per thread, recorded through the same method. The detector keys on "
                            + "identity, so each instance sees one thread; a finding here would "
                            + "mean it counts calls rather than sharing"),

            new RecordingSubject("recorded_deflater_sharedAcrossThreads", JDK,
                    "java.util.zip.Deflater",
                    DetectorType.SHARED_DEFLATER, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "one Deflater recorded by every thread with no lock held. A Deflater holds a "
                            + "native compression stream and an input buffer between calls, which "
                            + "is why it also needs an explicit end()",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_deflater_oneInstancePerThread", JDK,
                    "java.util.zip.Deflater",
                    DetectorType.SHARED_DEFLATER, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "a Deflater per thread, ended after use, recorded through the same overload. "
                            + "Distinct identities, one thread each"),

            new RecordingSubject("recorded_kdf_sharedAcrossThreads", JDK,
                    "javax.crypto.SecretKeyFactory",
                    DetectorType.SHARED_KDF, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the one derivation object, recorded from every thread unguarded. This is the "
                            + "detector with a verbatim JDK citation behind it: javax.crypto.KDF "
                            + "states that its methods are not thread-safe and that threads "
                            + "sharing one object should synchronize amongst themselves",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_kdf_guardedByItsOwnMonitor", JDK,
                    "javax.crypto.SecretKeyFactory",
                    DetectorType.SHARED_KDF, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same one object, with every record made inside synchronized on it. That "
                            + "is precisely the remedy the KDF javadoc names, so the lockset "
                            + "never empties and the sharing is not the finding it would "
                            + "otherwise be"),

            new RecordingSubject("recorded_timeZone_mutatedByEveryThread", JDK,
                    "java.util.TimeZone",
                    DetectorType.SHARED_TIMEZONE, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "one TimeZone whose raw offset every thread records mutating. setRawOffset "
                            + "and setID are the documented mutators; a zone reached from a "
                            + "static field and then adjusted is the shape this models",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_timeZone_oneInstancePerThread", JDK,
                    "java.util.TimeZone",
                    DetectorType.SHARED_TIMEZONE, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "each thread mutates its own SimpleTimeZone and records that. Same call, same "
                            + "operation label, distinct identities - which is the only thing "
                            + "that may separate the two rows"),

            new RecordingSubject("recorded_xmlParser_sharedAcrossThreads", JDK,
                    "javax.xml.parsers.DocumentBuilder",
                    DetectorType.SHARED_XML_PARSER, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "one DocumentBuilder parsed from every thread. DocumentBuilderFactory's own "
                            + "javadoc states it is not guaranteed to be thread safe and that an "
                            + "application should use one builder per thread, which is the "
                            + "contract this row is the violation of",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_xmlParser_oneInstancePerThread", JDK,
                    "javax.xml.parsers.DocumentBuilder",
                    DetectorType.SHARED_XML_PARSER, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "newDocumentBuilder() per thread, which is what the factory javadoc tells you "
                            + "to do. The factory stays shared, exactly as the same javadoc "
                            + "permits, so only the builder's scope differs"),

            // --- StaticInitDeadlock: a ZERO_CONFIG detector with a recordable path. Its live
            //     sampler walks the JVM's stacks and needs two threads genuinely wedged in
            //     <clinit>, which poisons those classes for the life of the classloader. Its
            //     recorded path is pure bookkeeping over start/request/end and is deterministic,
            //     so that is the one worth pinning.

            new RecordingSubject("recorded_classInit_twoThreadsWaitingOnEachOther", JDK,
                    "java.lang.Class",
                    DetectorType.STATIC_INIT_DEADLOCK, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "half the threads hold Alpha and ask for Beta while the other half do the "
                            + "reverse, which is the cycle findCycles walks. This is the deadlock "
                            + "the JVM's own class-init lock produces, recorded rather than "
                            + "suffered: a real one wedges both classes permanently",
                    IssueSeverity.CRITICAL),

            new RecordingSubject("recorded_classInit_eachInitialiserCompleted", JDK,
                    "java.lang.Class",
                    DetectorType.STATIC_INIT_DEADLOCK, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same start and request calls, with each thread ending its own "
                            + "initialiser. Ending a class clears its holder and every wait on it, "
                            + "so an initialiser that touches another class and then finishes - "
                            + "which is most of them - must not read as a cycle"),


            // --- SharedJsonMapperReconfig: the cleanest both-directions case in the corpus.
            //     The two Jackson mappers are separate instances of the same class, and the only
            //     difference between them is whether the body reconfigures one after sharing it.

            new RecordingSubject("recorded_objectMapper_reconfigureWhileWriting", JACKSON,
                    "com.fasterxml.jackson.databind.ObjectMapper",
                    DetectorType.SHARED_JSON_MAPPER_RECONFIG, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the body records a config mutation after every thread has recorded a use, "
                            + "which is the detector's stated precondition. Jackson documents the "
                            + "mapper as thread-safe once configured, and reconfiguring a shared "
                            + "one is the exception its own javadoc names",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_objectMapper_configuredThenShared", JACKSON,
                    "com.fasterxml.jackson.databind.ObjectMapper",
                    DetectorType.SHARED_JSON_MAPPER_RECONFIG, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the body records uses and never a mutation, so config-then-use - the "
                            + "documented correct pattern - has no precondition to meet"),

            // --- CacheConcurrency: a documented-unsafe map and a documented-safe one, recorded
            //     identically. The detector has only the map to tell them apart.

            new RecordingSubject("recorded_lruMap_getAndPut", COLLECTIONS4,
                    "org.apache.commons.collections4.map.LRUMap",
                    DetectorType.CACHE_CONCURRENCY, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "reads and writes are recorded against a map its own javadoc says is not "
                            + "synchronized, which is the read/write race the detector exists for",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_caffeineAsMap_getAndPut", CAFFEINE,
                    "com.github.benmanes.caffeine.cache.Cache",
                    DetectorType.CACHE_CONCURRENCY, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same reads and writes against a view whose javadoc promises a "
                            + "thread-safe map. The receiver implements ConcurrentMap and keeps "
                            + "the contract; a finding here is noise on correct code"),

            // --- ConcurrentMapCheckThenAct: this pair is about the usage, not the class. Both
            //     receivers are documented thread-safe, and only one body is wrong.

            new RecordingSubject("recorded_concurrentReferenceHashMap_checkThenAct", SPRING,
                    "org.springframework.util.ConcurrentReferenceHashMap",
                    DetectorType.CONCURRENT_MAP_CHECK_THEN_ACT, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "get-then-put on one key from six threads. Each call is atomic and the pair "
                            + "is not, which is the lost update the detector reports; the class "
                            + "is thread-safe and the caller is still wrong",
                    IssueSeverity.HIGH),

            // recorded_caffeineAsMap_computeIfAbsent stood here and was removed for #410. It
            // demonstrated the atomic primitive that fixes the row above, and as evidence it was
            // empty: it called no detector API, so a detector that fired on every recordCheckThenAct
            // would have passed it. It cannot be repaired either, and that is the interesting part.
            // The correct use of a ConcurrentMap has no check-then-act to record, so that twin is
            // unrecordable. The recordable correct twin is a check-then-act every caller makes
            // under one lock, which the detector's lockset (2026-09-25) keeps silent: the idiom
            // lane's idiom_synchronizedCheckThenAct_* pair, why it is VERDICT (#818), and the pair
            // its evidence line names (#828).
            // recorded_concurrentReferenceHashMap_checkThenActOnPrivateKeys is the silent row that
            // does exercise the model, on the same class as the firing row.
            // --- JdbcConnectionShared: a pool is the documented fix, and used to be reported
            //     as the defect. Deferred from #302 until a recording lane existed, because
            //     this detector is recording-fed and had an exposure of zero without one.

            new RecordingSubject("recorded_hikariPool_checkoutPerThread", HIKARI,
                    "com.zaxxer.hikari.HikariDataSource",
                    DetectorType.JDBC_CONNECTION_SHARED, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the pool hands one physical connection to many threads over the run, one at "
                            + "a time, and each body records its release. That is the per-thread "
                            + "checkout the detector's own message recommends, and the silence is "
                            + "guaranteed by HikariCP's checkout discipline rather than by "
                            + "timing: a checked-out connection is not handed to a second thread"),

            new RecordingSubject("recorded_hoistedConnection_sharedAcrossThreads", HIKARI,
                    "com.zaxxer.hikari.HikariDataSource",
                    DetectorType.JDBC_CONNECTION_SHARED, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "one connection is checked out once and then used by every thread without "
                            + "ever being released, which is the bug a pool exists to prevent. "
                            + "The pool is correct and the caller defeated it, so the finding is "
                            + "owed however thread-safe HikariDataSource itself is",
                    IssueSeverity.HIGH),

            // --- SharedMessageDigest: the pair differs by a lock, not by an instance. Both rows
            //     share one digest with six threads; only one of them holds its monitor.

            new RecordingSubject("recorded_messageDigest_sharedAcrossThreads", JDK,
                    "java.security.MessageDigest",
                    DetectorType.SHARED_MESSAGE_DIGEST, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "one SHA-256 instance is recorded from six threads with nothing held, which "
                            + "is both halves of the detector's rule met by construction. The "
                            + "JDK's own javadoc says a MessageDigest is not safe for use by "
                            + "multiple threads without external synchronization",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_messageDigest_guardedByItsOwnMonitor", JDK,
                    "java.security.MessageDigest",
                    DetectorType.SHARED_MESSAGE_DIGEST, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same instance and the same six threads, with every access inside "
                            + "synchronized on the digest itself. That is the external "
                            + "synchronization the javadoc asks for, and Thread.holdsLock sees it "
                            + "with no agent attached, so the candidate lock set never empties"),

            // --- SharedStatefulCrypto: the same question answered by confinement instead, so
            //     between the two crypto pairs both documented fixes have a row.

            new RecordingSubject("recorded_mac_sharedAcrossThreads", JDK,
                    "javax.crypto.Mac",
                    DetectorType.SHARED_STATEFUL_CRYPTO, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "one HmacSHA256 carries its running state in one object's fields and is "
                            + "recorded from six threads with nothing held. Mac's javadoc makes "
                            + "no thread-safety promise, and interleaved update() calls corrupt "
                            + "the MAC rather than failing loudly",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_mac_confinedToOneThreadEach", JDK,
                    "javax.crypto.Mac",
                    DetectorType.SHARED_STATEFUL_CRYPTO, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "a Mac per thread, built the same way and recorded the same number of times. "
                            + "No instance is ever recorded from a second thread, so the rule's "
                            + "first clause is never met; a detector keyed on the class rather "
                            + "than the instance would report six correct threads as a race"),

            // --- ResourceLeak: reference counting, where the caller owns the release. The pair
            //     differs by exactly the call the detector is looking for.

            new RecordingSubject("recorded_nettyByteBuf_releasedAfterUse", NETTY,
                    "io.netty.buffer.ByteBuf",
                    DetectorType.RESOURCE_LEAKS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "a fresh buffer per body execution, acquired and released before the body "
                            + "returns, so every tracked instance has one open, one close and is "
                            + "not open at analysis. No other thread touches it, so no "
                            + "interleaving can move either count"),

            new RecordingSubject("recorded_nettyByteBuf_neverReleased", NETTY,
                    "io.netty.buffer.ByteBuf",
                    DetectorType.RESOURCE_LEAKS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the identical lifecycle with the release left out. A ByteBuf is reference "
                            + "counted and the caller owns the release, so opens outnumbering "
                            + "closes is a leak whatever the schedule did",
                    IssueSeverity.MEDIUM),

            // --- ConcurrentMapComputeRecursion: the pair differs by whether the mapping function
            //     touches its own map. Reaching this one at all took a measurement (#341).
            //
            //     A nested computeIfAbsent on an ABSENT key never reaches the inner mapping
            //     function: ConcurrentHashMap parks a reservation node in the bin and throws
            //     IllegalStateException("Recursive update") first, so the second
            //     recordComputeStart could only ever be written by hand at the call site. On a
            //     key that is PRESENT the bin holds a real node, the re-entry re-acquires its
            //     monitor, and a monitor is reentrant: the nested call completes and the outer
            //     return value silently overwrites what it stored. That is the shape below, and
            //     it is the one shape of the three the platform does not report by itself.
            //
            //     Measured on JDK 26 before these rows were written, same-key re-entry:
            //       ConcurrentHashMap          computeIfAbsent/compute  ISE, inner never ran
            //       ConcurrentHashMap          merge (present key)      inner ran, returned
            //       Caffeine asMap             computeIfAbsent/compute  ISE, inner never ran
            //       Caffeine asMap             merge (present key)      inner ran, returned
            //       ConcurrentSkipListMap      all three                inner ran, returned
            //       ConcurrentReferenceHashMap all three                inner ran, returned
            //       Guava Cache.asMap          all three                deadlocked, never returned
            //     and at this lane's own shape, 240 of 240 nested mapping functions ran with no
            //     exception thrown.

            new RecordingSubject("recorded_caffeineAsMap_recursiveMerge", CAFFEINE,
                    "com.github.benmanes.caffeine.cache.Cache",
                    DetectorType.CONCURRENT_MAP_COMPUTE_RECURSION, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the remapping function merges the same key on the same map, and because the "
                            + "key is present the re-entry re-acquires a reentrant monitor rather "
                            + "than hitting a reservation node. Both recordComputeStart calls are "
                            + "therefore raised from inside a mapping function that really ran, "
                            + "which is what the detector's contract asks for. The class is "
                            + "thread-safe and the caller is still wrong: the nested update is "
                            + "overwritten by the outer one and lost with nothing thrown",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_caffeineAsMap_selfContainedMerge", CAFFEINE,
                    "com.github.benmanes.caffeine.cache.Cache",
                    DetectorType.CONCURRENT_MAP_COMPUTE_RECURSION, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same merge, recorded the same way, with a remapping function that stays "
                            + "out of the map. One start per body execution, each closed by its "
                            + "end, so the slot is never occupied twice. Six threads merging the "
                            + "same key at once is contention, not recursion, and a detector "
                            + "keyed on the map alone rather than on the nesting would report it"),

            // --- ConcurrentMapComputeRecursion, the cross-key half (#343). The rule used to be
            //     same-key only, so a mapping function that reached its own map under another
            //     key was invisible - which is the shape example 40 ships to demonstrate this
            //     detector. ConcurrentHashMap's contract is "the mapping function must not
            //     modify this map", not "must not modify this key".
            //
            //     Measured at this lane's own six threads and forty invocations: 240 of 240
            //     nested mapping functions ran with nothing thrown, for both rows below.

            new RecordingSubject("recorded_caffeineAsMap_crossKeyMerge", CAFFEINE,
                    "com.github.benmanes.caffeine.cache.Cache",
                    DetectorType.CONCURRENT_MAP_COMPUTE_RECURSION, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the remapping function merges a different key of the same map while the "
                            + "first key is still being computed. The contract it breaks is not "
                            + "key-scoped, and this version usually returns normally rather than "
                            + "throwing, which is why it survives review and why it is worth "
                            + "reporting: the map is updated in an order the caller did not "
                            + "intend, silently",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_caffeineTwoMaps_nestedMerge", CAFFEINE,
                    "com.github.benmanes.caffeine.cache.Cache",
                    DetectorType.CONCURRENT_MAP_COMPUTE_RECURSION, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the identical nesting one map apart. A mapping function that fills some "
                            + "other cache is ordinary layered-cache code, and the prohibition is "
                            + "per map, so this must stay silent. It is the row that makes the "
                            + "cross-key rule safe to have on by default: a detector keyed on the "
                            + "thread rather than the map would report every layered cache"),

            // --- SynchronizedCollectionIteration: the class is a synchronizing decorator and the
            //     defect is the caller's, exactly like the check-then-act pair above. What makes
            //     this a corpus contract rather than folklore is that commons-collections4 states
            //     the rule in the class javadoc itself, with the code:
            //
            //       "Iterators must be manually synchronized:
            //          synchronized (coll) { Iterator it = coll.iterator(); ... }"
            //       org/apache/commons/collections4/collection/SynchronizedCollection.java:29
            //
            //     Both rows share one wrapper and differ only in the holdingLock flag, so the
            //     detector is handed identical evidence apart from the one bit its model turns on.

            new RecordingSubject("recorded_synchronizedCollection_iteratedWithoutLock", COLLECTIONS4,
                    "org.apache.commons.collections4.collection.SynchronizedCollection",
                    DetectorType.SYNCHRONIZED_COLLECTION_ITERATION, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "every method of the decorator takes the collection's lock, and iteration is "
                            + "the documented exception the caller has to hold it for. Iterating "
                            + "without it leaves each next() individually synchronized and the "
                            + "traversal as a whole unprotected, which is a "
                            + "ConcurrentModificationException or a silently skipped element. The "
                            + "class is thread-safe and the caller is still wrong",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_synchronizedCollection_iteratedHoldingLock", COLLECTIONS4,
                    "org.apache.commons.collections4.collection.SynchronizedCollection",
                    DetectorType.SYNCHRONIZED_COLLECTION_ITERATION, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same traversal of the same decorator, inside synchronized (coll), which "
                            + "is the pattern the javadoc prints. A finding here would be a "
                            + "finding on the documented fix, which is the direction that stops "
                            + "people using the detector at all"),

            // --- SharedIterator: the collection is genuinely concurrent and the iterator is
            //     still single-thread state. Guava documents ConcurrentHashMultiset as
            //     "supports concurrent modifications and provides atomic versions of most
            //     Multiset operations" - com/google/common/collect/ConcurrentHashMultiset.java:50
            //     - which is what makes the pair worth having: the detector's own message says
            //     the hazard stands "even when that collection is itself a concurrent
            //     collection", and this is the row that holds it to that.
            //
            //     Both rows call hasNext() on an iterator of the same collection and differ only
            //     in whether the iterator object is shared. hasNext() rather than next() because
            //     it does not consume: a shared iterator drained by 240 body executions would
            //     end the run on NoSuchElementException instead of measuring anything.

            new RecordingSubject("recorded_concurrentHashMultiset_sharedIterator", GUAVA,
                    "com.google.common.collect.ConcurrentHashMultiset",
                    DetectorType.SHARED_ITERATOR, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "one iterator instance is advanced by every thread in the run. The multiset "
                            + "is documented to support concurrent modification and that buys the "
                            + "iterator nothing: the cursor is unsynchronized state of its own, "
                            + "and sharing it skips or duplicates elements. Thread-safe class, "
                            + "unsafe caller",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_concurrentHashMultiset_iteratorPerThread", GUAVA,
                    "com.google.common.collect.ConcurrentHashMultiset",
                    DetectorType.SHARED_ITERATOR, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same call on the same collection, with each body taking its own "
                            + "iterator. Confining an iterator to the thread that created it is "
                            + "the fix, and a finding here would report every correct traversal "
                            + "of a concurrent collection there is"),

            // --- ConcurrentModifications. This pair was written a few hours before #395 was
            //     fixed, and its silent twin had to be a JDK CopyOnWriteArrayList, because the
            //     detector recognised safety by package prefix and every third-party thread-safe
            //     collection reported. That is closed: the model now reads the naming convention
            //     the ecosystem actually uses, so the twin is third-party like the rest of the
            //     corpus, and this row is what holds the fix.

            new RecordingSubject("recorded_cursorableLinkedList_concurrentAdd", COLLECTIONS4,
                    "org.apache.commons.collections4.list.CursorableLinkedList",
                    DetectorType.CONCURRENT_MODIFICATIONS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "its own javadoc says in bold that the implementation is not synchronized, and "
                            + "every thread in the run mutates it. This is the case the detector "
                            + "exists for and the one it gets right",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_concurrentMultiset_concurrentAdd", GUAVA,
                    "com.google.common.collect.ConcurrentHashMultiset",
                    DetectorType.CONCURRENT_MODIFICATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the identical mutation on a multiset guava documents as supporting "
                            + "concurrent modification. This exact subject reported until #395 "
                            + "was fixed - it was one of the two the false positive was measured "
                            + "on - so the row is both the silent half of the pair and the thing "
                            + "that keeps that fix honest"),

            // --- MutableMapKey: the tightest pair in the lane. Both rows use the same
            //     commons-lang3 class, insert it as a key the same way, and differ only in
            //     whether the body then mutates it. Nothing about the subject separates them,
            //     which leaves only the detector's model to do it.
            //
            //     recordKeyInserted is called once for the run rather than per worker. It
            //     installs a fresh registration, so a per-worker call would reset the mutation
            //     count and the loud row could go quiet depending on interleaving. That is the
            //     shape three record*Created methods were fixed for; this one is left alone
            //     because resetting on re-insertion is arguably its correct semantics - a key
            //     re-inserted after mutation really has been re-hashed - and changing it would
            //     need evidence this row does not provide.

            new RecordingSubject("recorded_mutableIntKey_mutatedAfterInsertion", LANG3,
                    "org.apache.commons.lang3.mutable.MutableInt",
                    DetectorType.MUTABLE_MAP_KEY, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a MutableInt is put in a map as a key and then mutated, which changes the "
                            + "hash the map filed it under. The entry becomes unreachable by "
                            + "equal keys and the map cannot repair itself, whatever "
                            + "synchronization the caller adds",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_mutableIntKey_neverMutated", LANG3,
                    "org.apache.commons.lang3.mutable.MutableInt",
                    DetectorType.MUTABLE_MAP_KEY, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same mutable class used as a key and left alone, which is the ordinary "
                            + "and correct way to use one. Mutability is a hazard only when "
                            + "exercised, and reporting the type itself would report every "
                            + "correct use of it"),
            // --- #406: two rows added so that what separates fire from silence is the defect and
            //     not the class. The third detector the issue named, CACHE_CONCURRENCY, gets no
            //     row: its model asks the map's type whether it synchronizes itself, so given one
            //     class both halves of a pair get the same answer by construction.

            new RecordingSubject("recorded_cursorableLinkedList_mutatedUnderItsOwnMonitor", COLLECTIONS4,
                    "org.apache.commons.collections4.list.CursorableLinkedList",
                    DetectorType.CONCURRENT_MODIFICATIONS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same class as the firing row, mutated by every thread under the "
                            + "collection's own monitor. The detector intersects the locks held "
                            + "across recorded mutations and reports only an empty intersection, "
                            + "so this pair separates on the synchronization alone"),

            new RecordingSubject("recorded_concurrentReferenceHashMap_checkThenActOnPrivateKeys", SPRING,
                    "org.springframework.util.ConcurrentReferenceHashMap",
                    DetectorType.CONCURRENT_MAP_CHECK_THEN_ACT, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same class and the same recorded check-then-act as the firing row, on a "
                            + "key private to each thread. The detector groups by (map, key) and "
                            + "reports only a site more than one thread reached, so the silence is "
                            + "a decision rather than an absence of calls"),

            // --- SharedByteBuffer: one instance, six threads, and the pair separates on which
            //     half of the Buffer API the body uses. Buffer's own javadoc is the contract
            //     ("Buffers are not safe for use by multiple concurrent threads"), and the
            //     mutable state behind that sentence is the cursor - position, limit and mark -
            //     which only relative operations touch. Absolute get(int) reads at an explicit
            //     index and moves nothing, which is why the detector's model treats it as
            //     context rather than violation. Sharing is held constant, so the operation-kind
            //     distinction is the only thing that separates the rows.

            new RecordingSubject("recorded_byteBuffer_relativeGetsShared", JDK,
                    "java.nio.ByteBuffer",
                    DetectorType.SHARED_BYTE_BUFFER, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "rewind() and a relative get() are recorded from six threads with nothing "
                            + "held. Both mutate the cursor the Buffer javadoc leaves "
                            + "unprotected, so several positional threads with an empty lock "
                            + "set is met by construction, which is the detector's whole rule",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_byteBuffer_absoluteGetsShared", JDK,
                    "java.nio.ByteBuffer",
                    DetectorType.SHARED_BYTE_BUFFER, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same six threads share the twin buffer and record only absolute "
                            + "get(int) calls, which never read or move position, limit or mark. "
                            + "The detector counts them as context, not violation, so the "
                            + "silence is its operation model deciding rather than an absence "
                            + "of input"),

            // --- FileChannelPositionRace: the class is documented thread-safe and runs one
            //     operation involving the position at a time, so a single read(ByteBuffer) is
            //     whole. The hazard is the one thing that guarantee cannot cover, two calls: a
            //     position(n) and the read(ByteBuffer) relying on it (#819). Every row shares one
            //     channel across every thread. The firing row and its guarded twin make the same
            //     calls and differ only in synchronized (channel); the other two silent rows make
            //     the self-contained calls that lose nothing.

            new RecordingSubject("recorded_fileChannel_seekThenReadShared", JDK,
                    "java.nio.channels.FileChannel",
                    DetectorType.FILE_CHANNEL_POSITION_RACE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "every thread seeks the shared channel with position(n) and then reads "
                            + "through read(ByteBuffer), relying on the seek, with nothing held. "
                            + "FileChannel serializes each call, not the pair, so another "
                            + "thread's call can land between them and the read starts where "
                            + "that call left the cursor - a probe read the wrong bytes about "
                            + "1,500 times in 40,000 this way",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_fileChannel_seekThenReadUnderItsOwnMonitor", JDK,
                    "java.nio.channels.FileChannel",
                    DetectorType.FILE_CHANNEL_POSITION_RACE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same seek-then-read on the same six threads, inside synchronized "
                            + "(channel). Every thread holds the monitor across both calls, so "
                            + "no other call can land between them; the same probe read nothing "
                            + "wrong this way. A finding here would report the fix as the bug"),

            new RecordingSubject("recorded_fileChannel_selfContainedReadsShared", JDK,
                    "java.nio.channels.FileChannel",
                    DetectorType.FILE_CHANNEL_POSITION_RACE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "every thread makes one cursor-advancing read(ByteBuffer) and seeks "
                            + "nothing. The channel runs one such call at a time, so each read is "
                            + "whole and each chunk is read once, and no thread relied on where "
                            + "the cursor was; the probe read 40,000 chunks this way, each "
                            + "exactly once. This was the firing row until #819"),

            new RecordingSubject("recorded_fileChannel_positionalReadsShared", JDK,
                    "java.nio.channels.FileChannel",
                    DetectorType.FILE_CHANNEL_POSITION_RACE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same sharing recorded through read(ByteBuffer, position), which takes "
                            + "an explicit offset and never consults the shared cursor. That is "
                            + "the overload the detector's own message recommends, and a "
                            + "finding on it would report the documented fix as the defect"),

            // --- WeakHashMapShared: the pair differs by a lock, exactly like the digest pair,
            //     on the JDK map whose javadoc says the class is not synchronized and names
            //     external synchronization as the fix. The keys are compile-time String
            //     constants, so the GC never clears a referent and the lazily-run expunge
            //     cannot restructure the table mid-row: the rows measure the sharing, not the
            //     reference queue.

            new RecordingSubject("recorded_weakHashMap_sharedAcrossThreads", JDK,
                    "java.util.WeakHashMap",
                    DetectorType.WEAK_HASH_MAP_SHARED, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "one WeakHashMap is recorded from six threads with nothing held. Its own "
                            + "javadoc says the class is not synchronized, and its GC-driven "
                            + "expunge mutates the table on every get and put, which is the "
                            + "hazard the detector names",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_weakHashMap_guardedByItsOwnMonitor", JDK,
                    "java.util.WeakHashMap",
                    DetectorType.WEAK_HASH_MAP_SHARED, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same map and the same six threads, with every access inside "
                            + "synchronized on the map itself - the external synchronization "
                            + "the javadoc asks for. Thread.holdsLock sees that with no agent "
                            + "attached, so the candidate lock set never empties and a finding "
                            + "here would report the fix as loudly as the bug"),

            // --- SharedCharsetCoder: the crypto pairs' confinement shape on the coder family.
            //     CharsetEncoder's class javadoc states the contract outright: "Instances of
            //     this class are not safe for use by multiple concurrent threads." The safe
            //     pattern the detector's own message leads with is a coder per thread, so the
            //     silent twin is confinement, exactly like the Mac pair.

            new RecordingSubject("recorded_charsetEncoder_sharedAcrossThreads", JDK,
                    "java.nio.charset.CharsetEncoder",
                    DetectorType.SHARED_CHARSET_CODER, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "one UTF-8 encoder is recorded from six threads with nothing held. Its "
                            + "javadoc says instances are not safe for use by multiple "
                            + "concurrent threads, and the state machine behind that sentence "
                            + "is advanced by every reset() and encode() the bodies make",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_charsetEncoder_encoderPerThread", JDK,
                    "java.nio.charset.CharsetEncoder",
                    DetectorType.SHARED_CHARSET_CODER, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "an encoder per thread, built from the same Charset and recorded the same "
                            + "number of times. No instance is ever recorded from a second "
                            + "thread, so the rule's first clause is never met; a detector "
                            + "keyed on the coder class rather than the instance would report "
                            + "six correct threads as a race"),

            // --- ExecutorShutdown: a protocol pair like the ResourceLeak rows, on the executor
            //     lifecycle. Ownership is declared, which is the detector's whole model:
            //     recordExecutorCreated means this scope owns the close, and the pair differs
            //     only in whether the declared owner ever performs it.

            new RecordingSubject("recorded_executor_neverShutDown", JDK,
                    "java.util.concurrent.ExecutorService",
                    DetectorType.EXECUTOR_SHUTDOWN, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "one declared-owned pool takes a real submission from every body and no "
                            + "shutdown is ever recorded. ExecutorService's javadoc says an "
                            + "unused executor should be shut down to allow reclamation of its "
                            + "resources; its non-daemon workers otherwise outlive the test, "
                            + "and the finding follows from the recorded lifecycle alone",
                    IssueSeverity.MEDIUM),

            new RecordingSubject("recorded_executor_shutdownAndAwaited", JDK,
                    "java.util.concurrent.ExecutorService",
                    DetectorType.EXECUTOR_SHUTDOWN, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "a fresh pool per body execution, declared, submitted to, shut down and "
                            + "awaited before the body returns - the full protocol the "
                            + "detector's own fix text prescribes, recorded call for call. "
                            + "Every tracked instance ends with both flags set, so the silence "
                            + "is the model clearing a completed lifecycle, not an absence of "
                            + "input"),

            // --- Timer: a lifecycle pair on the class the JDK documents as thread-safe whose
            //     one fragility is its single task-execution thread. The pair separates on
            //     recordTaskException alone: the detector's thread-death claim follows from
            //     that one recorded event and from nothing the scheduler did. The silent row
            //     records schedule, run and complete for one task on its own timer. Since #575
            //     starvation is a task falling due while another holds the timer thread, which one
            //     task cannot do, so no GC pause can break the silence; before it the row had to
            //     leave recordTaskRun out, because runs were judged against a 100 ms threshold.

            new RecordingSubject("recorded_timer_taskExceptionKillsThread", JDK,
                    "java.util.Timer",
                    DetectorType.TIMER, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a real TimerTask records its uncaught exception and then throws it, which "
                            + "really terminates the timer's single task-execution thread - the "
                            + "failure mode where every remaining task is cancelled with "
                            + "nothing reported. The body awaits the task before returning, so "
                            + "the record precedes analysis by construction",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_timer_tasksCompleteWithoutException", JDK,
                    "java.util.Timer",
                    DetectorType.TIMER, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same schedule-run-complete lifecycle on a second timer, with no "
                            + "exception recorded because none is thrown, and one task, which "
                            + "cannot fall due while another task holds the timer's thread. "
                            + "Neither thread death nor starvation can follow from these calls, "
                            + "so the silence is the model finding a completed lifecycle"),

            // --- Timer starvation (#616): the half of the detector the pair above never
            //     exercised. Both rows run the same two real tasks with the same records; they
            //     separate on whether the waiter's own scheduledExecutionTime falls inside the
            //     holder's recorded run, which each body arranges by construction.

            new RecordingSubject("recorded_timer_taskStarvedBehindAnother", JDK,
                    "java.util.Timer",
                    DetectorType.TIMER, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a real holder task schedules a waiter two milliseconds out and keeps the "
                            + "timer's single thread until the wall clock is past the waiter's own "
                            + "scheduledExecutionTime, so the waiter falls due while another task "
                            + "holds the thread - starvation observed from the tasks' instants, "
                            + "with no duration threshold",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_timer_slowTaskWithNothingDueBehindIt", JDK,
                    "java.util.Timer",
                    DetectorType.TIMER, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same slow holder and the same waiter with the same records, on a "
                            + "second timer, except the waiter is scheduled only after the holder "
                            + "recorded its completion, so it falls due after the run. A long run "
                            + "that nothing waited behind is not starvation"),

            // --- FutureIgnored: the purest protocol pair in the lane. The detector's whole
            //     model is one boolean per submitted Future - was it ever inspected - so the
            //     rows differ in exactly that call and nothing else.

            new RecordingSubject("recorded_future_submittedAndNeverInspected", JDK,
                    "java.util.concurrent.Future",
                    DetectorType.FUTURE_IGNORED, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "every body submits a real task and records the returned Future, and no "
                            + "body ever records an inspection. An exception thrown by such a "
                            + "task is captured in the Future and discarded with it, which is "
                            + "the silent-failure mode the detector exists for; the finding "
                            + "follows from the absent call, so no schedule can remove it",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_future_inspectedAfterSubmit", JDK,
                    "java.util.concurrent.Future",
                    DetectorType.FUTURE_IGNORED, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same submissions to the same pool, each followed by a recorded "
                            + "inspection and a real get(). Retrieval is the fix the detector's "
                            + "own message prescribes, and a finding here would report every "
                            + "correctly awaited task in existence"),

            // --- NotifyWithoutMonitor: the tightest pair the lane can hold. Both rows record
            //     the identical call on the identical monitor, and the only difference is
            //     whether the body is inside synchronized (monitor). The detector samples
            //     Thread.holdsLock at record time, so its own probe is the discriminator, and
            //     java.lang.Object states the contract: notify/notifyAll throw
            //     IllegalMonitorStateException "if the current thread is not the owner of this
            //     object's monitor". The loud row proves its own premise by really calling
            //     notifyAll once and letting the JVM throw.

            new RecordingSubject("recorded_notify_withoutHoldingTheMonitor", JDK,
                    "java.lang.Object",
                    DetectorType.NOTIFY_WITHOUT_MONITOR, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "every body declares a notifyAll on a monitor it does not hold, which "
                            + "Object's javadoc says throws IllegalMonitorStateException. The "
                            + "row does not merely assert that: it calls notifyAll for real "
                            + "once and records the exception the JVM throws, so the premise "
                            + "behind every finding is verified rather than stated",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_notify_holdingTheMonitor", JDK,
                    "java.lang.Object",
                    DetectorType.NOTIFY_WITHOUT_MONITOR, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same declaration on the same monitor from the same six threads, made "
                            + "inside synchronized (monitor) and followed by a real notifyAll "
                            + "that the JVM accepts. The legal call is the overwhelmingly "
                            + "common one, so a detector that reported it would fire on almost "
                            + "every wait/notify in existence"),

            // --- InterruptSwallowing: a caller-declares model, and the rows say so. Both
            //     bodies suffer a real InterruptedException - self-interrupt then sleep, which
            //     is deterministic rather than timed - and differ in the one boolean the
            //     detector reads. Its tier stays PROMPT for exactly that reason: the finding
            //     is only as good as the declaration behind it.

            new RecordingSubject("recorded_interruptedException_swallowed", JDK,
                    "java.lang.InterruptedException",
                    DetectorType.INTERRUPT_SWALLOWING, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a real InterruptedException is caught and the interrupt flag is left "
                            + "cleared, which is what the JDK does to it on throw. The "
                            + "cancellation signal is then unobservable to every layer above, "
                            + "and the finding follows from the recorded handling rather than "
                            + "from any interleaving",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_interruptedException_flagRestored", JDK,
                    "java.lang.InterruptedException",
                    DetectorType.INTERRUPT_SWALLOWING, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the identical catch on the identical exception, with "
                            + "Thread.currentThread().interrupt() called before the record - "
                            + "the fix the detector's own message prescribes. A finding here "
                            + "would report correctly propagated cancellation"),

            // --- StreamClosing: the ResourceLeak shape on file descriptors. Both rows open a
            //     real file-backed InputStream and differ only in whether the close is
            //     performed and recorded, in the thread that opened it.

            new RecordingSubject("recorded_inputStream_openedAndNeverClosed", JDK,
                    "java.io.InputStream",
                    DetectorType.STREAM_CLOSING, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "one real file-backed stream is recorded open for the run and no close is "
                            + "ever recorded, so it is still open when the run is analysed - "
                            + "the leaked file descriptor the detector exists for. One "
                            + "instance rather than one per body because the leak is the "
                            + "point and 240 of them would exhaust the runner rather than "
                            + "demonstrate anything",
                    IssueSeverity.MEDIUM),

            new RecordingSubject("recorded_inputStream_closedInTheOpeningThread", JDK,
                    "java.io.InputStream",
                    DetectorType.STREAM_CLOSING, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "a fresh stream per body execution, opened, read, closed and recorded "
                            + "closed by the thread that opened it. That clears both rules the "
                            + "detector applies - nothing left open, and no cross-thread close "
                            + "- so the silence is two decisions rather than an absence of "
                            + "calls"),

            // --- The blocking-inside-a-guard family. Three detectors share one shape: a
            //     blocking call is fine on its own and a hazard while something is held, so
            //     each pair moves the identical blocking record outside the region and changes
            //     nothing else. Holding a monitor, a ForkJoinTask and a CompletableFuture
            //     callback are three different things to be inside, and the model is the same.

            new RecordingSubject("recorded_blockingCall_insideAMonitor", JDK,
                    "java.lang.Object",
                    DetectorType.NESTED_MONITOR_LOCKOUT, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a blocking wait is recorded while a monitor is held, so the blocked thread "
                            + "keeps the monitor no other thread can now take. That is the "
                            + "lockout, and it follows from the order of the recorded calls",
                    IssueSeverity.CRITICAL),

            new RecordingSubject("recorded_blockingCall_afterReleasingTheMonitor", JDK,
                    "java.lang.Object",
                    DetectorType.NESTED_MONITOR_LOCKOUT, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the identical three calls with the release moved before the block, which is "
                            + "the fix and also the ordinary shape of correct code. A detector "
                            + "that reported it would flag every blocking call in a program that "
                            + "also uses monitors"),

            new RecordingSubject("recorded_blockingCall_insideAForkJoinTask", JDK,
                    "java.util.concurrent.ForkJoinTask",
                    DetectorType.FORK_JOIN_TASK_BLOCKING, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a blocking call is recorded between task entry and exit. A pool worker "
                            + "parked on something other than its own join starves the pool it "
                            + "belongs to, which is why ForkJoinPool has managedBlock at all",
                    IssueSeverity.MEDIUM),

            new RecordingSubject("recorded_blockingCall_afterLeavingTheForkJoinTask", JDK,
                    "java.util.concurrent.ForkJoinTask",
                    DetectorType.FORK_JOIN_TASK_BLOCKING, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same calls with the block moved after the exit, so no worker is parked "
                            + "while inside a task. Blocking on a plain thread is not a defect "
                            + "and reporting it would be noise on ordinary code"),

            new RecordingSubject("recorded_blockingCall_insideACompletableFutureCallback", JDK,
                    "java.util.concurrent.CompletableFuture",
                    DetectorType.COMPLETABLE_FUTURE_BLOCKING_CALLBACK, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a join is recorded inside a completion callback, which blocks the thread "
                            + "that is supposed to be running continuations and can stall every "
                            + "other stage sharing it. CompletableFuture is thread-safe and the "
                            + "caller is still wrong",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_blockingCall_afterTheCallbackReturned", JDK,
                    "java.util.concurrent.CompletableFuture",
                    DetectorType.COMPLETABLE_FUTURE_BLOCKING_CALLBACK, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the identical join recorded after the callback has returned, which is "
                            + "where a caller is supposed to wait. The pair separates on the "
                            + "region the call sits in and on nothing else"),

            // --- The lock-object family: two detectors that both ask what you are
            //     synchronizing on rather than what you do inside. Each pair swaps a globally
            //     shared instance for a private one and changes nothing else.

            new RecordingSubject("recorded_synchronized_onAnInternedLiteral", JDK,
                    "java.lang.String",
                    DetectorType.SYNCHRONIZED_ON_LITERAL, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the monitor is a string literal, and literals are interned per JVM, so "
                            + "unrelated code that happens to lock the same text shares this "
                            + "lock without either side knowing. String is immutable and "
                            + "thread-safe; what is wrong is using one as a monitor",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_synchronized_onAPrivateLockObject", JDK,
                    "java.lang.Object",
                    DetectorType.SYNCHRONIZED_ON_LITERAL, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same recorded acquisition on a private final Object, which is the "
                            + "documented lock idiom and cannot be reached by name from anywhere "
                            + "else. Reporting it would report the fix"),

            new RecordingSubject("recorded_lock_onABoxedInteger", JDK,
                    "java.lang.Integer",
                    DetectorType.BOXED_PRIMITIVE_LOCK, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the monitor is a boxed Integer, and Integer.valueOf caches small values, "
                            + "so two unrelated places boxing the same number get the same "
                            + "object. The sharing is invisible at the call site, which is what "
                            + "makes it worth reporting",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_lock_onAPrivateObject", JDK,
                    "java.lang.Object",
                    DetectorType.BOXED_PRIMITIVE_LOCK, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same acquisition recorded on a private Object with no cache behind it. "
                            + "Identical evidence apart from the identity of the lock, which is "
                            + "the whole of this detector's model"),

            new RecordingSubject("recorded_monitor_onAReentrantLockAlsoLocked", JDK,
                    "java.util.concurrent.locks.ReentrantLock",
                    DetectorType.INTRINSIC_MONITOR_ON_SYNCHRONIZER, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "every worker enters synchronized (lock) and then lock.lock() on one shared "
                            + "ReentrantLock, so a thread inside one excludes no thread inside the other. "
                            + "The lock is thread-safe; what is wrong is using it as a monitor",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_monitor_onAnObjectBesideTheLock", JDK,
                    "java.util.concurrent.locks.ReentrantLock",
                    DetectorType.INTRINSIC_MONITOR_ON_SYNCHRONIZER, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same two regions and the same two records, with a plain Object as the monitor. "
                            + "The pair separates on what the monitor belongs to"),

            new RecordingSubject("recorded_submit_aFullPoolDiscards", JDK,
                    "java.util.concurrent.ThreadPoolExecutor",
                    DetectorType.DISCARDED_TASK_FUTURE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "each worker fills a pool of one thread and one queue slot, submits a third task and "
                            + "waits for it. DiscardPolicy returns as if nothing had happened, so the future "
                            + "is incomplete after the pool has terminated",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_submit_aFullPoolRunsOnTheCaller", JDK,
                    "java.util.concurrent.ThreadPoolExecutor",
                    DetectorType.DISCARDED_TASK_FUTURE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same pool, submissions, records and wait, with CallerRunsPolicy: the submitting "
                            + "thread runs the third task. The pair separates on the rejection handler"),

            new RecordingSubject("recorded_serviceLoader_sharedByEveryThread", JDK,
                    "java.util.ServiceLoader",
                    DetectorType.SHARED_SERVICE_LOADER, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "every thread asks one ServiceLoader for its first provider. The loader finds and "
                            + "keeps providers in plain fields while it is asked, and its javadoc says "
                            + "instances are not safe for use by multiple threads",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_serviceLoader_onePerThread", JDK,
                    "java.util.ServiceLoader",
                    DetectorType.SHARED_SERVICE_LOADER, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same call and the same record, on a loader each body makes. The pair separates "
                            + "on whose loader it is"),

            new RecordingSubject("recorded_pool_unboundedQueueKeepsItAtCoreSize", JDK,
                    "java.util.concurrent.ThreadPoolExecutor",
                    DetectorType.UNREACHABLE_MAX_POOL_SIZE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "each worker gives a pool of 1 to 4 threads three tasks that hold their threads. Its "
                            + "LinkedBlockingQueue has no bound and refuses nothing, so two tasks wait and "
                            + "the pool stays at one thread",
                    IssueSeverity.MEDIUM),

            new RecordingSubject("recorded_pool_boundedQueueLetsItGrow", JDK,
                    "java.util.concurrent.ThreadPoolExecutor",
                    DetectorType.UNREACHABLE_MAX_POOL_SIZE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same pool, tasks and records on a queue with room for one task. The pair "
                            + "separates on the queue's bound"),

            new RecordingSubject("recorded_cleaner_actionSleepsOnItsThread", JDK,
                    "java.lang.ref.Cleaner",
                    DetectorType.BLOCKING_CLEANER_ACTION, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "an action that sleeps, run by the Cleaner after its object was collected. Every "
                            + "other action of that Cleaner waits for the sleep",
                    IssueSeverity.MEDIUM),

            new RecordingSubject("recorded_cleaner_actionSleepsOnTheCaller", JDK,
                    "java.lang.ref.Cleaner",
                    DetectorType.BLOCKING_CLEANER_ACTION, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same action and the same record, run by the caller through clean(). The pair "
                            + "separates on whose thread runs the action"),

            new RecordingSubject("recorded_files_bothThreadsWriteTheMissingFile", JDK,
                    "java.nio.file.Files",
                    DetectorType.FILE_CHECK_THEN_ACT, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "two threads find no file, wait for each other, and both write it in place. The "
                            + "second write rests on a check the first made stale",
                    IssueSeverity.MEDIUM),

            new RecordingSubject("recorded_files_oneLockOverCheckAndWrite", JDK,
                    "java.nio.file.Files",
                    DetectorType.FILE_CHECK_THEN_ACT, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same check, write and records under one lock. The second thread finds the file, "
                            + "so the pair separates on whether the check still held"),

            new RecordingSubject("recorded_concurrentHashMap_functionBlocks", JDK,
                    "java.util.concurrent.ConcurrentHashMap",
                    DetectorType.CONCURRENT_MAP_BLOCKING_COMPUTE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a remote call is recorded inside the function of computeIfAbsent, on a map every "
                            + "thread computes on. The map keeps the key's bin locked for it",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_concurrentHashMap_blocksBeforeTheCall", JDK,
                    "java.util.concurrent.ConcurrentHashMap",
                    DetectorType.CONCURRENT_MAP_BLOCKING_COMPUTE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same record on the same map, before the call. The pair separates on whether the "
                            + "map's own method is on the stack"),

            new RecordingSubject("recorded_completableFuture_completedUnderTheLock", JDK,
                    "java.util.concurrent.CompletableFuture",
                    DetectorType.COMPLETABLE_FUTURE_COMPLETE_UNDER_LOCK, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a real complete inside a synchronized block runs a thenAccept that records a remote "
                            + "call",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_completableFuture_completedAfterTheLock", JDK,
                    "java.util.concurrent.CompletableFuture",
                    DetectorType.COMPLETABLE_FUTURE_COMPLETE_UNDER_LOCK, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same records, after the block. The pair separates on whether the thread holds "
                            + "the lock it names"),

            new RecordingSubject("recorded_unmodifiableMap_readWhileItsMapChanges", JDK,
                    "java.util.Collections$UnmodifiableMap",
                    DetectorType.UNMODIFIABLE_VIEW_BACKING_MUTATION, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "every worker records a write of the HashMap and a read of the unmodifiable view of it",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_unmodifiableMap_readUnderTheMapsLock", JDK,
                    "java.util.Collections$UnmodifiableMap",
                    DetectorType.UNMODIFIABLE_VIEW_BACKING_MUTATION, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same records with the map's monitor held, which the detector asks for itself"),

            new RecordingSubject("recorded_contextClassLoader_leftByTheTask", JDK,
                    "java.lang.Thread",
                    DetectorType.THREAD_CONTEXT_CLASSLOADER_LEAK, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a recorded task sets the context class loader of the worker, which has it when the task "
                            + "is over",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_contextClassLoader_putBackByTheTask", JDK,
                    "java.lang.Thread",
                    DetectorType.THREAD_CONTEXT_CLASSLOADER_LEAK, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same records, with the old one put back before the task is over"),

            new RecordingSubject("recorded_cleanerAction_holdsItsObject", JDK,
                    "java.lang.ref.Cleaner",
                    DetectorType.CLEANER_SELF_REFERENCE_LEAK, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a recorded registration whose action is a lambda over the registered object",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_cleanerAction_holdsNothing", JDK,
                    "java.lang.ref.Cleaner",
                    DetectorType.CLEANER_SELF_REFERENCE_LEAK, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same record, with a lambda over the text instead of the object"),

            new RecordingSubject("recorded_sslEngine_wrappedOnManyThreads", JDK,
                    "javax.net.ssl.SSLEngine",
                    DetectorType.SHARED_SSL_ENGINE, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a recorded wrap of one engine on every worker",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_sslEngine_wrappedUnderItsMonitor", JDK,
                    "javax.net.ssl.SSLEngine",
                    DetectorType.SHARED_SSL_ENGINE, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same record, inside the monitor of the engine"),

            new RecordingSubject("recorded_lockSupport_parkedInsideAMonitor", JDK,
                    "java.util.concurrent.locks.LockSupport",
                    DetectorType.LOCK_SUPPORT_MISUSE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a recorded park, in the monitor it names",
                    IssueSeverity.MEDIUM),

            new RecordingSubject("recorded_lockSupport_parkedOutsideTheMonitor", JDK,
                    "java.util.concurrent.locks.LockSupport",
                    DetectorType.LOCK_SUPPORT_MISUSE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same record, naming a monitor the thread is not in"),

            new RecordingSubject("recorded_atomicReference_swapExpectsAnUnknownObject", JDK,
                    "java.util.concurrent.atomic.AtomicReference",
                    DetectorType.ATOMIC_REFERENCE_VALUE_IDENTITY_CAS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a recorded swap that a number boxed for the call lost",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_atomicReference_swapExpectsAKnownObject", JDK,
                    "java.util.concurrent.atomic.AtomicReference",
                    DetectorType.ATOMIC_REFERENCE_VALUE_IDENTITY_CAS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same record for an object that was read from the reference"),

            new RecordingSubject("recorded_classLoader_sharedAndNotRegistered", JDK,
                    "java.lang.ClassLoader",
                    DetectorType.NON_PARALLEL_CAPABLE_CLASSLOADER, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "recorded loads of all threads with a URLClassLoader subclass that did not register itself",
                    IssueSeverity.MEDIUM),

            new RecordingSubject("recorded_classLoader_sharedAndRegistered", JDK,
                    "java.lang.ClassLoader",
                    DetectorType.NON_PARALLEL_CAPABLE_CLASSLOADER, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same with a URLClassLoader, which is registered"),

            new RecordingSubject("recorded_shutdownHook_leftRegistered", JDK,
                    "java.lang.Runtime",
                    DetectorType.SHUTDOWN_HOOK_MISUSE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a recorded registration in each body, and no removal",
                    IssueSeverity.MEDIUM),

            new RecordingSubject("recorded_shutdownHook_removedAgain", JDK,
                    "java.lang.Runtime",
                    DetectorType.SHUTDOWN_HOOK_MISUSE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same with one"),

            // --- AtomicNonAtomicUpdate: each operation is atomic and the pair is not, which is
            //     the same shape as the ConcurrentMap check-then-act row one type down.

            new RecordingSubject("recorded_atomicInteger_getThenSet", JDK,
                    "java.util.concurrent.atomic.AtomicInteger",
                    DetectorType.ATOMIC_NON_ATOMIC_UPDATE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a get and a set are recorded as a read-modify-write from six threads. Each "
                            + "call is atomic and the sequence is not, so an update between them "
                            + "is overwritten and lost - the reason compareAndSet exists",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_atomicInteger_getThenCompareAndSet", JDK,
                    "java.util.concurrent.atomic.AtomicInteger",
                    DetectorType.ATOMIC_NON_ATOMIC_UPDATE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same read followed by a recorded compare-and-set, which is the atomic "
                            + "primitive the finding recommends. A detector that reported here "
                            + "would report the fix it prints"),

            // --- SpuriousWakeup: Object.wait's own javadoc says a wait may return without any
            //     notify and that callers must wait in a loop on a condition. The pair is that
            //     one bit.

            new RecordingSubject("recorded_wait_withoutALoop", JDK,
                    "java.lang.Object",
                    DetectorType.SPURIOUS_WAKEUP_HAZARD, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a wait is recorded as not guarded by a condition loop, which the javadoc "
                            + "says is wrong however the schedule behaves: a wait may return "
                            + "spuriously, and a caller that treats the return as the condition "
                            + "proceeds on a state that never held",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_wait_insideAConditionLoop", JDK,
                    "java.lang.Object",
                    DetectorType.SPURIOUS_WAKEUP_HAZARD, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same wait declared as sitting inside a while loop over its condition, "
                            + "which is the shape the javadoc prints. The pair separates on the "
                            + "one bit the detector reads"),

            // --- MdcContextLeak: diagnostic context that outlives its task. The pair differs by
            //     what the context map holds when the task ends, not by what it held at start.

            new RecordingSubject("recorded_mdc_keyLeftBehindAtTaskEnd", JDK,
                    "java.util.Map",
                    DetectorType.MDC_CONTEXT_LEAK, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the task starts with an empty diagnostic context and ends holding a key it "
                            + "put there. On a pooled thread that key is inherited by whatever "
                            + "task runs next, which is how one request's id ends up on another "
                            + "request's log lines",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_mdc_contextClearedBeforeTaskEnd", JDK,
                    "java.util.Map",
                    DetectorType.MDC_CONTEXT_LEAK, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same task ending with exactly the context it began with, which is what "
                            + "a correct filter guarantees in its finally block. Nothing crosses "
                            + "the task boundary, so there is nothing to inherit"),

            // --- The wait/notify protocol family. Three detectors read the same monitor idiom
            //     from three angles - how long you wait, whether anyone was waiting, and
            //     whether a stamp was validated - and each pair changes one call.

            new RecordingSubject("recorded_wait_withNoTimeout", JDK,
                    "java.lang.Object",
                    DetectorType.WAIT_TIMEOUT, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "an untimed wait is recorded, which parks the thread until some other "
                            + "thread chooses to notify it. If that notify is lost or never "
                            + "sent the thread waits forever, and the difference between a "
                            + "wedged process and a slow one is whether a timeout was passed",
                    IssueSeverity.CRITICAL),

            new RecordingSubject("recorded_wait_withATimeoutAndANotify", JDK,
                    "java.lang.Object",
                    DetectorType.WAIT_TIMEOUT, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same wait declared with a bound, followed by a recorded notifyAll. A "
                            + "bounded wait recovers on its own, so reporting it would report "
                            + "the defensive version of the same code"),

            new RecordingSubject("recorded_notify_withNobodyWaiting", JDK,
                    "java.lang.Object",
                    DetectorType.MISSED_SIGNAL, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a notify is recorded on a monitor no thread is waiting on, and a wait "
                            + "recorded on it afterwards ends with no notify in between. A signal "
                            + "delivered before the waiter arrives is not queued - it is simply "
                            + "lost - and the wait that follows blocks for a notification that "
                            + "has already been and gone",
                    IssueSeverity.CRITICAL),

            new RecordingSubject("recorded_notify_afterAWaiterArrived", JDK,
                    "java.lang.Object",
                    DetectorType.MISSED_SIGNAL, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same three calls on a monitor with the wait recorded first, so the "
                            + "notify reaches it before the wakeup, which is the whole handshake. "
                            + "The pair separates on whether the wait received a notify, not on "
                            + "how the threads were scheduled: each execution has its own monitor"),

            new RecordingSubject("recorded_missedSignal_repeatedIfCheck", JDK,
                    "java.lang.Object",
                    DetectorType.MISSED_SIGNAL, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a notify is lost, then an if (!ready) wait times out and the body goes on; "
                            + "a later check finds the predicate still false and nothing waits "
                            + "again. Recorded predicate checks do not make a loop: since #656 a "
                            + "wait is confirmed as guarded only by the waiter's next events in "
                            + "the same round, and an unsatisfied check with no wait after it is "
                            + "not one",
                    IssueSeverity.CRITICAL),

            new RecordingSubject("recorded_missedSignal_whileLoopRecheck", JDK,
                    "java.lang.Object",
                    DetectorType.MISSED_SIGNAL, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same lost notify and timed wait inside while (!ready), with the "
                            + "predicate re-checked right after the wakeup and found satisfied, so "
                            + "the loop exits. The halves call the same detector methods and "
                            + "differ only in whether the check after the wakeup is satisfied"),

            new RecordingSubject("recorded_missedSignal_markedIfThenSatisfiedCheck", JDK,
                    "java.lang.Object",
                    DetectorType.MISSED_SIGNAL, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "on a monitor whose loops are marked, a notify is lost, then an if (!ready) "
                            + "wait times out and a later check finds ready true. Unmarked, that "
                            + "check read as the loop exiting (#656); with recordLoopStart and "
                            + "recordLoopEnd around the monitor's real loop, a wait outside every "
                            + "mark is an if's (#669)",
                    IssueSeverity.CRITICAL),

            new RecordingSubject("recorded_missedSignal_markedConsecutiveIfs", JDK,
                    "java.lang.Object",
                    DetectorType.MISSED_SIGNAL, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same marked monitor and lost notify, then two consecutive if (!ready) "
                            + "waits and a later check that still finds ready false. Unmarked, the "
                            + "second wait read as a back-edge and the check as a poll giving up "
                            + "(#656); outside every marked loop neither wait is a loop's (#669)",
                    IssueSeverity.CRITICAL),

            new RecordingSubject("recorded_missedSignal_markedWhileLoop", JDK,
                    "java.lang.Object",
                    DetectorType.MISSED_SIGNAL, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same marked monitor and lost notify, with the wait inside a marked "
                            + "while (!ready) loop that re-checks after the wakeup and exits. All "
                            + "three rows make the same calls; the marks carry the back-edge (#669)"),

            new RecordingSubject("recorded_optimisticRead_usedWithoutValidating", JDK,
                    "java.util.concurrent.locks.StampedLock",
                    DetectorType.OPTIMISTIC_READ_VALIDATION, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "data is read under an optimistic stamp and used with no validate() at "
                            + "all. StampedLock's optimistic mode is documented as valid only "
                            + "when validate() confirms it, so the value may be one a writer was "
                            + "changing, and nothing checked",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_optimisticRead_validatedBeforeUse", JDK,
                    "java.util.concurrent.locks.StampedLock",
                    DetectorType.OPTIMISTIC_READ_VALIDATION, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same read validated before use, which is the protocol the class "
                            + "documents. The pair differs by the validate() call, which is the "
                            + "defect itself; a validation that fails and falls back to the read "
                            + "lock is the same protocol and is silent too"),

            // --- LockUpgradeDeadlock: a read lock is not upgradable, and the pair differs by
            //     whether the read is released before the write is attempted.

            new RecordingSubject("recorded_readLock_upgradedWithoutReleasing", JDK,
                    "java.util.concurrent.locks.ReentrantReadWriteLock",
                    DetectorType.LOCK_UPGRADE_DEADLOCK, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a thread holding the read lock attempts the write lock without releasing "
                            + "it. ReentrantReadWriteLock does not support upgrading, and the "
                            + "write acquisition waits for readers that include the caller "
                            + "itself, which is a deadlock the caller cannot be woken from",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_readLock_releasedBeforeWriting", JDK,
                    "java.util.concurrent.locks.ReentrantReadWriteLock",
                    DetectorType.LOCK_UPGRADE_DEADLOCK, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same two acquisitions with the read release between them, which is "
                            + "the documented way to move from reading to writing. A finding "
                            + "here would report every correct read-then-write there is"),

            // --- ScopedValue: a get outside any binding, against one inside. The detector
            //     tracks the binding as a region the same way the blocking-call family does.

            new RecordingSubject("recorded_scopedValue_readOutsideItsBinding", JDK,
                    "java.lang.ScopedValue",
                    DetectorType.SCOPED_VALUE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a value is read on a thread that never entered a binding for it. A scoped "
                            + "value is only defined inside the dynamic scope that bound it, so "
                            + "the read outside one is either an exception or a stale value "
                            + "from somewhere the caller did not mean",
                    IssueSeverity.CRITICAL),

            new RecordingSubject("recorded_scopedValue_readInsideItsBinding", JDK,
                    "java.lang.ScopedValue",
                    DetectorType.SCOPED_VALUE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same read between a recorded binding entry and its exit, which is the "
                            + "only place the value is defined. The pair separates on the "
                            + "region the read sits in"),

            // --- StatefulLambda: the lambda is the subject, and sharing one that mutates its
            //     captured state is the defect. Confinement is the fix, as with the Mac pair.

            new RecordingSubject("recorded_lambda_sharedAndMutatingItsCapture", JDK,
                    "java.lang.Runnable",
                    DetectorType.STATEFUL_LAMBDA, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "one lambda instance is executed by six threads and records a mutation of "
                            + "the state it captured. A lambda that keeps state is an object "
                            + "with a field, and sharing it across threads races on that field "
                            + "exactly as sharing any other mutable object would",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_lambda_confinedToItsOwnThread", JDK,
                    "java.lang.Runnable",
                    DetectorType.STATEFUL_LAMBDA, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "a lambda per thread, executed and mutated the same number of times. No "
                            + "instance is ever executed by a second thread, so a stateful "
                            + "lambda that never escapes is not a hazard and must not read as "
                            + "one"),

            // --- SystemPropertyMutation: system properties are process-global, so the pair
            //     separates on whether two threads write the same key.

            new RecordingSubject("recorded_systemProperty_mutatedByEveryThread", JDK,
                    "java.lang.System",
                    DetectorType.SYSTEM_PROPERTY_MUTATION, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "six threads write one process-global key. The properties table is "
                            + "synchronized so nothing corrupts, and that is the point: the "
                            + "race is over which value the rest of the process reads, and it "
                            + "reaches every library in the JVM rather than just the caller",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_systemProperty_mutatedOnAPrivateKey", JDK,
                    "java.lang.System",
                    DetectorType.SYSTEM_PROPERTY_MUTATION, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same number of writes to a key private to each thread. Nothing "
                            + "contends, so what remains is a single-threaded mutation, which "
                            + "this detector deliberately does not report"),

            new RecordingSubject("recorded_systemProperty_mutatedByEveryThreadUnderThePropertiesMonitor", JDK,
                    "java.lang.System",
                    DetectorType.SYSTEM_PROPERTY_MUTATION, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the firing row's six writers of one process-global key, each holding the "
                            + "properties table's own monitor. The writes take turns, which is "
                            + "how a set-and-restore shares a global property correctly, so the "
                            + "one thing left is the hygiene note the detector gives any mutation"),

            // --- WeakReferenceRace: the referent can be collected between a null check and a
            //     use, and the pair differs by whether anything keeps it reachable.

            new RecordingSubject("recorded_weakReference_dereferencedAfterClearing", JDK,
                    "java.lang.ref.WeakReference",
                    DetectorType.WEAK_REFERENCE_RACE, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a get on a weak reference is recorded as having returned null where the "
                            + "caller expected a referent. Nothing about the reference is "
                            + "wrong; what is wrong is code that checks a weak reference and "
                            + "then uses it as if the collector had agreed to wait",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_weakReference_readWithAStrongReferent", JDK,
                    "java.lang.ref.WeakReference",
                    DetectorType.WEAK_REFERENCE_RACE, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same recorded read of a reference whose referent is held strongly for "
                            + "the run, so it cannot be cleared and the read cannot come back "
                            + "empty. That is the pattern that makes weak references safe to "
                            + "use, and reporting it would report the fix"),

            // --- VolatileArray: volatile on an array reference publishes the reference and
            //     nothing about the elements, which is the most-repeated misreading of the
            //     keyword. The pair separates on whether the array is shared at all.

            new RecordingSubject("recorded_volatileArray_elementsWrittenByEveryThread", JDK,
                    "java.lang.Object",
                    DetectorType.VOLATILE_ARRAY, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "one array has its elements written by six threads. Declaring the field "
                            + "volatile publishes the array reference and gives the element "
                            + "writes no ordering or visibility at all, which is why this looks "
                            + "safe in review and is not",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_volatileArray_confinedToOneThread", JDK,
                    "java.lang.Object",
                    DetectorType.VOLATILE_ARRAY, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "an array per thread, written the same number of times. No element is ever "
                            + "reached by a second thread, so there is nothing for the missing "
                            + "ordering to be missing between"),

            // --- The CompletableFuture lifecycle family: two VERDICT-tier detectors that ask
            //     what happened to a future after it was created. Each pair creates one the
            //     same way and differs in what the body records afterwards.

            new RecordingSubject("recorded_completableFuture_failedWithNoHandler", JDK,
                    "java.util.concurrent.CompletableFuture",
                    DetectorType.COMPLETABLE_FUTURE_EXCEPTIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a future completes exceptionally and no handler is ever recorded for it. "
                            + "The exception is then held inside the future and discarded with "
                            + "it, so the failure is invisible to the code that asked for the "
                            + "work - the same silent-loss shape as an ignored Future",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_completableFuture_failureHandled", JDK,
                    "java.util.concurrent.CompletableFuture",
                    DetectorType.COMPLETABLE_FUTURE_EXCEPTIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the identical failure with a recorded handler before the completion, which "
                            + "is what exceptionally and handle exist for. The pair separates "
                            + "on whether anybody dealt with the exception"),

            new RecordingSubject("recorded_completableFuture_neverCompleted", JDK,
                    "java.util.concurrent.CompletableFuture",
                    DetectorType.COMPLETABLE_FUTURE_COMPLETION_LEAKS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a future is created and no completion is ever recorded, so anything "
                            + "waiting on it waits for a result that is not coming. A "
                            + "manually-completed future whose completing path is missed is a "
                            + "hang, not an error, which is why it is worth a detector",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_completableFuture_completedBeforeTheBodyReturned", JDK,
                    "java.util.concurrent.CompletableFuture",
                    DetectorType.COMPLETABLE_FUTURE_COMPLETION_LEAKS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same creation with its completion recorded before the body returns, so "
                            + "every tracked future ends the run completed. The outcome follows "
                            + "from the calls rather than from when a pool got round to it"),

            // --- UnboundedQueue: the capacity is the whole model, and it is a parameter rather
            //     than something the detector has to infer.

            new RecordingSubject("recorded_blockingQueue_createdUnbounded", JDK,
                    "java.util.concurrent.LinkedBlockingQueue",
                    DetectorType.UNBOUNDED_QUEUE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a queue is declared with no capacity bound. The class is thread-safe and "
                            + "that is not the hazard: an unbounded queue converts a producer "
                            + "that outruns its consumer from backpressure into heap growth, "
                            + "and the failure arrives much later as an OutOfMemoryError",
                    IssueSeverity.MEDIUM),

            new RecordingSubject("recorded_blockingQueue_createdWithACapacity", JDK,
                    "java.util.concurrent.ArrayBlockingQueue",
                    DetectorType.UNBOUNDED_QUEUE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same declaration with a bound, plus recorded enqueues and dequeues. A "
                            + "bounded queue blocks the producer instead of growing, which is "
                            + "the fix, and reporting it would report every correctly sized "
                            + "queue in a program"),

            // --- CopyOnWriteCollections: the class is thread-safe and the question is whether
            //     the workload suits it, so the pair is the same collection type under two
            //     read/write mixes.

            new RecordingSubject("recorded_copyOnWrite_underAWriteHeavyWorkload", JDK,
                    "java.util.concurrent.CopyOnWriteArrayList",
                    DetectorType.COPY_ON_WRITE_COLLECTIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "writes dominate the recorded operations on a copy-on-write list. Every "
                            + "write copies the whole backing array, so the cost is quadratic "
                            + "in a workload like this - correct, and the wrong data structure, "
                            + "which is exactly what an advisory detector is for",
                    IssueSeverity.MEDIUM),

            new RecordingSubject("recorded_copyOnWrite_underAReadHeavyWorkload", JDK,
                    "java.util.concurrent.CopyOnWriteArrayList",
                    DetectorType.COPY_ON_WRITE_COLLECTIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same class recorded under the mix it was designed for, many reads to "
                            + "one write. The pair separates on the workload and not on the "
                            + "type, which is the only way to test a model whose subject is "
                            + "correct by construction"),

            // --- ParallelStreams: a stateful operation in a parallel pipeline. The stream is
            //     the same either way; what changes is what the lambda does.

            new RecordingSubject("recorded_parallelStream_withAStatefulOperation", JDK,
                    "java.util.stream.Stream",
                    DetectorType.PARALLEL_STREAMS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a parallel pipeline records a stateful operation. The stream contract asks "
                            + "for non-interfering, stateless lambdas precisely because the "
                            + "framework may run them on any thread in any order, so a "
                            + "stateful one races on state the pipeline never promised to guard",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_parallelStream_withStatelessOperations", JDK,
                    "java.util.stream.Stream",
                    DetectorType.PARALLEL_STREAMS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same parallel pipeline recorded with a stateless operation, which is "
                            + "what the contract asks for and what almost every correct "
                            + "parallel stream does"),

            // --- ThreadLocalLeaks: set without remove. On a pooled thread the value outlives
            //     the task, which is the same hazard as the MDC pair one type down.

            new RecordingSubject("recorded_threadLocal_initialisedAndNeverCleaned", JDK,
                    "java.lang.ThreadLocal",
                    DetectorType.THREAD_LOCAL_LEAKS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a thread-local is initialised and no cleanup is ever recorded. The value "
                            + "then lives as long as the thread does, which on a pooled thread "
                            + "means forever, and it keeps its whole reference graph alive with "
                            + "it",
                    IssueSeverity.MEDIUM),

            new RecordingSubject("recorded_threadLocal_cleanedUpAfterUse", JDK,
                    "java.lang.ThreadLocal",
                    DetectorType.THREAD_LOCAL_LEAKS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same initialisation with a recorded cleanup behind it, which is the "
                            + "remove() in a finally block that every correct use has. The "
                            + "pair separates on that one call"),

            // --- DoubleCheckedLocking: the pattern is declared rather than inferred, and the
            //     rows differ in the volatile flag alone - the single bit that decides whether
            //     the idiom is correct.

            new RecordingSubject("recorded_doubleCheckedLocking_withoutVolatile", JDK,
                    "java.lang.Object",
                    DetectorType.DOUBLE_CHECKED_LOCKING, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the classic broken singleton: both checks, inside synchronized, on a "
                            + "non-volatile field. Without volatile another thread can see the "
                            + "reference before the constructor's writes, so it hands out a "
                            + "partially built object - the reason the idiom needed fixing",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_doubleCheckedLocking_withVolatile", JDK,
                    "java.lang.Object",
                    DetectorType.DOUBLE_CHECKED_LOCKING, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the identical declaration with the field volatile, which is the documented "
                            + "fix and correct since Java 5. Four flags, one of them flipped, "
                            + "and nothing else differs"),

            // --- SynchronizedNonFinal: locking on a field that can be reassigned means two
            //     threads can hold different monitors while believing they are excluded.

            new RecordingSubject("recorded_synchronized_onAReassignableLock", JDK,
                    "java.lang.Object",
                    DetectorType.SYNCHRONIZED_NON_FINAL, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the monitor is a fresh object each time on one shared owner, which is "
                            + "what locking on a non-final field looks like once somebody "
                            + "reassigns it. Two threads then synchronize on different objects "
                            + "and exclude nobody, while the code reads as guarded",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_synchronized_onAFinalLock", JDK,
                    "java.lang.Object",
                    DetectorType.SYNCHRONIZED_NON_FINAL, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same recorded acquisition on one final lock object for the run, which "
                            + "is the idiom every guide prints. The pair separates on whether "
                            + "the monitor identity is stable"),

            // --- FinalFieldMutation: reflection past final. The silent row records reads of a
            //     field that is never mutated, so the detector sees traffic and decides.

            new RecordingSubject("recorded_finalField_mutatedReflectively", JDK,
                    "java.lang.reflect.Field",
                    DetectorType.FINAL_FIELD_MUTATION, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a final field is recorded as mutated. Final fields carry a freeze "
                            + "guarantee that the memory model relies on, and writing one after "
                            + "construction voids it: other threads may keep observing the old "
                            + "value indefinitely, with no synchronization able to repair it",
                    IssueSeverity.CRITICAL),

            new RecordingSubject("recorded_finalField_onlyRead", JDK,
                    "java.lang.reflect.Field",
                    DetectorType.FINAL_FIELD_MUTATION, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same field read by every thread and never written, which is what final "
                            + "fields are for and is safe without any synchronization at all. "
                            + "The detector sees the traffic and reports nothing, which is the "
                            + "decision the row is testing"),

            // --- PublicLockExposure: synchronizing on an object your API also hands out means
            //     any caller can take your lock. The pair differs by whether the published
            //     object is the one being locked.

            new RecordingSubject("recorded_lock_publishedThroughTheApi", JDK,
                    "java.lang.Object",
                    DetectorType.PUBLIC_LOCK_EXPOSURE, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the object being synchronized on is also handed out by an accessor. Any "
                            + "caller can then hold your lock for as long as it likes, and "
                            + "neither side can see the other's locking in review",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_lock_keptPrivate", JDK,
                    "java.lang.Object",
                    DetectorType.PUBLIC_LOCK_EXPOSURE, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same two calls with the published object being a value the class "
                            + "returns rather than the monitor it holds. Publishing something "
                            + "is not the defect; publishing the thing you lock on is"),

            // --- The synchronizer family. Four java.util.concurrent coordinators whose
            //     detectors all ask the same question - did the protocol complete, or did it
            //     end in the state the class documents as terminal - so each pair records a
            //     completed cycle against an abandoned one.

            new RecordingSubject("recorded_cyclicBarrier_awaitedWhileBroken", JDK,
                    "java.util.concurrent.CyclicBarrier",
                    DetectorType.CYCLIC_BARRIER, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "every party awaits a barrier that a timed-out await broke and nobody reset, "
                            + "catches BrokenBarrierException and awaits it again, so the retry "
                            + "fails at once too. The detector asks the barrier's isBroken() at "
                            + "each await and reports the party coming back to a barrier it "
                            + "already saw broken with no reset in between (#665); a recorded "
                            + "break on its own is not the finding, because breaking a barrier is "
                            + "how its parties are cancelled (#584)",
                    IssueSeverity.CRITICAL),

            new RecordingSubject("recorded_cyclicBarrier_awaitedAgainNextRound", JDK,
                    "java.util.concurrent.CyclicBarrier",
                    DetectorType.CYCLIC_BARRIER, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "every body awaits the shared broken barrier once, catches "
                            + "BrokenBarrierException and leaves; the reuse is the next round's "
                            + "body doing the same with no reset in between. Each body is a fresh "
                            + "virtual thread, so no thread ever comes back: the party that does "
                            + "is the runner's worker slot, which the detector keys parties on "
                            + "for virtual threads (#693). cancelledAndDropped makes the same "
                            + "three calls on a barrier that does not outlive the body and stays "
                            + "silent",
                    IssueSeverity.CRITICAL),

            new RecordingSubject("recorded_cyclicBarrier_completedItsCycle", JDK,
                    "java.util.concurrent.CyclicBarrier",
                    DetectorType.CYCLIC_BARRIER, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same barrier recorded through a whole cycle - arrival, await, "
                            + "completion - and never broken. That is the ordinary use, and it "
                            + "is what the harness itself does on every round"),

            new RecordingSubject("recorded_cyclicBarrier_resetAfterABreak", JDK,
                    "java.util.concurrent.CyclicBarrier",
                    DetectorType.CYCLIC_BARRIER, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "a party awaits a barrier a timed-out await broke, catches "
                            + "BrokenBarrierException and calls reset(), which is the reuse "
                            + "report's own fix. The await really found the barrier broken; the "
                            + "recorded reset recovers it, and the barrier is whole for the next "
                            + "body (#662)"),

            new RecordingSubject("recorded_cyclicBarrier_cancelledAndDropped", JDK,
                    "java.util.concurrent.CyclicBarrier",
                    DetectorType.CYCLIC_BARRIER, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the loud row's calls on a barrier broken to cancel its parties: the late "
                            + "party awaits it once, catches BrokenBarrierException and drops it "
                            + "with no reset. That is correct cancellation, and one arrival at a "
                            + "broken barrier is not reuse (#665)"),

            new RecordingSubject("recorded_cyclicBarrier_partyLeftShortUntimed", JDK,
                    "java.util.concurrent.CyclicBarrier",
                    DetectorType.CYCLIC_BARRIER, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "one party of a two-party barrier parks in an untimed await() nobody else "
                            + "joins, so it is still parked at analysis with no way to leave. The "
                            + "detector reads the recording thread's state and the frame under "
                            + "CyclicBarrier.dowait, not the barrier (#631)",
                    IssueSeverity.CRITICAL),

            new RecordingSubject("recorded_cyclicBarrier_partyLeftShortTimed", JDK,
                    "java.util.concurrent.CyclicBarrier",
                    DetectorType.CYCLIC_BARRIER, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same shortfall with the party in await(timeout, unit): still parked "
                            + "at analysis, but a bounded wait ends by itself and breaks the "
                            + "barrier for every party, which is the stranded report's own fix "
                            + "(#631)"),

            new RecordingSubject("recorded_reentrantLock_holdLeftTaken", JDK,
                    "java.util.concurrent.locks.ReentrantLock",
                    DetectorType.REENTRANT_LOCK, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a worker re-enters the lock and releases it once, so a hold is still taken "
                            + "when the bodies are done and every later lock() would park for "
                            + "good. The recorded acquire and release pair balances; the lock "
                            + "itself is the evidence. A recorded tryLock timeout is no longer "
                            + "this row, because backing off on one is correct (#589)",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_reentrantLock_acquiredAndReleased", JDK,
                    "java.util.concurrent.locks.ReentrantLock",
                    DetectorType.REENTRANT_LOCK, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "a second lock taken with lock() and released by every thread, contended "
                            + "but never left held and with no timeout recorded, which is what "
                            + "most locks in most programs do"),

            new RecordingSubject("recorded_phaser_terminated", JDK,
                    "java.util.concurrent.Phaser",
                    DetectorType.PHASER, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a party arrives at a phaser whose only party already arrived and "
                            + "deregistered. That terminated it, so the arrival returns a "
                            + "negative phase rather than blocking, and the party is silently no "
                            + "longer synchronizing with anyone. Since #587 termination alone is "
                            + "not the finding; the late arrival is",
                    IssueSeverity.CRITICAL),

            new RecordingSubject("recorded_phaser_advancedThroughItsPhase", JDK,
                    "java.util.concurrent.Phaser",
                    DetectorType.PHASER, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "a phaser's one party arriving and completing a phase, which is the cycle "
                            + "it exists for. The pair separates on whether a party arrived "
                            + "after the party count had already reached zero"),

            new RecordingSubject("recorded_exchanger_leftWithNoPartner", JDK,
                    "java.util.concurrent.Exchanger",
                    DetectorType.EXCHANGER, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "an exchange is recorded as entered and nothing ever ends it: no completion, "
                            + "no timeout, no interrupt. An Exchanger needs exactly two threads to "
                            + "meet, and the one that arrived is still inside exchange() waiting "
                            + "for a partner that is not coming. A recorded timeout is no longer "
                            + "this row, because a timed exchange that handles it has left (#585)",
                    IssueSeverity.CRITICAL),
            new RecordingSubject("recorded_exchanger_exchangedNothing", JDK,
                    "java.util.concurrent.Exchanger",
                    DetectorType.EXCHANGER, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the rendezvous completes with a null payload, which the JDK permits: "
                            + "exchange(null) is legal and a payload-free handoff is how an "
                            + "Exchanger is used as a pure rendezvous, where the meeting is the "
                            + "synchronisation and what crossed is nobody's business. This row "
                            + "used to be MUST_FIRE on a rationale that described the mechanism "
                            + "without arguing it was a defect (#521)"),

            new RecordingSubject("recorded_exchanger_exchangedAPayload", JDK,
                    "java.util.concurrent.Exchanger",
                    DetectorType.EXCHANGER, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same rendezvous recorded start to finish with a real payload. With "
                            + "the null row now silent too, both payload shapes are correct and "
                            + "the pair separates on how the threads met rather than on what "
                            + "crossed, which is the axis the detector actually models"),

            new RecordingSubject("recorded_condition_awaitedWithNoSignal", JDK,
                    "java.util.concurrent.locks.Condition",
                    DetectorType.CONDITION_VARIABLES, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a consumer parks in await() on a condition registered with its lock and "
                            + "its predicate, and threads put work on its queue and then signal a "
                            + "different condition. At analysis the lock's wait queue shows the "
                            + "waiter still parked while its predicate holds, with no thread "
                            + "queued on the lock (#592, #618, #661)",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_condition_consumerIdleOnAnEmptyQueue", JDK,
                    "java.util.concurrent.locks.Condition",
                    DetectorType.CONDITION_VARIABLES, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same consumer registered the same way, parked on a queue nobody puts "
                            + "work on while threads signal a different condition. Parked with its "
                            + "predicate false is an idle consumer, which is correct code (#643); "
                            + "the pair separates on whether the work the waiter waits for arrived "
                            + "(#661)"),

            new RecordingSubject("recorded_condition_awaitedAndSignalled", JDK,
                    "java.util.concurrent.locks.Condition",
                    DetectorType.CONDITION_VARIABLES, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same waiter on a condition registered with its lock, correctly signalled "
                            + "and joined before analysis, so the lock shows no thread parked "
                            + "(#592, #618)"),

            // --- The value-lifecycle family: three detectors that ask whether a value was
            //     produced before it was consumed. Each silent row uses a key unique to its
            //     invocation, because the detectors accumulate across the whole run and a
            //     shared key would let one body's calls answer for another's.

            new RecordingSubject("recorded_aba_premiseReadBeforeAnotherThreadsToggle", JDK,
                    "java.util.concurrent.atomic.AtomicReference",
                    DetectorType.ABA_PROBLEM, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a thread reads A from an AtomicReference, another thread swings it A to B "
                            + "and back to A, and the first thread's compareAndSet(A, C) then "
                            + "succeeds. A compare-and-set that only checks the value cannot "
                            + "tell that state from one that never moved, so it succeeds on a "
                            + "stale premise - the hazard that stamped and marked references "
                            + "exist to close",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_aba_premiseReadAfterAnotherThreadsToggle", JDK,
                    "java.util.concurrent.atomic.AtomicReference",
                    DetectorType.ABA_PROBLEM, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same toggle and the same compareAndSet(A, C), but the read it expects "
                            + "is taken after the toggle finished, so the premise is fresh. The "
                            + "value still went A to B to A; the pair separates on whether a "
                            + "compare-and-set held a read from before it"),

            new RecordingSubject("recorded_stableValue_readBeforeItWasSet", JDK,
                    "java.lang.Object",
                    DetectorType.STABLE_VALUE_MISUSE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a read is recorded against a stable value nothing has set. A "
                            + "write-once holder read before its write hands back the "
                            + "uninitialised state, and because the holder is meant to be set "
                            + "exactly once there is no later correction",
                    IssueSeverity.CRITICAL),

            new RecordingSubject("recorded_stableValue_setBeforeItWasRead", JDK,
                    "java.lang.Object",
                    DetectorType.STABLE_VALUE_MISUSE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same read with its set recorded first, on a name unique to this "
                            + "invocation so no other body's calls can satisfy it. Set then "
                            + "read is the entire contract of a write-once holder"),

            new RecordingSubject("recorded_varHandle_plainGetThenPlainSet", JDK,
                    "java.lang.invoke.VarHandle",
                    DetectorType.VAR_HANDLE_NON_ATOMIC_UPDATE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a plain get and a plain set are recorded as one read-modify-write. "
                            + "VarHandle gives the caller the ordering they ask for and plain "
                            + "mode asks for none, so the pair is neither atomic nor ordered - "
                            + "the same lost update as the AtomicInteger row, one level down",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_varHandle_volatileGetThenAtomicUpdate", JDK,
                    "java.lang.invoke.VarHandle",
                    DetectorType.VAR_HANDLE_NON_ATOMIC_UPDATE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same read-modify-write expressed as a volatile read and a recorded "
                            + "atomic update, which is what the class provides "
                            + "compareAndSet and getAndAdd for. The pair separates on the "
                            + "access mode the caller chose"),

            new RecordingSubject("recorded_varHandle_plainGetThenPlainSetUnderTheReceiversMonitor", JDK,
                    "java.lang.invoke.VarHandle",
                    DetectorType.VAR_HANDLE_NON_ATOMIC_UPDATE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the plain get and plain set of the firing row on the same handle and "
                            + "receiver, with every thread holding the receiver's monitor across "
                            + "both. The threads take turns, so no write can land between a read "
                            + "and its write, and the monitor orders what plain mode does not"),

            // --- The thread-lifecycle family. Four detectors that watch what happens to a
            //     thread rather than to shared data: was it joined, did anyone hear it die, will
            //     it hold the JVM open, and was it built with the hygiene a pool needs.

            new RecordingSubject("recorded_thread_startedAndNeverJoined", JDK,
                    "java.lang.Thread",
                    DetectorType.THREAD_LEAKS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a thread is started and its end is never recorded, so it is still running "
                            + "when the run is analysed. A test that leaks a thread per "
                            + "execution leaks them by the hundred, and each one holds "
                            + "everything it referenced",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_thread_startedAndJoined", JDK,
                    "java.lang.Thread",
                    DetectorType.THREAD_LEAKS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same thread started, joined and recorded as ended before the body "
                            + "returns. The join makes the outcome structural rather than a bet "
                            + "on the thread finishing in time"),

            new RecordingSubject("recorded_thread_diedWithNoHandler", JDK,
                    "java.lang.Thread",
                    DetectorType.UNCAUGHT_EXCEPTION_HANDLER, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a thread with no uncaught-exception handler is recorded as dying from one. "
                            + "The default handler prints to stderr and the thread disappears, "
                            + "so in a build log the work simply stops happening with nothing "
                            + "failing",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_thread_diedWithAHandlerInstalled", JDK,
                    "java.lang.Thread",
                    DetectorType.UNCAUGHT_EXCEPTION_HANDLER, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the identical death on a thread that had a handler set before it started, "
                            + "which is the fix. The pair separates on whether anything was "
                            + "installed to hear the failure"),

            new RecordingSubject("recorded_thread_leftNonDaemonAndAlive", JDK,
                    "java.lang.Thread",
                    DetectorType.DAEMON_THREAD_HYGIENE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a live non-daemon thread is recorded, which is the one kind that keeps the "
                            + "JVM from exiting. A suite that leaves one behind hangs after the "
                            + "last test passes, and the symptom is a build that never returns "
                            + "rather than a failure",
                    IssueSeverity.MEDIUM),

            new RecordingSubject("recorded_thread_leftAsADaemon", JDK,
                    "java.lang.Thread",
                    DetectorType.DAEMON_THREAD_HYGIENE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same recording of a thread marked daemon, which the JVM abandons at "
                            + "exit. Background threads are ordinary and reporting them would "
                            + "be noise on every scheduler and pool in a program"),

            new RecordingSubject("recorded_threadFactory_producedARawThread", JDK,
                    "java.util.concurrent.ThreadFactory",
                    DetectorType.THREAD_FACTORY, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the factory hands back a thread with the default name, no daemon flag and "
                            + "no handler. Each of those is a diagnosis problem later: an "
                            + "unnamed thread in a dump says nothing about which pool it "
                            + "belongs to, and a missing handler loses its failures",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_threadFactory_producedAConfiguredThread", JDK,
                    "java.util.concurrent.ThreadFactory",
                    DetectorType.THREAD_FACTORY, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same factory recorded producing a named daemon thread with a handler "
                            + "installed, which is what a production factory does. The pair "
                            + "separates on how the thread was configured and nothing else"),

            // --- Per-thread state that outlives its task. Two detectors on the shape the MDC
            //     and ThreadLocal-leak pairs approach from other angles.

            new RecordingSubject("recorded_inheritableThreadLocal_setOnAPoolThread", JDK,
                    "java.lang.InheritableThreadLocal",
                    DetectorType.INHERITABLE_THREAD_LOCAL, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "an inheritable thread-local is set on a declared pool thread. Inheritance "
                            + "happens at thread creation, so a pooled worker keeps whatever the "
                            + "thread that created the pool had - and every task after it reads "
                            + "a value belonging to somebody else",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_inheritableThreadLocal_confinedToItsOwnName", JDK,
                    "java.lang.InheritableThreadLocal",
                    DetectorType.INHERITABLE_THREAD_LOCAL, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same set and get against a name private to each thread, on a thread "
                            + "never declared as pooled. Nothing is inherited and nothing is "
                            + "shared, which is what correct use of the class looks like"),

            new RecordingSubject("recorded_threadLocal_readAcrossATaskBoundary", JDK,
                    "java.lang.ThreadLocal",
                    DetectorType.THREAD_LOCAL_CONTAMINATION, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a value is set during one task and still readable in the next task on the "
                            + "same thread. On a pool that is one request reading another "
                            + "request's context, which is a correctness problem long before it "
                            + "is a leak",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_threadLocal_clearedAtTheTaskBoundary", JDK,
                    "java.lang.ThreadLocal",
                    DetectorType.THREAD_LOCAL_CONTAMINATION, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same two tasks with the value read inside the task that set it and "
                            + "absent in the next, which is what a cleanup at the boundary "
                            + "produces. The pair separates on what crossed the boundary"),

            // --- Three more instance-sharing pairs, each the confinement shape on a different
            //     kind of state: a lambda's captured variable, and two generators.

            new RecordingSubject("recorded_lambda_readModifyWriteWithNoGuard", JDK,
                    "java.lang.Runnable",
                    DetectorType.LAMBDA_LOST_UPDATE, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "six threads read, modify and write one lambda's captured variable with no "
                            + "lock declared. Two threads that read the same value both write "
                            + "back one increment, so an update is lost with nothing thrown",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_lambda_readModifyWriteUnderAGuard", JDK,
                    "java.lang.Runnable",
                    DetectorType.LAMBDA_LOST_UPDATE, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the identical sequence with the guard the caller held passed to the "
                            + "detector, so it can see that every read-modify-write was "
                            + "serialised. A finding here would report a correctly locked "
                            + "counter"),

            new RecordingSubject("recorded_record_sharedWithAMutableComponent", JDK,
                    "java.lang.Record",
                    DetectorType.RECORD_MUTABLE_COMPONENT_LEAK, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a record holding a mutable list is shared across threads. Records make the "
                            + "reference final and say nothing about what it points at, so the "
                            + "shallow immutability reads as a safety guarantee it does not "
                            + "provide",
                    IssueSeverity.MEDIUM),

            new RecordingSubject("recorded_record_sharedWithImmutableComponents", JDK,
                    "java.lang.Record",
                    DetectorType.RECORD_MUTABLE_COMPONENT_LEAK, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same sharing of a record whose components are all immutable, which is "
                            + "deeply immutable and safe to publish anywhere. Reporting it "
                            + "would report the single best reason to use a record"),

            new RecordingSubject("recorded_splittableRandom_sharedAcrossThreads", JDK,
                    "java.util.SplittableRandom",
                    DetectorType.SHARED_SPLITTABLE_RANDOM, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "one generator is recorded from six threads. SplittableRandom's javadoc "
                            + "says instances are not thread-safe and that split() exists "
                            + "precisely so each thread can have its own; sharing one corrupts "
                            + "the sequence rather than merely contending on it",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_splittableRandom_splitPerThread", JDK,
                    "java.util.SplittableRandom",
                    DetectorType.SHARED_SPLITTABLE_RANDOM, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "a generator per thread, which is what split() is for and what the javadoc "
                            + "prescribes. No instance is ever recorded from a second thread"),

            // --- ThreadLocalRandomMisuse: current() returns one JVM-wide object, so the pair
            //     cannot differ by instance. It differs by which thread called current().

            new RecordingSubject("recorded_threadLocalRandom_capturedOnAnotherThread", JDK,
                    "java.util.concurrent.ThreadLocalRandom",
                    DetectorType.THREAD_LOCAL_RANDOM_MISUSE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the reference current() returned while the test class initialised is used "
                            + "by every worker thread, and none of them called current(). The "
                            + "generator keeps its seed on the calling thread, and current() is "
                            + "what seeds it, so each worker draws from a seed nobody set",
                    IssueSeverity.MEDIUM),

            new RecordingSubject("recorded_threadLocalRandom_currentOnTheUsingThread", JDK,
                    "java.util.concurrent.ThreadLocalRandom",
                    DetectorType.THREAD_LOCAL_RANDOM_MISUSE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same use, with each worker calling current() itself first. It gets "
                            + "back the same object the capture holds, so the halves differ only "
                            + "in which thread called current(), and here that is the thread "
                            + "whose seed the draw uses"),

            // --- The CompletableFuture protocol family. Five detectors on the same class, each
            //     asking a different question about what the caller did with the pipeline: was
            //     it terminated, was the pool it blocks on the one running it, did two threads
            //     race to complete it, did a cancel reach the work, was the combinator awaited.

            new RecordingSubject("recorded_completableFuture_chainNeverJoined", JDK,
                    "java.util.concurrent.CompletableFuture",
                    DetectorType.COMPLETABLEFUTURE_CHAIN, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a future is created and the chain is never joined or handled, so nothing "
                            + "ever observes its outcome. A dangling chain runs for its side "
                            + "effects and reports neither result nor failure to anyone",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_completableFuture_chainJoined", JDK,
                    "java.util.concurrent.CompletableFuture",
                    DetectorType.COMPLETABLEFUTURE_CHAIN, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same creation followed by a recorded chain operation, a handler and a "
                            + "join, which is the whole pipeline terminated properly. The pair "
                            + "separates on whether anything consumed the end of the chain"),

            new RecordingSubject("recorded_completableFuture_blockedOnItsOwnPool", JDK,
                    "java.util.concurrent.CompletableFuture",
                    DetectorType.CF_COMMON_POOL_BLOCKING, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a join is recorded on a future submitted to the common pool, from a thread "
                            + "the common pool runs. Blocking a pool worker on work that pool "
                            + "must run is how the default parallelism deadlocks under load, "
                            + "and the common pool is one per JVM so the blast radius is the "
                            + "whole process",
                    IssueSeverity.MEDIUM),

            new RecordingSubject("recorded_completableFuture_blockedOnADedicatedPool", JDK,
                    "java.util.concurrent.CompletableFuture",
                    DetectorType.CF_COMMON_POOL_BLOCKING, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the identical join recorded against a future that was never submitted to "
                            + "the common pool. Waiting on work running somewhere else is the "
                            + "ordinary case and is what the fix looks like"),

            new RecordingSubject("recorded_completableFuture_completedTwice", JDK,
                    "java.util.concurrent.CompletableFuture",
                    DetectorType.COMPLETABLE_FUTURE_COMPLETION_RACE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "two threads attempt to complete one future and one of them loses. "
                            + "complete() returning false is the loser being told its value was "
                            + "discarded, and a caller that ignores that return has silently "
                            + "dropped a result somebody computed",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_completableFuture_completedOnce", JDK,
                    "java.util.concurrent.CompletableFuture",
                    DetectorType.COMPLETABLE_FUTURE_COMPLETION_RACE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "one completion attempt per future, each on a future private to its own "
                            + "invocation, so no attempt ever loses. That is what a pipeline "
                            + "with a single producer looks like"),

            new RecordingSubject("recorded_completableFuture_cancelDidNotReachTheWork", JDK,
                    "java.util.concurrent.CompletableFuture",
                    DetectorType.COMPLETABLE_FUTURE_CANCELLATION_PROPAGATION, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a cancel is recorded with mayInterruptIfRunning, which CompletableFuture's "
                            + "javadoc says has no effect on it. The caller believes the work "
                            + "stopped, the future completes exceptionally, and the task carries "
                            + "on holding whatever it holds",
                    IssueSeverity.MEDIUM),

            new RecordingSubject("recorded_completableFuture_cancelAfterTheWorkFinished", JDK,
                    "java.util.concurrent.CompletableFuture",
                    DetectorType.COMPLETABLE_FUTURE_CANCELLATION_PROPAGATION, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "a pipeline whose stage is recorded as started and completed before a cancel "
                            + "that asks for no interruption. Nothing was running to be left "
                            + "running, which is the case the detector must not report"),

            new RecordingSubject("recorded_completableFuture_combinatorNeverAwaited", JDK,
                    "java.util.concurrent.CompletableFuture",
                    DetectorType.COMPLETABLE_FUTURE_COMBINATOR_MISUSE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "an allOf is recorded and never awaited. The combinator's whole purpose is "
                            + "to be waited on; building one and dropping it means the "
                            + "constituents' failures go the way of any unobserved future",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_completableFuture_combinatorAwaited", JDK,
                    "java.util.concurrent.CompletableFuture",
                    DetectorType.COMPLETABLE_FUTURE_COMBINATOR_MISUSE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same combinator with both constituents recorded as completed and a "
                            + "recorded await, which is the complete pattern. The pair "
                            + "separates on whether anybody waited"),

            // --- The structured-concurrency family. Four detectors on scope lifecycles, where
            //     the whole promise of the construct is that a scope does not outlive its
            //     subtasks - so each pair is a lifecycle that closed properly against one that
            //     skipped a step.

            new RecordingSubject("recorded_scope_closedWithoutForking", JDK,
                    "java.util.concurrent.StructuredTaskScope",
                    DetectorType.STRUCTURED_CONCURRENCY, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a scope is opened and closed with nothing forked into it. A scope with no "
                            + "subtasks is either dead code or a fork that was lost in a "
                            + "refactor, and the construct's cost buys nothing either way",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_scope_forkedJoinedAndRead", JDK,
                    "java.util.concurrent.StructuredTaskScope",
                    DetectorType.STRUCTURED_CONCURRENCY, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same scope with a subtask forked, joined and its result read before "
                            + "the close, which is the lifecycle the API is shaped around"),

            new RecordingSubject("recorded_taskScope_closedWithoutJoining", JDK,
                    "java.util.concurrent.StructuredTaskScope",
                    DetectorType.STRUCTURED_TASK_SCOPE_MISUSE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a subtask is forked and the scope closes without a join. Close cancels "
                            + "whatever is still running, so the work is abandoned mid-flight "
                            + "and its result and its failure are both discarded",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_taskScope_joinedBeforeClosing", JDK,
                    "java.util.concurrent.StructuredTaskScope",
                    DetectorType.STRUCTURED_TASK_SCOPE_MISUSE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the identical fork with the join and the result read in between, which is "
                            + "what the try-with-resources shape in every example does"),

            new RecordingSubject("recorded_scopeJoiner_boundToTwoScopes", JDK,
                    "java.util.concurrent.StructuredTaskScope",
                    DetectorType.SCOPE_JOINER_MISUSE, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "one joiner is bound to two different scopes. A joiner accumulates the "
                            + "results of the scope it belongs to, so reusing one merges two "
                            + "scopes' outcomes into state neither scope's owner expects",
                    IssueSeverity.CRITICAL),

            new RecordingSubject("recorded_scopeJoiner_boundToOneScope", JDK,
                    "java.util.concurrent.StructuredTaskScope",
                    DetectorType.SCOPE_JOINER_MISUSE, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "a joiner per invocation bound to exactly one scope and taken through its "
                            + "whole callback lifecycle on the owning thread. One joiner, one "
                            + "scope is the contract"),

            new RecordingSubject("recorded_scope_configurationSilentlyIgnored", JDK,
                    "java.util.concurrent.StructuredTaskScope",
                    DetectorType.SCOPE_CONFIGURATION_MISUSE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the configuration the caller asked for and the one that took effect differ. "
                            + "A scope built with a name and a timeout that are quietly not the "
                            + "ones in force is a debugging trap: the thread dump and the "
                            + "deadline both say something the code does not",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_scope_configurationApplied", JDK,
                    "java.util.concurrent.StructuredTaskScope",
                    DetectorType.SCOPE_CONFIGURATION_MISUSE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same scope whose effective configuration matches what was requested, "
                            + "on a name unique to the invocation so no two scopes collide. The "
                            + "pair separates on whether the request survived"),

            new RecordingSubject("recorded_scopeResult_readAfterTheScopeClosed", JDK,
                    "java.util.concurrent.StructuredTaskScope",
                    DetectorType.SCOPE_RESULT_ESCAPE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a subtask's result handle is read after its scope has closed. The handle is "
                            + "only defined for the scope's lifetime, so a read past the close "
                            + "is the structured-concurrency form of using a closed resource",
                    IssueSeverity.CRITICAL),

            new RecordingSubject("recorded_scopeResult_readBeforeTheScopeClosed", JDK,
                    "java.util.concurrent.StructuredTaskScope",
                    DetectorType.SCOPE_RESULT_ESCAPE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same handle read after the join completed and before the close, which "
                            + "is the only window the API defines it in. The pair separates on "
                            + "which side of the close the read sits"),

            new RecordingSubject("recorded_closeRace_plainFlagLetsBothClosersTearDown", JDK,
                    "java.lang.AutoCloseable",
                    DetectorType.CONCURRENT_CLOSE_RACE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a handle whose close() is guarded by a plain boolean, closed from two "
                            + "threads whose checks interleave: both read the flag as false and "
                            + "both run the teardown, the native double free of LmdbJava's "
                            + "Env.close() (async-findings #1991)",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_closeRace_compareAndSetGateLetsOneCloserThrough", JDK,
                    "java.lang.AutoCloseable",
                    DetectorType.CONCURRENT_CLOSE_RACE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same handle and the same interleaved schedule, with the flag replaced "
                            + "by AtomicBoolean.compareAndSet: the loser returns before the "
                            + "teardown. The pair separates on whether the check is atomic"),

            new RecordingSubject("recorded_pooledObject_doubleReleaseLendsItTwice", JDK,
                    "java.util.concurrent.ConcurrentLinkedDeque",
                    DetectorType.POOLED_OBJECT_USE_AFTER_RETURN, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a last-in-first-out pool whose release accepts any object, released twice by "
                            + "one caller (finally plus error path) and then borrowed by two: the "
                            + "idle stack held the object twice on top, so both borrowers got it",
                    IssueSeverity.CRITICAL),

            new RecordingSubject("recorded_pooledObject_poolRefusesAnUnlentRelease", JDK,
                    "java.util.concurrent.ConcurrentLinkedDeque",
                    DetectorType.POOLED_OBJECT_USE_AFTER_RETURN, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same caller and the same two borrowers, with a release that ignores an "
                            + "object the pool has not lent. The pair separates on whether the "
                            + "pool accepts a return it has no lease for"),

            new RecordingSubject("recorded_alienCall_listenerInsideTheNotifiersMonitor", JDK,
                    "java.lang.Object (monitor)",
                    DetectorType.ALIEN_CALL_UNDER_LOCK, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a notifier that calls its listeners inside its own monitor, with a listener "
                            + "that takes the audit log's lock: a lock taken under another, which "
                            + "deadlocks on the first call in the other order",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_alienCall_listenerCalledAfterASnapshot", JDK,
                    "java.lang.Object (monitor)",
                    DetectorType.ALIEN_CALL_UNDER_LOCK, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same notifier, listener and probes, with the listener list copied under "
                            + "the monitor and the listeners called after releasing it. The pair "
                            + "separates on whether the notifier's monitor is held at the call"),

            new RecordingSubject("recorded_blockingIo_fileReadInsideTheCacheMonitor", JDK,
                    "java.nio.file.Files",
                    DetectorType.BLOCKING_IO_UNDER_LOCK, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a shared cache that reads a real file inside its own monitor on every miss: "
                            + "every worker waits for whichever one is on the disk",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_blockingIo_fileReadOutsideTheCacheMonitor", JDK,
                    "java.nio.file.Files",
                    DetectorType.BLOCKING_IO_UNDER_LOCK, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same cache, file and probe, with the read made outside the monitor and "
                            + "the result published with putIfAbsent. The pair separates on whether "
                            + "the monitor is held during the read"),

            new RecordingSubject("recorded_deadlineOutlived_timedOutChargeStillWritesTheLedger", JDK,
                    "java.util.concurrent.CompletableFuture",
                    DetectorType.DEADLINE_OUTLIVED_MUTATION, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a charge bounded by orTimeout whose attempt is held past the timeout, then "
                            + "writes the ledger beside the caller's retry: the charge lands twice",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_deadlineOutlived_attemptChecksItsDeadlineFirst", JDK,
                    "java.util.concurrent.CompletableFuture",
                    DetectorType.DEADLINE_OUTLIVED_MUTATION, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same charge, timeout and retry, with the attempt checking its bounded "
                            + "future before writing. The pair separates on whether a timed-out "
                            + "attempt still applies its write"),

            new RecordingSubject("recorded_asyncContext_auditTaskLosesTheTenant", JDK,
                    "java.util.concurrent.ExecutorService",
                    DetectorType.ASYNC_CONTEXT_PROPAGATION_LOSS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "each worker binds its own tenant in a ThreadLocal and hands an audit task to a "
                            + "shared pool: the pool thread has no tenant when the task reads it",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_asyncContext_wrapperRestoresTheTenant", JDK,
                    "java.util.concurrent.ExecutorService",
                    DetectorType.ASYNC_CONTEXT_PROPAGATION_LOSS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same tenant, pool and probes, with the task wrapped to restore the "
                            + "submitter's tenant around it. The pair separates on whether the "
                            + "context travels with the task"),

            new RecordingSubject("recorded_fileLock_workersLockOneJournalUnserialized", JDK,
                    "java.nio.channels.FileChannel",
                    DetectorType.NIO_FILE_LOCK_CONCURRENCY, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "every worker locks the whole of one journal file through its own channel "
                            + "with nothing in the JVM between them: a FileLock is per JVM, so "
                            + "overlapping holds throw OverlappingFileLockException",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_fileLock_jvmLockSerializesTheJournal", JDK,
                    "java.nio.channels.FileChannel",
                    DetectorType.NIO_FILE_LOCK_CONCURRENCY, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same workers and journal, with one shared ReentrantLock held from "
                            + "lock() to release(). The pair separates on whether the JVM "
                            + "serializes its own file locking"),

            new RecordingSubject("recorded_selector_workerRegistersOffTheLoopWithoutWakeup", JDK,
                    "java.nio.channels.Selector",
                    DetectorType.NIO_SELECTOR_CONCURRENCY, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "each worker starts an event loop on its own selector and registers a pipe "
                            + "with it from the worker thread, never calling wakeup(): a selection "
                            + "in progress does not see the registration",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_selector_loopRegistersItsOwnChannel", JDK,
                    "java.nio.channels.Selector",
                    DetectorType.NIO_SELECTOR_CONCURRENCY, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same loop, selector and pipe, with the registration handed to the loop "
                            + "thread, which registers between selections. The pair separates on "
                            + "which thread registers"),

            new RecordingSubject("recorded_asyncChannel_workersWriteAStalledSocketDirectly", JDK,
                    "java.nio.channels.AsynchronousSocketChannel",
                    DetectorType.NIO_ASYNC_CHANNEL_CONCURRENCY, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "every worker writes a heartbeat straight to one socket whose earlier write is "
                            + "still pending (the peer is not reading), catching the "
                            + "WritePendingException: one write may be pending per channel",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_asyncChannel_workersQueueBehindThePendingWrite", JDK,
                    "java.nio.channels.AsynchronousSocketChannel",
                    DetectorType.NIO_ASYNC_CHANNEL_CONCURRENCY, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same stalled socket and heartbeats, queued behind the pending write and "
                            + "written only when no write is in flight. The pair separates on "
                            + "whether a second write is submitted while one is pending"),

            new RecordingSubject("recorded_nativeHold_virtualThreadBlocksInANativeCall", JDK,
                    "java.lang.VirtualThread",
                    DetectorType.VIRTUAL_THREAD_NATIVE_CARRIER_HOLD, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "one worker's virtual thread holds a recorded native call for 12 ms, every round; "
                            + "the sleep inside the span stands for the call waiting in the kernel",
                    IssueSeverity.MEDIUM),

            new RecordingSubject("recorded_nativeHold_callOffloadedToAPlatformPool", JDK,
                    "java.lang.VirtualThread",
                    DetectorType.VIRTUAL_THREAD_NATIVE_CARRIER_HOLD, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same 12 ms call made by a platform pool thread while the virtual thread "
                            + "waits for its result. The pair separates on the thread that makes the call"),

            new RecordingSubject("recorded_nativeHold_fastRealNativeCrc32", JDK,
                    "java.util.zip.CRC32",
                    DetectorType.VIRTUAL_THREAD_NATIVE_CARRIER_HOLD, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "every worker's virtual thread makes a real native CRC32.update on 4 KiB at once: "
                            + "fast calls, however many, hold nothing"),

            new RecordingSubject("recorded_flowCollector_workersEmitIntoOneCollector", KOTLINX,
                    "kotlinx.coroutines.flow.FlowCollector",
                    DetectorType.KOTLIN_FLOW_AND_CHANNEL_CONCURRENCY, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "every worker emits into one shared kotlinx FlowCollector at once, as two "
                            + "launches collecting into one sink do",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_flowCollector_emitsSerializedByALock", KOTLINX,
                    "kotlinx.coroutines.flow.FlowCollector",
                    DetectorType.KOTLIN_FLOW_AND_CHANNEL_CONCURRENCY, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same collector and emits, one at a time under a lock as a single "
                            + "collecting coroutine makes them. The pair separates on overlap"),

            new RecordingSubject("recorded_flowCollector_mutableSharedFlowAllowsConcurrentEmit", KOTLINX,
                    "kotlinx.coroutines.flow.MutableSharedFlow",
                    DetectorType.KOTLIN_FLOW_AND_CHANNEL_CONCURRENCY, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "every worker emits into one real MutableSharedFlow at once, which its "
                            + "contract allows: the exemption by type name holds on the real class"),

            new RecordingSubject("recorded_channel_producerLeftInSendAfterConsumerStops", KOTLINX,
                    "kotlinx.coroutines.channels.Channel",
                    DetectorType.KOTLIN_FLOW_AND_CHANNEL_CONCURRENCY, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "each worker's producer enters send on a real rendezvous Channel after its "
                            + "consumer took the first reply and returned without closing it",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_channel_consumerCancelsWhenItStops", KOTLINX,
                    "kotlinx.coroutines.channels.Channel",
                    DetectorType.KOTLIN_FLOW_AND_CHANNEL_CONCURRENCY, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same producer and consumer, with the consumer cancelling the channel, "
                            + "which ends the producer's send"),

            new RecordingSubject("recorded_coroutineLeak_globalScopeLaunchOutlivesTheRun", KOTLINX,
                    "kotlinx.coroutines.GlobalScope",
                    DetectorType.UNSTRUCTURED_COROUTINE_LEAK, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "each worker launches a real coroutine on GlobalScope that delays for 5 s and "
                            + "returns without awaiting or cancelling it: every job is still active "
                            + "when the run ends",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_coroutineLeak_scopeCancelledBeforeTheRunEnds", KOTLINX,
                    "kotlinx.coroutines.CoroutineScope",
                    DetectorType.UNSTRUCTURED_COROUTINE_LEAK, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same 5 s coroutine launched in a CoroutineScope the worker owns and cancels "
                            + "before returning. The pair separates on whether anything ends the job"),

            new RecordingSubject("recorded_coroutineCancellation_pollLoopCatchesException", KOTLINX,
                    "kotlinx.coroutines.Job",
                    DetectorType.COROUTINE_CANCELLATION_SWALLOWING, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "each worker runs a poll loop on a real kotlinx Job whose suspension point is "
                            + "ensureActive(); another thread cancels the Job, and the loop's catch "
                            + "(Exception) catches the JobCancellationException and goes round again",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_coroutineCancellation_pollLoopRethrows", KOTLINX,
                    "kotlinx.coroutines.Job",
                    DetectorType.COROUTINE_CANCELLATION_SWALLOWING, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same loop and cancel with catch (CancellationException) { throw it } first. "
                            + "The pair separates on whether the cancelled loop goes on"),

            new RecordingSubject("recorded_coroutineCancellation_awaitedJobCancelledOwnJobActive", KOTLINX,
                    "kotlinx.coroutines.Job",
                    DetectorType.COROUTINE_CANCELLATION_SWALLOWING, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "a worker whose own Job is active catches the CancellationException of another, "
                            + "cancelled Job it awaited and falls back: recovery, not a swallowed "
                            + "cancellation"),

            new RecordingSubject("recorded_mappedBuffer_readerPassesTheClosedFlagThenReadsUnmapped", JDK,
                    "java.nio.MappedByteBuffer",
                    DetectorType.MAPPED_BYTE_BUFFER_LIFECYCLE_RACE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "each worker reads a slice of a mapped log segment behind a volatile closed "
                            + "flag while a closer flips the flag and unmaps between the check and "
                            + "the read: the slice is read at an unmapped address",
                    IssueSeverity.CRITICAL),

            new RecordingSubject("recorded_mappedBuffer_readWriteLockHoldsTheCloser", JDK,
                    "java.nio.MappedByteBuffer",
                    DetectorType.MAPPED_BYTE_BUFFER_LIFECYCLE_RACE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same segment, reader and closer, with the read under a read lock and the "
                            + "unmap under the write lock. The pair separates on whether the unmap "
                            + "can land between the check and the read"),

            // --- The harness-model family: detectors whose subject is a value or a lifecycle
            //     the body describes rather than an object it holds. Each pair varies the one
            //     thing the model reads.

            new RecordingSubject("recorded_field_readInconsistentlyAcrossThreads", JDK,
                    "java.lang.Object",
                    DetectorType.VISIBILITY, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "one field identifier is recorded with a different value from every thread. "
                            + "Threads disagreeing about what a field holds is what a visibility "
                            + "failure looks like from the outside, and without a happens-before "
                            + "edge nothing obliges one thread's write to become visible to "
                            + "another. A counter that is meant to change looks the same, which "
                            + "is why the detector reports the observation at FACT",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_field_readConsistentlyAcrossThreads", JDK,
                    "java.lang.Object",
                    DetectorType.VISIBILITY, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same number of recordings of a field every thread sees identically, "
                            + "which is what an effectively-final or properly published value "
                            + "looks like. The pair separates on whether the observations agree"),

            new RecordingSubject("recorded_wait_returnedWithoutANotify", JDK,
                    "java.lang.Object",
                    DetectorType.WAKEUP_ISSUES, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a wait is recorded as having returned with no notify, and the body goes on "
                            + "without waiting again, which is an if guard taking the spurious "
                            + "wakeup Object.wait's javadoc warns of as the condition. Code that "
                            + "treats the return as the condition acts on a state nobody "
                            + "established",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_wait_returnedWithoutANotify_thenWaitedAgain", JDK,
                    "java.lang.Object",
                    DetectorType.WAKEUP_ISSUES, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same unsignalled return followed by a second wait that a recorded "
                            + "notifyAll ends, which is the while loop re-checking its condition. "
                            + "The pair separates on whether the waiter waited again (#590)"),

            new RecordingSubject("recorded_object_accessedDuringConstruction", JDK,
                    "java.lang.Object",
                    DetectorType.CONSTRUCTOR_SAFETY, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a constructor registers this with a listener before assigning its field, "
                            + "and the listener reads the object from another thread while the "
                            + "constructor is still running. A reference that escapes its "
                            + "constructor can be seen with its fields unset, which is the one "
                            + "hazard no amount of later synchronization can repair",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_object_accessedAfterConstruction", JDK,
                    "java.lang.Object",
                    DetectorType.CONSTRUCTOR_SAFETY, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same class and the same listener read, registered after the "
                            + "constructor returned. Publishing a fully built object is the rule, "
                            + "and the pair separates on which side of the constructor's return "
                            + "the read falls"),

            new RecordingSubject("recorded_barrier_partiesNeverArrived", JDK,
                    "java.util.concurrent.CyclicBarrier",
                    DetectorType.SYNCHRONIZERS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a synchronizer expecting a thousand parties is recorded receiving six. A "
                            + "barrier whose party count is never reached is a permanent stall, "
                            + "and the count is a construction-time constant rather than "
                            + "anything the schedule decides",
                    IssueSeverity.CRITICAL),

            new RecordingSubject("recorded_barrier_partiesArrivedAndAdvanced", JDK,
                    "java.util.concurrent.CyclicBarrier",
                    DetectorType.SYNCHRONIZERS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "a synchronizer sized to the parties that actually arrive, recorded through "
                            + "an arrival and an advance. That is a barrier doing its job, which "
                            + "is what the harness itself does on every round"),

            new RecordingSubject("recorded_threadPool_rejectedItsWork", JDK,
                    "java.util.concurrent.ThreadPoolExecutor",
                    DetectorType.THREAD_POOL, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a task is recorded as rejected by a pool of one with a queue of one. "
                            + "Rejection is the pool telling the caller it dropped work, and the "
                            + "default policy throws it back at whoever submitted - a failure "
                            + "that arrives far from the sizing decision that caused it",
                    IssueSeverity.MEDIUM),

            new RecordingSubject("recorded_threadPool_ranItsWorkToCompletion", JDK,
                    "java.util.concurrent.ThreadPoolExecutor",
                    DetectorType.THREAD_POOL, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "a pool sized for the work, recorded through submit, start and completion "
                            + "with nothing rejected. The pair separates on whether the pool "
                            + "could absorb what it was given"),

            new RecordingSubject("recorded_pipelineStage_publishedAndDropped", JDK,
                    "java.lang.Object",
                    DetectorType.ASYNC_PIPELINE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "events are published to a stage and none is ever recorded as processed. An "
                            + "asynchronous stage that accepts work and never accounts for it is "
                            + "how a queue silently becomes a bin, and the counts say so without "
                            + "any timing being involved",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_pipelineStage_publishedAndProcessed", JDK,
                    "java.lang.Object",
                    DetectorType.ASYNC_PIPELINE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same events published and each one recorded as processed, so the stage "
                            + "balances. The pair separates on whether anything came out the "
                            + "other end"),

            new RecordingSubject("recorded_readWriteLock_starvedItsWriter", JDK,
                    "java.util.concurrent.locks.ReentrantReadWriteLock",
                    DetectorType.READ_WRITE_LOCK_FAIRNESS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "readers outnumber writers by an order of magnitude on one lock. A "
                            + "non-fair read-write lock lets a steady stream of readers keep a "
                            + "writer waiting indefinitely, which is a liveness problem the "
                            + "lock is behaving correctly to produce",
                    IssueSeverity.MEDIUM),

            new RecordingSubject("recorded_readWriteLock_balancedItsTraffic", JDK,
                    "java.util.concurrent.locks.ReentrantReadWriteLock",
                    DetectorType.READ_WRITE_LOCK_FAIRNESS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same lock recorded with reads and writes in balance and each released. "
                            + "The pair separates on the ratio, which is the only thing this "
                            + "model reads"),

            new RecordingSubject("recorded_lazyInit_initialisedMoreThanOnce", JDK,
                    "java.lang.Object",
                    DetectorType.LAZY_INIT_RACE, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "one field is recorded as initialised by every thread that looked at it. A "
                            + "lazy initialisation that runs more than once has produced more "
                            + "than one instance of something meant to be unique, and every "
                            + "caller after the first holds an object the others do not",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_lazyInit_initialisedOnce", JDK,
                    "java.lang.Object",
                    DetectorType.LAZY_INIT_RACE, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same field null-checked by every thread and initialised exactly once "
                            + "for the run. One initialisation is what the idiom exists to "
                            + "guarantee, and the pair separates on the count"),

            new RecordingSubject("recorded_lock_contendedRepeatedly", JDK,
                    "java.lang.Object",
                    DetectorType.LOCK_CONTENTION, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a monitor is recorded as contended on most of the attempts to take it. "
                            + "Nothing is broken; the lock is the bottleneck, which is a "
                            + "throughput fact the caller cannot see from the code and can only "
                            + "get from a count",
                    IssueSeverity.MEDIUM),

            new RecordingSubject("recorded_lock_takenWithoutContention", JDK,
                    "java.lang.Object",
                    DetectorType.LOCK_CONTENTION, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same attempts recorded as acquired and released with no contention at "
                            + "all, which is what most locks in most programs do. The pair "
                            + "separates on the recorded contention and nothing else"),

            new RecordingSubject("recorded_field_writtenByEveryThreadUnguarded", JDK,
                    "java.lang.Object",
                    DetectorType.RACE_CONDITIONS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "six threads write one object's field with nothing held. That is the "
                            + "textbook data race, and the detector's lock fingerprint is empty "
                            + "across every recorded access because there is no lock to see",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_field_writtenUnderTheObjectsMonitor", JDK,
                    "java.lang.Object",
                    DetectorType.RACE_CONDITIONS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the identical writes made inside synchronized on the object itself, which "
                            + "Thread.holdsLock sees with no agent attached. A finding here "
                            + "would report the most common correct guarding idiom in Java"),

            // --- The virtual-thread family. Four detectors whose model turns on the fact that
            //     virtual threads are cheap and numerous, so a per-thread cost that was
            //     negligible for a pool of eight is ruinous for a million. The lane's workers
            //     are platform threads, so these rows hand the detectors virtual threads built
            //     with Thread.ofVirtual().unstarted(...) - the detectors read isVirtual(),
            //     threadId() and getName(), all of which an unstarted instance answers.

            new RecordingSubject("recorded_virtualThread_contextNeverRemoved", JDK,
                    "java.lang.Thread",
                    DetectorType.VIRTUAL_THREAD_CONTEXT_LEAKS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "an inheritable thread-local is set on a virtual thread and never removed. "
                            + "Every virtual thread inherits a copy, and where a pool has eight "
                            + "carriers an application may have a million virtual threads, so "
                            + "the per-thread cost that was invisible becomes the heap",
                    // MEDIUM since #942: on a virtual thread the value dies with the
                    // thread, so a failOn = HIGH gate must not fail on it.
                    IssueSeverity.MEDIUM),

            new RecordingSubject("recorded_virtualThread_contextRemoved", JDK,
                    "java.lang.Thread",
                    DetectorType.VIRTUAL_THREAD_CONTEXT_LEAKS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same set, not inheritable and with a recorded removal behind it. The "
                            + "pair separates on inheritance and cleanup rather than on the "
                            + "kind of thread, which both rows hold constant"),

            new RecordingSubject("recorded_virtualThreads_saturatedAScarceResource", JDK,
                    "java.lang.Thread",
                    DetectorType.VIRTUAL_THREAD_RESOURCE_SATURATION, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "more virtual threads queue for a resource of capacity one than it can ever "
                            + "serve, and none is recorded as acquiring it. Virtual threads make "
                            + "it trivial to have more work in flight than the pool behind it, "
                            + "and the queue forms where nobody is looking",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_virtualThreads_withinResourceCapacity", JDK,
                    "java.lang.Thread",
                    DetectorType.VIRTUAL_THREAD_RESOURCE_SATURATION, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same acquisitions against a resource sized well above the demand, each "
                            + "recorded as acquired. The pair separates on whether the resource "
                            + "could serve what asked for it"),

            new RecordingSubject("recorded_virtualThreads_serialisedOnAMonitor", JDK,
                    "java.lang.Object",
                    DetectorType.VIRTUAL_THREAD_MONITOR_SERIALIZATION, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "four virtual threads are recorded entering one monitor and none acquiring "
                            + "it. A monitor serialises whatever asks for it, so a construct "
                            + "whose whole point is unbounded concurrency ends up single-file - "
                            + "and on older runtimes each blocked virtual thread also pinned its "
                            + "carrier. A throughput note, so MEDIUM and ADVISORY",
                    IssueSeverity.MEDIUM),

            new RecordingSubject("recorded_virtualThreads_acquiredTheMonitor", JDK,
                    "java.lang.Object",
                    DetectorType.VIRTUAL_THREAD_MONITOR_SERIALIZATION, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same entries recorded as acquired, on a monitor private to each "
                            + "invocation. Taking a lock is not a defect; a queue of threads "
                            + "waiting on one is what the detector reports"),

            new RecordingSubject("recorded_threadLocalCache_onePerVirtualThread", JDK,
                    "java.lang.ThreadLocal",
                    DetectorType.THREAD_LOCAL_CACHE_DEGRADATION, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a distinct cached instance is recorded for each virtual thread. A "
                            + "ThreadLocal cache is an optimisation that assumes few, long-lived "
                            + "threads; with virtual threads it becomes an allocation per task, "
                            + "which is the opposite of what it was added for",
                    IssueSeverity.MEDIUM),

            new RecordingSubject("recorded_threadLocalCache_sharedAcrossVirtualThreads", JDK,
                    "java.lang.ThreadLocal",
                    DetectorType.THREAD_LOCAL_CACHE_DEGRADATION, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same number of recordings of one shared instance, which is what the "
                            + "cache looks like once it stops being per-thread. The pair "
                            + "separates on how many instances the threads saw"),

            new RecordingSubject("recorded_executor_pooledItsVirtualThreads", JDK,
                    "java.util.concurrent.ThreadPoolExecutor",
                    DetectorType.VIRTUAL_THREAD_POOLING, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a fixed pool is built over a virtual-thread factory. Pooling exists to "
                            + "amortise the cost of creating a thread, and creating a virtual "
                            + "thread costs almost nothing - so the pool caps the concurrency "
                            + "the caller was trying to buy and gives nothing back",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_executor_pooledItsPlatformThreads", JDK,
                    "java.util.concurrent.ThreadPoolExecutor",
                    DetectorType.VIRTUAL_THREAD_POOLING, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the identical pool over the default platform-thread factory, which is what "
                            + "pooling is for. The pair separates on the factory alone"),

            // --- The foreign-memory pair: both rows share one segment, and what differs is
            //     whether two threads write the same bytes.

            new RecordingSubject("recorded_memorySegment_overlappingWrites", JDK,
                    "java.lang.foreign.MemorySegment",
                    DetectorType.SHARED_MEMORY_SEGMENT_RACE, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "six threads write the same eight bytes of one segment with no guard named. "
                            + "Off-heap memory has none of the protections the heap has: there "
                            + "is no header, no type check and no bounds beyond what the caller "
                            + "declares, so a torn write is simply wrong bytes",
                    IssueSeverity.MEDIUM),

            new RecordingSubject("recorded_memorySegment_disjointWrites", JDK,
                    "java.lang.foreign.MemorySegment",
                    DetectorType.SHARED_MEMORY_SEGMENT_RACE, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same segment written by the same six threads at offsets that cannot "
                            + "overlap. Slicing one segment into per-thread ranges is the "
                            + "documented way to share it, and a finding here would report the "
                            + "fix"),

            new RecordingSubject("recorded_confinedArena_accessedFromAnotherThread", JDK,
                    "java.lang.foreign.Arena",
                    DetectorType.CONFINED_ARENA_THREAD_ESCAPE, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a segment allocated in a confined arena is accessed by threads other than "
                            + "the one that opened it. Confinement is the arena's entire safety "
                            + "argument - it is what lets it skip synchronization - so an escape "
                            + "removes the guarantee rather than merely bending it",
                    IssueSeverity.MEDIUM),

            new RecordingSubject("recorded_confinedArena_accessedByItsOwner", JDK,
                    "java.lang.foreign.Arena",
                    DetectorType.CONFINED_ARENA_THREAD_ESCAPE, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "an arena per invocation, allocated, accessed and closed by the one thread "
                            + "that opened it. That is confinement observed, and it is the "
                            + "pattern the API is built around"),

            // --- Three stragglers, each a value-lifecycle model like wave 10's.

            new RecordingSubject("recorded_gatherer_parallelWithoutACombiner", JDK,
                    "java.util.stream.Gatherer",
                    DetectorType.GATHERER_CONCURRENCY_MISUSE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a gatherer is declared parallel with no combiner and then integrated from "
                            + "six threads. The JDK evaluates such a gatherer sequentially, one "
                            + "state handed between threads in order, so nothing is lost; the "
                            + "finding is the LOW one, that the stage gets no parallelism (#777)",
                    IssueSeverity.LOW),

            new RecordingSubject("recorded_gatherer_parallelWithACombiner", JDK,
                    "java.util.stream.Gatherer",
                    DetectorType.GATHERER_CONCURRENCY_MISUSE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same six threads integrating a parallel gatherer that has a combiner, "
                            + "each against its own state from the initializer. That is "
                            + "Gatherer.of(initializer, integrator, combiner, finisher) running "
                            + "as designed: every segment is confined to its own state and the "
                            + "combiner merges them"),

            new RecordingSubject("recorded_lazyConstant_computedToNothing", JDK,
                    "java.lang.Object",
                    DetectorType.LAZY_CONSTANT_MISUSE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a lazy constant's computation is recorded as finishing with no value. A "
                            + "holder meant to be computed once and kept forever that ends up "
                            + "holding nothing will be recomputed by every later caller, which "
                            + "is the opposite of the memoisation it was written for",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_lazyConstant_computedToAValue", JDK,
                    "java.lang.Object",
                    DetectorType.LAZY_CONSTANT_MISUSE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same computation ending with a value, on a name unique to the "
                            + "invocation so no other body's calls can answer for it. The pair "
                            + "separates on what the computation produced"),

            new RecordingSubject("recorded_lazyCollection_entryComputedToNothing", JDK,
                    "java.util.Map",
                    DetectorType.LAZY_COLLECTION_MISUSE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a lazily computed entry finishes with no value, so the key stays absent. "
                            + "Every later lookup recomputes it, which turns a cache into a "
                            + "guarantee that the expensive path runs every time",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_lazyCollection_entryComputedToAValue", JDK,
                    "java.util.Map",
                    DetectorType.LAZY_COLLECTION_MISUSE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same computation producing a value under a key unique to the "
                            + "invocation, which is a cache filling correctly. The pair "
                            + "separates on the value and not on the traffic"),

            // --- The last of the pairable set. Four pool and executor models, two protocol
            //     models, one spin model, one contention model, and the generator the accuracy
            //     eval keeps firing on by design.

            new RecordingSubject("recorded_random_sharedAcrossThreads", JDK,
                    "java.util.Random",
                    DetectorType.SHARED_RANDOM, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "one generator is recorded from six threads. Random is thread-safe, so this "
                            + "is a contention finding rather than a corruption one: its seed is "
                            + "a single CAS every caller retries on, which is why "
                            + "ThreadLocalRandom exists. The row is here because the pair below "
                            + "shows the detector still distinguishes confinement. It is a "
                            + "LOW advisory about correct code, never a verdict",
                    IssueSeverity.LOW),

            new RecordingSubject("recorded_random_confinedToOneThreadEach", JDK,
                    "java.util.Random",
                    DetectorType.SHARED_RANDOM, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "a generator per thread, recorded the same number of times. Nothing contends, "
                            + "so nothing is reported - which is the distinction that matters for "
                            + "a detector whose guarded twin fires by design: it reports "
                            + "contention, and confinement removes the contention"),

            new RecordingSubject("recorded_scheduledExecutor_taskOverranItsPeriod", JDK,
                    "java.util.concurrent.ScheduledExecutorService",
                    DetectorType.SCHEDULED_EXECUTOR, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a task on a single-threaded scheduler is recorded taking five seconds. The "
                            + "duration is a parameter rather than a measurement, so the row "
                            + "states a slow task rather than waiting for one: on a scheduler of "
                            + "one, a task that overruns delays every task behind it",
                    IssueSeverity.MEDIUM),

            new RecordingSubject("recorded_scheduledExecutor_taskFinishedPromptly", JDK,
                    "java.util.concurrent.ScheduledExecutorService",
                    DetectorType.SCHEDULED_EXECUTOR, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same scheduler recorded through schedule, start and a completion that "
                            + "took milliseconds, then shut down. The pair separates on the "
                            + "duration the body reports, which no clock in the run can move"),

            new RecordingSubject("recorded_forkJoin_forkedWithoutJoining", JDK,
                    "java.util.concurrent.ForkJoinPool",
                    DetectorType.FORK_JOIN_POOL, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a task is recorded as forked and never joined. Fork-join's whole contract "
                            + "is that every fork is joined: an unjoined task's result is "
                            + "discarded and its exception with it, and the pool cannot help "
                            + "because it does not know the caller stopped caring",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_forkJoin_forkedAndJoined", JDK,
                    "java.util.concurrent.ForkJoinPool",
                    DetectorType.FORK_JOIN_POOL, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same fork with its join recorded behind it and a task time reported. "
                            + "The pair separates on whether the fork was ever collected"),

            new RecordingSubject("recorded_spinLoop_ranWithoutYielding", JDK,
                    "java.lang.Thread",
                    DetectorType.BUSY_WAITING, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "ten thousand loop iterations are recorded before any yield, which is the "
                            + "detector's stated spin threshold. A spin that long is a core held "
                            + "at full power to wait, and it starves whatever it is waiting for "
                            + "on a machine with fewer cores than spinners",
                    IssueSeverity.MEDIUM),

            new RecordingSubject("recorded_spinLoop_yieldedOften", JDK,
                    "java.lang.Thread",
                    DetectorType.BUSY_WAITING, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "a hundred iterations between yields, recorded the same way. Short spins "
                            + "before parking are the normal shape of a lock's fast path, so "
                            + "the pair separates on the iteration count and not on the loop"),

            new RecordingSubject("recorded_httpRequest_sentWithNoResponse", JDK,
                    "java.net.http.HttpClient",
                    DetectorType.HTTP_CLIENT, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a request is recorded as sent and no response is ever recorded for it. "
                            + "HttpClient is thread-safe and that is not the question: a request "
                            + "in flight that nobody accounts for holds a connection from a "
                            + "bounded pool until it times out, which starves every later call",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_httpRequest_answered", JDK,
                    "java.net.http.HttpClient",
                    DetectorType.HTTP_CLIENT, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same request with its response recorded under the same name, which is "
                            + "unique to the invocation so no two bodies can answer for each "
                            + "other. The pair separates on whether the exchange completed"),

            new RecordingSubject("recorded_atomic_casRetriedUnderContention", JDK,
                    "java.util.concurrent.atomic.AtomicLong",
                    DetectorType.HIGH_CONTENTION_ATOMIC, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "every recorded compare-and-set fails. A failed CAS is work thrown away and "
                            + "retried, so an atomic under this much contention costs more than "
                            + "the lock it replaced - which is what LongAdder exists for. "
                            + "Nothing is incorrect here, which is why the finding is advisory",
                    IssueSeverity.LOW),

            new RecordingSubject("recorded_atomic_casSucceededFirstTime", JDK,
                    "java.util.concurrent.atomic.AtomicLong",
                    DetectorType.HIGH_CONTENTION_ATOMIC, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same number of recorded attempts, every one succeeding, which is an "
                            + "uncontended atomic doing exactly what it is for. The pair "
                            + "separates on the failure ratio the body reports"),

            new RecordingSubject("recorded_executor_taskWaitedOnItsSibling", JDK,
                    "java.util.concurrent.ExecutorService",
                    DetectorType.EXECUTOR_DEADLOCK, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a task on a pool of one is recorded waiting for another task on the same "
                            + "pool. The sibling cannot start until this one finishes and this "
                            + "one will not finish until the sibling does, which is a deadlock "
                            + "the pool has no way to break",
                    IssueSeverity.CRITICAL),

            new RecordingSubject("recorded_executor_taskWaitedWithThreadsToSpare", JDK,
                    "java.util.concurrent.ExecutorService",
                    DetectorType.EXECUTOR_DEADLOCK, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same wait on a pool of two that each call creates. The second thread "
                            + "runs the sibling and the wait ends, so at no moment is every "
                            + "worker waiting with work queued, and no wait can close the cycle"),

            new RecordingSubject("recorded_future_blockedOnAFullPool", JDK,
                    "java.util.concurrent.ExecutorService",
                    DetectorType.FUTURE_BLOCKING, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "every thread of a pool of one is recorded blocked waiting on a future. A "
                            + "pool whose workers are all parked on results has nobody left to "
                            + "produce them, which is the same shape as the sibling deadlock "
                            + "seen from the future's end",
                    IssueSeverity.CRITICAL),

            new RecordingSubject("recorded_future_blockedWithThreadsToSpare", JDK,
                    "java.util.concurrent.ExecutorService",
                    DetectorType.FUTURE_BLOCKING, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same blocking wait on a pool of two that each call creates. A worker "
                            + "remains to run the work being waited for, and the wait ends"),

            new RecordingSubject("recorded_flowSubscriber_signalledAfterCompletion", JDK,
                    "java.util.concurrent.Flow",
                    DetectorType.FLOW_PUBLISHER_CONCURRENCY, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "an onNext is recorded after the subscriber has already been completed. The "
                            + "Reactive Streams rule the Flow API adopts is that onComplete is "
                            + "terminal and nothing may follow it, so a subscriber that receives "
                            + "one is being handed state it has already torn down",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_flowSubscriber_signalledInOrder", JDK,
                    "java.util.concurrent.Flow",
                    DetectorType.FLOW_PUBLISHER_CONCURRENCY, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "a subscriber per invocation taken through subscribe, request, one onNext "
                            + "and onComplete in that order. That is the protocol as specified, "
                            + "and the pair separates on where the terminal signal sits"),

            // --- The last three, which close the recording-fed set: every detector the lane can
            //     feed now has either a pair or a refusal with a reason.

            new RecordingSubject("recorded_stampedLock_stampNeverReleased", JDK,
                    "java.util.concurrent.locks.StampedLock",
                    DetectorType.STAMPED_LOCK, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a write stamp is taken on a real lock and never released, with nothing "
                            + "declared. StampedLock is not reentrant and holds no owner, so a "
                            + "leaked stamp is a lock nobody can release and every later writer "
                            + "waits on it forever. Since #588 the detector infers the leak from "
                            + "the acquisition no unlock matched, and reports it only while the "
                            + "lock itself is still write-held at analysis",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_stampedLock_stampReleased", JDK,
                    "java.util.concurrent.locks.StampedLock",
                    DetectorType.STAMPED_LOCK, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same real acquisition released in a finally block with its unlock "
                            + "recorded against the same stamp, which is the whole discipline the "
                            + "class asks of a caller. The pair separates on whether the stamp "
                            + "came back"),

            new RecordingSubject("recorded_interruptedException_swallowedWholesale", JDK,
                    "java.lang.InterruptedException",
                    DetectorType.INTERRUPT_MISHANDLING, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "an InterruptedException is recorded as caught and no restore is ever "
                            + "recorded. This is the same defect the INTERRUPT_SWALLOWING pair "
                            + "covers, seen by the monitor that counts catches against restores "
                            + "rather than by the one that reads a per-catch flag",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_interruptedException_restoredAfterCatching", JDK,
                    "java.lang.InterruptedException",
                    DetectorType.INTERRUPT_MISHANDLING, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same catch with a recorded restore behind it, so catches and restores "
                            + "balance. The pair separates on whether the interrupt was put back"),

            // --- The last refusals in this lane.

            new RecordingSubject("recorded_deprecatedThreadApi_stopRecorded", JDK,
                    "java.lang.Thread",
                    DetectorType.DEPRECATED_THREAD_API, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the body records a call to Thread.stop, one of the names the detector "
                            + "publishes in DEPRECATED_APIS. Told, not woven: the method throws "
                            + "from JDK 20 and is gone in JDK 26, so no body that compiles on "
                            + "every JDK this module builds on can make the call",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_deprecatedThreadApi_interruptRecorded", JDK,
                    "java.lang.Thread",
                    DetectorType.DEPRECATED_THREAD_API, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same call naming Thread.interrupt, which the body makes and which is "
                            + "the replacement the report prescribes. The pair separates on "
                            + "whether the name is on the detector's published list"),

            new RecordingSubject("recorded_threadPoolDeadlock_nestedIntoAOneThreadPool", JDK,
                    "java.util.concurrent.ThreadPoolExecutor",
                    DetectorType.THREAD_POOL_DEADLOCK, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a task submits to the one-thread pool it is running on, so active tasks "
                            + "reach the pool size at the first nested submission. A task that then "
                            + "waits for the nested one waits forever",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_threadPoolDeadlock_nestedIntoAWidePool", JDK,
                    "java.util.concurrent.ThreadPoolExecutor",
                    DetectorType.THREAD_POOL_DEADLOCK, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same nested submissions into a pool wider than all six workers "
                            + "together, so active tasks never reach its size. The pair separates on "
                            + "the pool size the detector reads from the real executor"),

            new RecordingSubject("recorded_thisEscape_publishedFromTheConstructor", JDK,
                    "java.util.concurrent.CopyOnWriteArrayList",
                    DetectorType.THIS_ESCAPE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a constructor adds this to a list other threads read before it returned, "
                            + "which JLS 17.5 gives no final-field guarantee for. The list is safe; "
                            + "what is published through it is not",
                    IssueSeverity.MEDIUM),

            new RecordingSubject("recorded_thisEscape_publishedAfterConstruction", JDK,
                    "java.util.concurrent.CopyOnWriteArrayList",
                    DetectorType.THIS_ESCAPE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "construction is recorded complete, then the object is added and another "
                            + "access recorded: the static factory the report prescribes, and the two "
                            + "calls correct code makes to this detector"),

            new RecordingSubject("recorded_lockDowngrade_writeReleasedBeforeTheReadIsTaken", JDK,
                    "java.util.concurrent.locks.ReentrantReadWriteLock",
                    DetectorType.LOCK_DOWNGRADE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the writer releases the write lock and then takes the read lock, and the "
                            + "latches put the other writer inside that gap on every round, so the read "
                            + "need not return what was written. Observed from the generation counter, "
                            + "not declared by the body",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_lockDowngrade_readTakenBeforeTheWriteIsReleased", JDK,
                    "java.util.concurrent.locks.ReentrantReadWriteLock",
                    DetectorType.LOCK_DOWNGRADE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the downgrade the ReentrantReadWriteLock javadoc shows: the read lock is "
                            + "taken while the write lock is held, so no gap opens, and the other "
                            + "writer runs at the same point"),

            new RecordingSubject("recorded_falseSharing_adjacentFieldsWithDifferentThreads", JDK,
                    "java.lang.Object",
                    DetectorType.FALSE_SHARING, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "one thread writes a field all six read the neighbour of, eight bytes "
                            + "apart on the estimated layout. Advisory by design: the offsets are "
                            + "estimates and the finding is opt-in, which this lane sets",
                    IssueSeverity.LOW),

            new RecordingSubject("recorded_falseSharing_paddedFieldsWithDifferentThreads", JDK,
                    "java.lang.Object",
                    DetectorType.FALSE_SHARING, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same accesses with seven longs between the fields, the padding the "
                            + "report prescribes, so the estimated distance is a cache line. The pair "
                            + "separates on the declaration"),

            new RecordingSubject("recorded_memoryOrdering_readReturnsAValueOlderThanTheRecordedWrite", JDK,
                    "java.lang.Object",
                    DetectorType.MEMORY_ORDERING, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the write is recorded and the other thread reads before the store "
                            + "happens, forced by latches, so the read returns a real older value next "
                            + "to the recorded write",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_memoryOrdering_readReturnsTheRecordedWrite", JDK,
                    "java.lang.Object",
                    DetectorType.MEMORY_ORDERING, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same two threads and the same record order with the store first, so "
                            + "the read returns what the write recorded. The calls are the same and "
                            + "only the value read differs"),

            new RecordingSubject("recorded_threadStarvation_taskQueuedBehindABlocker", JDK,
                    "java.util.concurrent.ThreadPoolExecutor",
                    DetectorType.THREAD_STARVATION, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a task waits behind a 3100 ms blocker on a one-thread pool, and the "
                            + "submission time is taken before the blocker is submitted, so the wait "
                            + "exceeds the 3000 ms threshold the pair sets on any machine",
                    IssueSeverity.MEDIUM),

            new RecordingSubject("recorded_threadStarvation_taskWithAThreadOfItsOwn", JDK,
                    "java.util.concurrent.ThreadPoolExecutor",
                    DetectorType.THREAD_STARVATION, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same blocker, threshold and task on a two-thread pool, so the task "
                            + "starts at once. Only a stall of three seconds between submitting and "
                            + "starting could flip it"),

            new RecordingSubject("recorded_platformThreadPerTask_oneShortLivedPlatformThreadPerTask", JDK,
                    "java.lang.Thread",
                    DetectorType.PLATFORM_THREAD_PER_TASK, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "twenty one-task platform threads, all joined, so the churn count and the "
                            + "terminated count are facts and no clock is read. The probe of a "
                            + "thread-per-task executor is the detector's other branch, which "
                            + "recorded_platformThreadPerTask_executorWithAPlatformFactory holds",
                    IssueSeverity.MEDIUM),

            new RecordingSubject("recorded_platformThreadPerTask_oneVirtualThreadPerTask", JDK,
                    "java.lang.Thread",
                    DetectorType.PLATFORM_THREAD_PER_TASK, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same twenty one-task threads as virtual threads, what the report "
                            + "prescribes. The same call reaches the detector, and the pair separates "
                            + "on the kind of thread it was given"),

            new RecordingSubject("recorded_platformThreadPerTask_executorWithAPlatformFactory", JDK,
                    "java.util.concurrent.ThreadPerTaskExecutor",
                    DetectorType.PLATFORM_THREAD_PER_TASK, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "each body registers a thread-per-task executor of its own with a platform "
                            + "factory. A probe has 200 ms to start, and one of twenty is enough, two "
                            + "a round for ten rounds: only a machine that starts no thread within "
                            + "200 ms ten times in a row misses it (#1182)",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_platformThreadPerTask_executorOfVirtualThreads", JDK,
                    "java.util.concurrent.ThreadPerTaskExecutor",
                    DetectorType.PLATFORM_THREAD_PER_TASK, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same registration of a virtual executor, what the report prescribes: the "
                            + "same class and probe, so the pair separates on the thread the probe ran "
                            + "on, and a probe that ran out of time reports nothing either"),

            new RecordingSubject("recorded_virtualThreadCpuBound_computedOnAVirtualThread", JDK,
                    "java.lang.VirtualThread",
                    DetectorType.VIRTUAL_THREAD_CPU_BOUND, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "a virtual worker computes for 60 ms with no yield point, past the 50 ms "
                            + "threshold on any machine, since a slower machine only computes for "
                            + "longer",
                    IssueSeverity.MEDIUM),

            new RecordingSubject("recorded_virtualThreadCpuBound_computedOnAPlatformThread", JDK,
                    "java.lang.VirtualThread",
                    DetectorType.VIRTUAL_THREAD_CPU_BOUND, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same computation on a platform worker, what the report prescribes. "
                            + "The detector reads the thread kind, so no clock can flip this one"),

            new RecordingSubject("recorded_carrierExhaustion_asManyBlockedAsThereAreCarriers", JDK,
                    "java.lang.VirtualThread",
                    DetectorType.VIRTUAL_THREAD_CARRIER_EXHAUSTION, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "one virtual thread per available processor, all recorded as blocked "
                            + "before any is released, so the count reaches the carrier count on a "
                            + "machine of any size because the row is sized from that machine",
                    IssueSeverity.HIGH),

            new RecordingSubject("recorded_carrierExhaustion_gatedBelowTheCarrierCount", JDK,
                    "java.lang.VirtualThread",
                    DetectorType.VIRTUAL_THREAD_CARRIER_EXHAUSTION, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same tasks through a semaphore of one fewer than the carriers, the "
                            + "mitigation the report prescribes, so the count cannot reach the carrier "
                            + "count. Needs two available processors: on one it is counted and not "
                            + "run (#1184)"),

            new RecordingSubject("recorded_secureRandom_sharedAcrossThreads", JDK,
                    "java.security.SecureRandom",
                    DetectorType.SHARED_SECURE_RANDOM, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "one SecureRandom is recorded from six threads. Like Random it is "
                            + "thread-safe, so this is a contention note rather than a "
                            + "corruption claim - and entropy draws serialise, which makes the "
                            + "queue behind a shared instance longer than the one behind a "
                            + "shared Random",
                    IssueSeverity.MEDIUM),

            new RecordingSubject("recorded_secureRandom_confinedToOneThreadEach", JDK,
                    "java.security.SecureRandom",
                    DetectorType.SHARED_SECURE_RANDOM, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "an instance per thread, recorded the same number of times. This is the "
                            + "second detector whose guarded twin fires by design and whose "
                            + "confined twin does not: wrapping a shared generator in a lock "
                            + "adds to the contention, and giving each thread its own removes it")
    );

    /** The idiom lane's own test class, whose nested classes are the user code a row runs. */
    private static final String IDIOM_LANE = "com.example.corpus.CorpusIdiomLaneTest.";

    /**
     * The idiom lane's rows: correct user-code concurrency, each with its broken twin.
     *
     * <p>Unlike the other two pair lanes, a row here is not written around one detector. The body
     * is the idiom as a user writes it, every detector is on, and the detector a row names is the
     * one the idiom is about: the one a broken twin must wake, and the one that must stay silent
     * at every tier on the correct half. The correct half is held to more than that: no detector
     * at all may report on it at {@code FACT} tier or above. {@link CorpusGates#checkIdiomLane}
     * has the whole bar.
     *
     * <p>A correct row that sets {@code expectedSeverity} is expecting a note: its named detector
     * must report at exactly that severity, below {@code FACT}. A shared {@code java.util.Random}
     * is the one such row, because contention on a thread-safe generator is worth a word and is
     * not a defect.
     */
    private static final List<RecordingSubject> IDIOM_SUBJECTS = List.of(
            // --- Seed rows: the idioms the 1.12.3 false positives were found in, each fixed on
            //     the way to this lane and each now held there.

            new RecordingSubject("idiom_blockingQueue_handsOffAMutableObject", JDK,
                    "java.util.concurrent.LinkedBlockingQueue",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the producer writes the order before put() and the consumer writes it after "
                            + "take(). A BlockingQueue's javadoc names that as a happens-before "
                            + "edge, so the two threads' writes to one object are ordered and the "
                            + "consumer owns what it took"),

            new RecordingSubject("idiom_blockingQueue_handsOffThroughAPlainDeque", JDK,
                    "java.util.ArrayDeque",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same hand-off through an ArrayDeque, offered to and polled from by six "
                            + "threads with no lock. An ArrayDeque orders nothing and a poll out "
                            + "of it is a hand-off only under a lock the offer shared, so the "
                            + "orders' writes on two threads are unordered. The pair names the "
                            + "same detector on both halves; the deque itself also wakes "
                            + "SharedCollectionDetector (#751, #796)",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_volatileFlag_publishesPlainData", JDK,
                    IDIOM_LANE + "Mailbox",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "one writer per round writes plain data and then a volatile flag, and every "
                            + "reader reads the flag before the data. The volatile write and the "
                            + "read that sees it order the data write before every data read"),

            new RecordingSubject("idiom_volatileFlag_plainFlagPublishesNothing", JDK,
                    IDIOM_LANE + "PlainMailbox",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same code with the flag declared without volatile. Nothing orders the "
                            + "writer's two writes before any reader's reads, and the flag itself "
                            + "is written and read by different threads with nothing between",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_threadStartJoin_ordersTheChildsWrite", JDK,
                    "java.lang.Thread",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the parent writes the input before start() and reads the output after "
                            + "join(). Thread.start orders the first and Thread.join the second, "
                            + "which the Java memory model states in so many words"),

            new RecordingSubject("idiom_threadStartJoin_readsBeforeTheJoin", JDK,
                    "java.lang.Thread",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same child with the parent reading its output before join(). Nothing "
                            + "orders the child's write against that read",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_atomicInteger_sharedCounter", JDK,
                    "java.util.concurrent.atomic.AtomicInteger",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "every thread calls incrementAndGet on one AtomicInteger, which is the "
                            + "class's whole purpose. The counter's field is final and its update "
                            + "is one atomic call"),

            new RecordingSubject("idiom_atomicInteger_plainCounterLosesUpdates", JDK,
                    IDIOM_LANE + "Hits",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "every thread increments one plain int field: a read and a write from six "
                            + "threads with no lock, the lost update the detector exists for",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_singleWriter_publishesThroughAVolatile", JDK,
                    IDIOM_LANE + "Gauge",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "one thread per round bumps a volatile with a read-then-write and the rest "
                            + "only read it. With a single writer the read-then-write cannot lose "
                            + "an update, and the volatile publishes each value it writes"),

            new RecordingSubject("idiom_singleWriter_everyThreadWrites", JDK,
                    IDIOM_LANE + "Gauge",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same read-then-write from every thread. Volatile makes each access "
                            + "visible and the pair still is not atomic, so two writers lose one "
                            + "of their updates",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_concurrentHashMap_publishesAFreshlyBuiltObject", JDK,
                    "java.util.concurrent.ConcurrentHashMap",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "each thread finishes its object with setters, then puts it, and the next "
                            + "ticket's thread gets it and reads it. ConcurrentMap's javadoc "
                            + "orders the put before the get that returns the value"),

            new RecordingSubject("idiom_concurrentHashMap_mutatedAfterThePut", JDK,
                    "java.util.concurrent.ConcurrentHashMap",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same object with the setters run after the put that published it. The "
                            + "map orders only what came before the put, so the reader's reads and "
                            + "the late writes are unordered",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_threadConfined_twoObjectsPerThread", JDK,
                    IDIOM_LANE + "Account",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "each thread builds two accounts, moves money between them and drops them. "
                            + "Two objects of one class on every thread of every round, and none "
                            + "of them ever reaches a second thread"),

            new RecordingSubject("idiom_threadConfined_twoObjectsSharedByEveryThread", JDK,
                    IDIOM_LANE + "Account",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same transfer between two accounts every thread shares, with no lock: "
                            + "two read-then-writes per call from six threads",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_messageDigestPool_checkedOutThroughAQueue", JDK,
                    "java.security.MessageDigest",
                    DetectorType.SHARED_MESSAGE_DIGEST, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "six digests in a BlockingQueue, each taken, used and put back. Every digest "
                            + "reaches many threads over the run and only ever one at a time, "
                            + "handed over by the queue each time"),

            new RecordingSubject("idiom_messageDigestPool_peekedByEveryThread", JDK,
                    "java.security.MessageDigest",
                    DetectorType.SHARED_MESSAGE_DIGEST, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same pool with peek() for take(): every thread updates and drains the "
                            + "head digest at once, so each hash covers an interleaving of inputs",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_synchronizedList_iterateAndAdd", JDK,
                    "java.util.ArrayList",
                    DetectorType.SHARED_COLLECTIONS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "every walk and every append of one ArrayList happen inside synchronized on "
                            + "the list itself, which is the idiom the Collections javadoc "
                            + "prescribes for iterating a shared list"),

            new RecordingSubject("idiom_synchronizedList_iterateAndAddUnguarded", JDK,
                    "java.util.ArrayList",
                    DetectorType.SHARED_COLLECTIONS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same walk and append with no monitor, so an append lands in the middle "
                            + "of another thread's iteration",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_synchronizedCheckThenAct_onAConcurrentHashMap", JDK,
                    "java.util.concurrent.ConcurrentHashMap",
                    DetectorType.CONCURRENT_MAP_CHECK_THEN_ACT, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "six threads of a round each run containsKey-then-put on the round's key, "
                            + "every one inside synchronized on the map. The monitor makes the "
                            + "pair atomic, so exactly one put wins"),

            new RecordingSubject("idiom_synchronizedCheckThenAct_withoutTheMonitor", JDK,
                    "java.util.concurrent.ConcurrentHashMap",
                    DetectorType.CONCURRENT_MAP_CHECK_THEN_ACT, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same containsKey-then-put with no monitor. Each call is atomic and the "
                            + "pair is not, so two threads can both find the key absent",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_threadLocalRandom_currentOnEveryThread", JDK,
                    "java.util.concurrent.ThreadLocalRandom",
                    DetectorType.THREAD_LOCAL_RANDOM_MISUSE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "every thread calls current() and uses what it got on that thread. current() "
                            + "returns one JVM-wide object, so this is correct even though six "
                            + "threads hold the same reference"),

            new RecordingSubject("idiom_threadLocalRandom_capturedByOneThread", JDK,
                    "java.util.concurrent.ThreadLocalRandom",
                    DetectorType.THREAD_LOCAL_RANDOM_MISUSE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "one thread per round calls current() and the others use its capture. A "
                            + "thread that never called current() draws from an unseeded state",
                    IssueSeverity.MEDIUM),

            new RecordingSubject("idiom_guardedWait_loopsOnTheCondition", JDK,
                    "java.lang.Object",
                    DetectorType.MISSED_SIGNAL, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the notifier sets the condition and calls notifyAll under the monitor, and "
                            + "every waiter re-tests the condition in a loop around wait(). That "
                            + "is the form Object.wait's javadoc says a wait must take"),

            new RecordingSubject("idiom_guardedWait_waitsWithNoCondition", JDK,
                    "java.lang.Object",
                    DetectorType.MISSED_SIGNAL, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same monitor with the condition taken out: the notifier only notifies "
                            + "and each waiter waits once, timed. A notify that lands before a "
                            + "waiter arrives is lost, and that waiter waits unsignalled until "
                            + "its timeout, which is the missed signal the detector exists for",
                    IssueSeverity.CRITICAL),

            new RecordingSubject("idiom_countDownLatch_publishesBeforeTheCountDown", JDK,
                    "java.util.concurrent.CountDownLatch",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the writer writes and then counts down; every reader awaits and then reads. "
                            + "CountDownLatch's javadoc orders actions before countDown before "
                            + "actions after a successful await"),

            new RecordingSubject("idiom_countDownLatch_readersSkipTheAwait", JDK,
                    "java.util.concurrent.CountDownLatch",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same write and count-down with the readers not awaiting, so nothing "
                            + "orders the write before their reads",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_sharedRandom_drawnByEveryThread", JDK,
                    "java.util.Random",
                    DetectorType.SHARED_RANDOM, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "every thread draws from one java.util.Random. Random is thread-safe, so "
                            + "the only thing worth saying is that its CAS loop is contended, and "
                            + "the detector says exactly that as a LOW advisory and nothing more",
                    IssueSeverity.LOW),

            new RecordingSubject("idiom_sharedRandom_splittableDrawnByEveryThread", JDK,
                    "java.util.SplittableRandom",
                    DetectorType.SHARED_SPLITTABLE_RANDOM, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same draw from one SplittableRandom, whose javadoc says instances are "
                            + "not thread-safe: the thread-safety Random has is what is missing",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_stringJoiner_onePerThread", JDK,
                    "java.util.StringJoiner",
                    DetectorType.STRING_BUILDER, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "every thread joins into a StringJoiner of its own, so nothing is shared"),

            new RecordingSubject("idiom_stringJoiner_sharedByEveryThread", JDK,
                    "java.util.StringJoiner",
                    DetectorType.STRING_BUILDER, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "every thread adds to one StringJoiner, which appends to an internal array "
                            + "with no lock, like a shared StringBuilder (#1309)",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_stringTokenizer_onePerThread", JDK,
                    "java.util.StringTokenizer",
                    DetectorType.SHARED_ITERATOR, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "every thread tokenizes with a StringTokenizer of its own"),

            new RecordingSubject("idiom_stringTokenizer_sharedByEveryThread", JDK,
                    "java.util.StringTokenizer",
                    DetectorType.SHARED_ITERATOR, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "every thread checks hasMoreTokens and takes nextToken from one tokenizer, "
                            + "one cursor between them (#1322)",
                    IssueSeverity.HIGH),

            // --- Hand-offs the happens-before model learned in #741: a completion, an executor
            //     submission and its get, an exchange, an AtomicReference set and get. Each correct
            //     row was a known gap until then, and each twin reaches the value another way.

            new RecordingSubject("idiom_completableFuture_publishesThroughCompletion", JDK,
                    "java.util.concurrent.CompletableFuture",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the writer writes and then completes a future; every reader joins it and "
                            + "then reads. CompletionStage's javadoc orders actions before "
                            + "completion before actions after a join that observes it"),

            new RecordingSubject("idiom_completableFuture_readersSkipTheJoin", JDK,
                    "java.util.concurrent.CompletableFuture",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same completion with the readers not joining, so nothing orders the "
                            + "write before their reads",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_executorSubmit_futureGetOrdersTheTask", JDK,
                    "java.util.concurrent.ExecutorService",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the input is written before submit() and the output read after get(). The "
                            + "java.util.concurrent package javadoc orders both: submission "
                            + "before the task runs, and the task before the get that returns"),

            new RecordingSubject("idiom_executorSubmit_readsBeforeTheGet", JDK,
                    "java.util.concurrent.ExecutorService",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same task with the output read before get(), unordered with the "
                            + "task's write",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_exchanger_swapsFilledParcels", JDK,
                    "java.util.concurrent.Exchanger",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "each thread fills a parcel, exchanges it and reads its partner's. The "
                            + "Exchanger javadoc orders each thread's actions before exchange() "
                            + "before its partner's actions after it returns"),

            new RecordingSubject("idiom_exchanger_swapsThroughAPlainField", JDK,
                    IDIOM_LANE + "Swap",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same swap through a plain field: the field and the parcels behind it "
                            + "are written and read by different threads with nothing between",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_atomicReference_publishesAFreshlyBuiltObject", JDK,
                    "java.util.concurrent.atomic.AtomicReference",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the writer finishes a config with setters and then set()s it; readers get() "
                            + "it and read it. AtomicReference.set has volatile-write semantics "
                            + "and get volatile-read, which order the setters before the reads"),

            new RecordingSubject("idiom_atomicReference_plainFieldPublishesNothing", JDK,
                    IDIOM_LANE + "PlainReference",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same publication through a plain field, which orders nothing",
                    IssueSeverity.HIGH),

            // --- Publication by compareAndSet (#1328): a swap is released after its store, and a
            //     get that ran in between found nothing to take.

            new RecordingSubject("idiom_compareAndSetLazyInit_losersReadTheWinnersObject", JDK,
                    "java.util.concurrent.atomic.AtomicReference",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "every thread builds a config, offers it with compareAndSet(null, mine) and "
                            + "uses whichever won; a loser's get runs right after the winner's "
                            + "swap, which orders the winner's setters before the loser's read. "
                            + "Reported before #1328, when that get ran before the swap's release"),

            new RecordingSubject("idiom_compareAndSetLazyInit_plainFieldCheckThenAssign", JDK,
                    IDIOM_LANE + "PlainReference",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same initialisation through a plain field: check, build, assign, with "
                            + "nothing ordering one thread's assignment before another's read",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_treiberStack_pushesAFreshNodePerValue", JDK,
                    "java.util.concurrent.atomic.AtomicReference",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "a lock-free stack that allocates a node per push: the node's next is written "
                            + "before the compareAndSet that publishes the node and read only "
                            + "after a get returned it. Its Node.next was reported in about 1 "
                            + "round in 100 before #1328"),

            new RecordingSubject("idiom_treiberStack_plainHead", JDK,
                    IDIOM_LANE + "PlainStack",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same stack with a plain head, read and assigned by every thread with "
                            + "nothing between",
                    IssueSeverity.HIGH),

            // --- Publication by an update function or an exchange (#1334): the forms the agent
            //     did not weave stored with a volatile write that released nothing.

            new RecordingSubject("idiom_updateAndGet_buildsTheSuccessorInTheFunction", JDK,
                    "java.util.concurrent.atomic.AtomicReference",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "every thread replaces a config with a successor built inside updateAndGet, "
                            + "its port set after construction and before the swap; the function "
                            + "reads the port of the config another thread stored. Reported "
                            + "before #1334, when updateAndGet was not woven"),

            new RecordingSubject("idiom_updateAndGet_plainFieldReadThenAssign", JDK,
                    IDIOM_LANE + "PlainReference",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same replacement through a plain field: read, build, assign, with "
                            + "nothing ordering one thread's assignment before another's read",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_compareAndExchange_retriesFromTheWitness", JDK,
                    "java.util.concurrent.atomic.AtomicReference",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same replacement as a compareAndExchange loop that carries on from the "
                            + "witness a lost exchange returned. Reported before #1334"),

            new RecordingSubject("idiom_compareAndExchange_plainFieldCompareThenAssign", JDK,
                    IDIOM_LANE + "PlainReference",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same loop through a plain field: compare what is there, then assign, "
                            + "with nothing making the two one step",
                    IssueSeverity.HIGH),

            // --- The same publication through an array element or a field updater (#1336).

            new RecordingSubject("idiom_arrayUpdateAndGet_buildsTheSuccessorInTheFunction", JDK,
                    "java.util.concurrent.atomic.AtomicReferenceArray",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "every thread replaces a config element with a successor built inside the "
                            + "array's updateAndGet, its port set after construction and before the "
                            + "swap. Reported before #1336, when the array's updateAndGet was not woven"),

            new RecordingSubject("idiom_arrayUpdateAndGet_plainFieldReadThenAssign", JDK,
                    IDIOM_LANE + "PlainReference",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same replacement through a plain field: read, build, assign, with "
                            + "nothing ordering one thread's assignment before another's read",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_updaterUpdateAndGet_buildsTheSuccessorInTheFunction", JDK,
                    "java.util.concurrent.atomic.AtomicReferenceFieldUpdater",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same replacement through an AtomicReferenceFieldUpdater's updateAndGet. "
                            + "Reported before #1336, when the updater's updateAndGet was not woven"),

            new RecordingSubject("idiom_updaterUpdateAndGet_plainFieldReadThenAssign", JDK,
                    IDIOM_LANE + "PlainReference",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same replacement through a plain field, with nothing ordering one "
                            + "thread's assignment before another's read",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_varHandleCompareAndExchange_retriesFromTheWitness", JDK,
                    "java.lang.invoke.VarHandle",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the compareAndExchange loop through a VarHandle on a volatile field, carrying "
                            + "on from the witness a lost exchange returned. Reported before #1336, "
                            + "when a handle's compareAndExchange was not woven"),

            new RecordingSubject("idiom_varHandleCompareAndExchange_plainFieldCompareThenAssign", JDK,
                    IDIOM_LANE + "PlainReference",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same loop through a plain field: compare what is there, then assign, "
                            + "with nothing making the two one step",
                    IssueSeverity.HIGH),

            // --- A pool that hands out holders (#747): the first pair is undeclared, the second
            //     declares the checkout. The undeclared row was a known gap until #1752 made a
            //     take and a put-back under the same lock a hand-off.

            new RecordingSubject("idiom_digestHolderPool_checkedOutUnderALock", JDK,
                    "java.security.MessageDigest",
                    DetectorType.SHARED_MESSAGE_DIGEST, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "one holder in an ArrayDeque behind the pool's monitor, taken with a guarded "
                            + "wait, used and put back. The digest inside reaches every thread "
                            + "of a round and only ever one at a time"),

            new RecordingSubject("idiom_digestHolderPool_peekedByEveryThread", JDK,
                    "java.security.MessageDigest",
                    DetectorType.SHARED_MESSAGE_DIGEST, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same pool with peek() for poll(): every thread updates and drains the "
                            + "one holder's digest at once",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_digestHolderPool_checkoutDeclared", JDK,
                    "java.security.MessageDigest",
                    DetectorType.SHARED_MESSAGE_DIGEST, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same checkout, with the taker declaring the digest it now owns through "
                            + "AsyncTestContext.ownershipTaken right after the take"),

            new RecordingSubject("idiom_digestHolderPool_declaredButPeeked", JDK,
                    "java.security.MessageDigest",
                    DetectorType.SHARED_MESSAGE_DIGEST, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same declaration over peek(): every thread declares the one digest its "
                            + "own and uses it at once, and a declaration cannot make that a "
                            + "hand-off",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_stampedLock_validatesItsOptimisticRead", JDK,
                    "java.util.concurrent.locks.StampedLock",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the class javadoc's Point: one writer per round moves it under the write "
                            + "lock, and every reader reads it after tryOptimisticRead, validates, "
                            + "and re-reads under the read lock when the validation failed. A "
                            + "validate that held means no write lock was taken since the stamp, "
                            + "so the reads it covers were reads under the lock in shared mode "
                            + "(#740)"),

            new RecordingSubject("idiom_stampedLock_usesAnOptimisticReadUnvalidated", JDK,
                    "java.util.concurrent.locks.StampedLock",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same point read after tryOptimisticRead and used with no validate. "
                            + "Nothing says the reads were consistent, so they are plain reads "
                            + "racing the writer's",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_checkThenAct_everyCallerPutsTheRoundsOneInstance", JDK,
                    "java.util.concurrent.ConcurrentHashMap",
                    DetectorType.CONCURRENT_MAP_CHECK_THEN_ACT, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "six threads of a round run get-then-put on one key with no lock, each "
                            + "putting the round's one generation object. Every put is the same "
                            + "instance, so none is lost (#827); the object changes every round, "
                            + "and rounds never overlap (#833)"),

            new RecordingSubject("idiom_checkThenAct_everyCallerPutsItsOwnInstance", JDK,
                    "java.util.concurrent.ConcurrentHashMap",
                    DetectorType.CONCURRENT_MAP_CHECK_THEN_ACT, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same get-then-put with each caller building its own object, so one "
                            + "caller's put can drop the object another caller just installed",
                    IssueSeverity.HIGH),

            // --- Common mistakes, written the way they get written, each after its fix. See
            //     "The most common mistakes" in docs/analysis/corpus-eval.md for how they were
            //     chosen and for the ones no detector reports yet, which are issues, not rows.

            new RecordingSubject("idiom_concurrentHashMap_putByEveryThread", JDK,
                    "java.util.concurrent.ConcurrentHashMap",
                    DetectorType.SHARED_COLLECTIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "every thread puts into one ConcurrentHashMap, which its javadoc says "
                            + "supports full concurrency of retrievals and high concurrency for "
                            + "updates"),

            new RecordingSubject("idiom_hashMap_putByEveryThread", JDK,
                    "java.util.HashMap",
                    DetectorType.SHARED_COLLECTIONS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same puts into a HashMap, whose javadoc says it must be synchronized "
                            + "externally if multiple threads modify it",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_enumMap_putUnderALock", JDK,
                    "java.util.EnumMap",
                    DetectorType.SHARED_COLLECTIONS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "every thread puts into one EnumMap, held as an EnumMap, inside a "
                            + "synchronized block on it"),

            new RecordingSubject("idiom_enumMap_putByEveryThread", JDK,
                    "java.util.EnumMap",
                    DetectorType.SHARED_COLLECTIONS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same puts with no lock. EnumMap.put takes an Enum key, so its call "
                            + "site has a descriptor of its own, and before its row a run "
                            + "recorded the gets and no write",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_staticTable_filledInAStaticInitializer", JDK,
                    "java.util.ArrayList",
                    DetectorType.SHARED_COLLECTIONS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "a static list is filled in a static initializer and only read after it. "
                            + "The initializer runs once under the class's initialization lock, "
                            + "on the first thread to get there, in the round the others read in"),

            new RecordingSubject("idiom_staticTable_filledByEveryThread", JDK,
                    "java.util.ArrayList",
                    DetectorType.SHARED_COLLECTIONS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same static list with the adds moved out of the initializer into the "
                            + "body, where every thread runs them",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_synchronizedList_addedToByEveryThread", JDK,
                    "java.util.Collections",
                    DetectorType.SHARED_COLLECTIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "every thread adds to one synchronizedList: each add is one guarded call"),

            new RecordingSubject("idiom_arrayList_addedToByEveryThread", JDK,
                    "java.util.ArrayList",
                    DetectorType.SHARED_COLLECTIONS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same adds to an ArrayList, which can lose an element or throw from the "
                            + "array copy",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_copyOnWriteList_iteratedWhileAdding", JDK,
                    "java.util.concurrent.CopyOnWriteArrayList",
                    DetectorType.SHARED_COLLECTIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "half the threads add and half iterate. The javadoc's snapshot iterator cannot "
                            + "throw ConcurrentModificationException"),

            new RecordingSubject("idiom_arrayList_iteratedWhileAdding", JDK,
                    "java.util.ArrayList",
                    DetectorType.SHARED_COLLECTIONS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same adds and iteration over an ArrayList, the textbook source of "
                            + "ConcurrentModificationException (#1052)",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_concurrentMap_countsWithMerge", JDK,
                    "java.util.concurrent.ConcurrentHashMap",
                    DetectorType.CONCURRENT_MAP_CHECK_THEN_ACT, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "every thread counts one key with merge, which the javadoc makes atomic"),

            new RecordingSubject("idiom_concurrentMap_countsWithGetThenPut", JDK,
                    "java.util.concurrent.ConcurrentHashMap",
                    DetectorType.CONCURRENT_MAP_CHECK_THEN_ACT, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same count as a get and a put: each call is safe, the pair is not, and "
                            + "two threads reading one count lose an increment",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_lazyInit_synchronizedGetter", JDK,
                    IDIOM_LANE + "LazySettings",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "a field created on first use by a synchronized getter, so every check and "
                            + "assignment holds one monitor"),

            new RecordingSubject("idiom_lazyInit_unsynchronizedGetter", JDK,
                    IDIOM_LANE + "LazySettings",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same getter with no monitor: two threads can both see null and build two "
                            + "objects, and a reader has no edge to the writer",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_cachedHash_ofFinalState", JDK,
                    IDIOM_LANE + "CachedHash",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "String.hashCode()'s racy single-check cache: each thread returns the hash it "
                            + "read or the one it computed from final state, all the same int, so a "
                            + "lost store costs one recomputation (#1252)"),

            new RecordingSubject("idiom_cachedHash_ofTheCaller", JDK,
                    IDIOM_LANE + "CachedHash",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same cache of a value that depends on the caller: racing threads return "
                            + "different answers and the last store decides which one stays",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_doubleCheckedLocking_volatileField", JDK,
                    IDIOM_LANE + "VolatileLazySettings",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "a check, a lock and a recheck on a volatile field: writes share a monitor "
                            + "and a reader that skips the lock sees a fully built object"),

            new RecordingSubject("idiom_doubleCheckedLocking_plainField", JDK,
                    IDIOM_LANE + "PlainLazySettings",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same check, lock and recheck with no volatile. A reader that finds the "
                            + "field non-null never reaches the lock, so nothing orders its read "
                            + "of the object after the object's construction (#1154)",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_guardedField_readAndWrittenUnderTheLock", JDK,
                    IDIOM_LANE + "Ledger",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "half the threads write a field and half read it, all under one lock"),

            new RecordingSubject("idiom_guardedField_readWithoutTheLock", JDK,
                    IDIOM_LANE + "Ledger",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same writes under the lock with the reads outside it, the getter someone "
                            + "assumed could not need one",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_oneLock_guardsTheCounter", JDK,
                    IDIOM_LANE + "Ledger",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "every thread increments under the ledger's one lock"),

            new RecordingSubject("idiom_lockPerCaller_guardsNothing", JDK,
                    IDIOM_LANE + "Ledger",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same increment under a synchronized block on a lock each caller builds "
                            + "for itself, which looks guarded and excludes nobody",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_finalLock_guardsABoxedCounter", JDK,
                    IDIOM_LANE + "BoxedCount",
                    DetectorType.SYNCHRONIZED_NON_FINAL, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "a boxed counter updated under a separate final lock"),

            new RecordingSubject("idiom_boxedCounter_synchronizesOnItself", JDK,
                    IDIOM_LANE + "BoxedCount",
                    DetectorType.SYNCHRONIZED_NON_FINAL, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same update synchronized on the counter field itself. Every increment "
                            + "replaces the Integer, so the next thread locks a different object",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_latch_ordersAWrittenField", JDK,
                    "java.util.concurrent.CountDownLatch",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "one thread writes a plain field and counts down, the others await and read: "
                            + "the javadoc's memory-consistency effect is the ordering"),

            new RecordingSubject("idiom_sleep_ordersNothing", JDK,
                    IDIOM_LANE + "SleepingReader",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same write with the readers sleeping first. It usually works, and JLS "
                            + "17.3 says sleep has no synchronization semantics, so nothing "
                            + "orders the read after the write",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_poolTasks_counterUnderALock", JDK,
                    IDIOM_LANE + "Ledger",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "every thread submits a task to one pool, and each task increments under the "
                            + "ledger's lock"),

            new RecordingSubject("idiom_poolTasks_plainCounter", JDK,
                    IDIOM_LANE + "Ledger",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same tasks with no lock, so the lost update happens on pool threads the "
                            + "test never named. Each get orders one task for its own submitter "
                            + "and says nothing about the others",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_poolExecute_counterUnderALock", JDK,
                    IDIOM_LANE + "Ledger",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same tasks handed over with execute, each incrementing under the ledger's "
                            + "lock, on the fixed pool most code has"),

            new RecordingSubject("idiom_poolExecute_plainCounter", JDK,
                    IDIOM_LANE + "Ledger",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same execute with no lock. A ThreadPoolExecutor's tasks were not observed "
                            + "at all before #1155, so this drew nothing from any detector",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_timerTask_counterUnderALock", JDK,
                    IDIOM_LANE + "Ledger",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "every thread schedules a java.util.Timer task and bumps the ledger itself, the "
                            + "task and the thread both under the ledger's lock (#1351)"),

            new RecordingSubject("idiom_timerTask_plainCounter", JDK,
                    IDIOM_LANE + "Ledger",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same with the timer task's bump outside the lock, so it races the thread "
                            + "that scheduled it on the timer's own thread. Silent before #1351, when "
                            + "that thread's accesses were dropped",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_parallelForEach_countsUnderALock", JDK,
                    IDIOM_LANE + "Ledger",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "one caller, so the other threads are the common pool's: its workers increment "
                            + "under one lock, and the caller reads after the join"),

            new RecordingSubject("idiom_parallelForEach_plainCounter", JDK,
                    IDIOM_LANE + "Ledger",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same stream with no lock. These workers were not observed before #1156, so "
                            + "with one caller there was only one thread to see",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_parallelForEach_addsToASynchronizedList", JDK,
                    "java.util.Collections",
                    DetectorType.SHARED_COLLECTIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "a parallel forEach adding to a synchronizedList: each add is one guarded call"),

            new RecordingSubject("idiom_parallelForEach_addsToAnArrayList", JDK,
                    "java.util.ArrayList",
                    DetectorType.SHARED_COLLECTIONS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same adds to an ArrayList, which loses elements or throws from the array "
                            + "copy (#1156)",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_concurrentMapForEach_countsUnderALock", JDK,
                    IDIOM_LANE + "Ledger",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "a ConcurrentHashMap.forEach with parallelism threshold 1: the common pool's "
                            + "workers increment under one lock, and the caller reads after it returns"),

            new RecordingSubject("idiom_concurrentMapForEach_plainCounter", JDK,
                    IDIOM_LANE + "Ledger",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same forEach with no lock. Its workers ran the action unattributed, so "
                            + "with one caller there was only one thread to see",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_parallelSetAll_countsUnderALock", JDK,
                    IDIOM_LANE + "Ledger",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "an Arrays.parallelSetAll whose generator counts under one lock"),

            new RecordingSubject("idiom_parallelSetAll_plainCounter", JDK,
                    IDIOM_LANE + "Ledger",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same generator counting with no lock, unattributed on the pool's workers "
                            + "as the forEach above was",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_parallelMap_countsUnderALock", JDK,
                    IDIOM_LANE + "Ledger",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "a parallel map whose lambda increments under one lock, collected by toList: "
                            + "the workers run the lambda for the run and the caller reads after the join"),

            new RecordingSubject("idiom_parallelMap_plainCounter", JDK,
                    IDIOM_LANE + "Ledger",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same map with no lock. Only forEach's action reached the workers before "
                            + "#1172, so a map lambda raced on the caller's elements alone",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_parallelCollect_containerPerSubtask", JDK,
                    "java.util.ArrayList",
                    DetectorType.SHARED_COLLECTIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the three-argument collect: an ArrayList per subtask, merged by the combiner "
                            + "only after the subtasks that filled both finished (#1172)"),

            new RecordingSubject("idiom_parallelMap_addsToAnArrayList", JDK,
                    "java.util.ArrayList",
                    DetectorType.SHARED_COLLECTIONS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "one ArrayList shared by a parallel map's lambda, which loses elements or throws "
                            + "from the array copy (#1172)",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_parallelIntMap_countsUnderALock", JDK,
                    IDIOM_LANE + "Ledger",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "a parallel IntStream map whose operator increments under one lock, ended by "
                            + "sum: the workers run the operator for the run and the caller reads after the join"),

            new RecordingSubject("idiom_parallelIntMap_plainCounter", JDK,
                    IDIOM_LANE + "Ledger",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same IntStream map with no lock. A primitive stream's map raced on the "
                            + "caller's elements alone before #1172",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_parallelMapToInt_countsUnderALock", JDK,
                    IDIOM_LANE + "Ledger",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "a parallel Stream's mapToInt counting under one lock, ended by an IntStream "
                            + "sum (#1172)"),

            new RecordingSubject("idiom_parallelMapToInt_plainCounter", JDK,
                    IDIOM_LANE + "Ledger",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same mapToInt with no lock: the lambda was given to a Stream and the "
                            + "terminal operation is an IntStream's, so it ran unattributed before #1172",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_parallelMapThenSorted_countsUnderALock", JDK,
                    IDIOM_LANE + "Ledger",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "a parallel map counting under one lock, then sorted and collected by toList (#1172)"),

            new RecordingSubject("idiom_parallelMapThenSorted_plainCounter", JDK,
                    IDIOM_LANE + "Ledger",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same map with no lock, behind sorted: a lambda behind a stage no hook "
                            + "carried ran unattributed before #1172",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_spinLockFlag_contendedInsideCaffeine", CAFFEINE,
                    "com.github.benmanes.caffeine.cache.Interner",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "every thread interns through Caffeine, whose striped buffer checks tableBusy, "
                            + "swaps it from 0 to 1 and writes 0 back. Those accesses are the "
                            + "spinlock's own protocol (#1171)"),

            new RecordingSubject("idiom_spinLockFlag_checkedWithNoSwap", JDK,
                    IDIOM_LANE + "CheckedFlag",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same check and release with no swap between them, so two threads can both "
                            + "find the flag 0 and both go in. Without the swap it is no lock",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_runAsync_counterUnderALock", JDK,
                    IDIOM_LANE + "Ledger",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "runAsync tasks on the default executor increment under one lock, and the caller "
                            + "reads after allOf has joined them"),

            new RecordingSubject("idiom_runAsync_plainCounter", JDK,
                    IDIOM_LANE + "Ledger",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same tasks with no lock. Two are held until both have started, because a "
                            + "run whose tasks all land on one thread has nothing to report (#1158)",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_isDone_polledUntilTheTaskFinished", JDK,
                    IDIOM_LANE + "Ledger",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "a task increments, the caller polls isDone until it answers true and then "
                            + "increments too: the poll read the completion, as a get would"),

            new RecordingSubject("idiom_isDone_askedOnceWhileTheTaskRuns", JDK,
                    IDIOM_LANE + "Ledger",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the caller asks isDone once, is told false and increments anyway while the "
                            + "task, held until then, increments too. An answer of false orders nothing",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_anyOf_incrementAfterTheJoin", JDK,
                    IDIOM_LANE + "Ledger",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "a task increments and the caller increments after joining an anyOf that only "
                            + "that task can complete"),

            new RecordingSubject("idiom_anyOf_completedByAnotherChild", JDK,
                    IDIOM_LANE + "Ledger",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the anyOf has a second child that is already complete, so the join returns "
                            + "while the task, held until then, has still to increment",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_copy_incrementAfterTheJoin", JDK,
                    IDIOM_LANE + "Ledger",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "a task increments and the caller increments after joining a copy of its future"),

            new RecordingSubject("idiom_copy_ofAnotherFuture", JDK,
                    IDIOM_LANE + "Ledger",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the caller joins a copy of a future that is not the task's, so the join says "
                            + "nothing about the task, held until then, which has still to increment",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_synchronizedList_containsThenAddUnderItsMonitor", JDK,
                    "java.util.Collections",
                    DetectorType.SYNCHRONIZED_COLLECTION_ITERATION, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "if (!list.contains(x)) list.add(x) inside synchronized (list), which the "
                            + "Collections javadoc's own monitor makes one step"),

            new RecordingSubject("idiom_synchronizedList_containsThenAddWithoutIt", JDK,
                    "java.util.Collections",
                    DetectorType.SYNCHRONIZED_COLLECTION_ITERATION, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same two calls with no monitor: each is safe and the pair is not, so "
                            + "threads that all saw the element absent each add it (#1159)",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_lockOrder_bothOrdersUnderOneGate", JDK,
                    "java.util.concurrent.locks.ReentrantLock",
                    DetectorType.LOCK_ORDER, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "a then b on half the threads and b then a on the other half, all inside one "
                            + "gate lock. Whoever holds the gate holds the pair, so the two "
                            + "nestings are never in progress at once and cannot deadlock (#1242)"),

            new RecordingSubject("idiom_lockOrder_bothOrdersWithoutAGate", JDK,
                    "java.util.concurrent.locks.ReentrantLock",
                    DetectorType.LOCK_ORDER, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same two orders with no gate: two threads can each hold one lock and "
                            + "wait for the other. A semaphore, which is no lock, keeps the lane "
                            + "from suffering the deadlock it records",
                    IssueSeverity.CRITICAL),

            new RecordingSubject("idiom_lockOrder_tryLockBackOff", JDK,
                    "java.util.concurrent.locks.ReentrantLock",
                    DetectorType.LOCK_ORDER, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "JCIP listing 13.3: both locks taken with tryLock, the first let go when the "
                            + "second fails. No thread waits holding a lock, so neither order can "
                            + "be the waiting side of a cycle (#1242)"),

            new RecordingSubject("idiom_lockOrder_blockingInsteadOfBackingOff", JDK,
                    "java.util.concurrent.locks.ReentrantLock",
                    DetectorType.LOCK_ORDER, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same two orders with lock() for both: each thread can wait holding the "
                            + "lock the other wants",
                    IssueSeverity.CRITICAL),

            new RecordingSubject("idiom_concurrentHashMap_computeMutatesTheValue", JDK,
                    "java.util.concurrent.ConcurrentHashMap",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "a count bumped inside compute, which the ConcurrentHashMap javadoc makes atomic "
                            + "for the key, so the value's read and write are one step (#1245)"),

            new RecordingSubject("idiom_concurrentHashMap_getThenMutatesTheValue", JDK,
                    "java.util.concurrent.ConcurrentHashMap",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same bump on the value a get returned: the map is safe and the value it "
                            + "hands out is not, so six threads lose increments",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_intArray_aSlotPerThread", JDK,
                    "int[]",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "each thread bumps its own slot of a shared int[]: no element is touched by two "
                            + "threads, and elements are judged one by one (#1250)"),

            new RecordingSubject("idiom_intArray_everyThreadOnOneSlot", JDK,
                    "int[]",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "every thread bumps counter[0]: the lost update a field counter has, which was "
                            + "silent before arrays=true (#1250)",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_longArray_bucketUnderItsMonitor", JDK,
                    "long[]",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "every thread adds to one long bucket inside synchronized (histogram), so the "
                            + "read and the write of the element are one step"),

            new RecordingSubject("idiom_longArray_bucketWithoutIt", JDK,
                    "long[]",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same add with no monitor: a two-slot element read and written by six "
                            + "threads loses adds",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_cyclicBarrier_readsAfterTheAwait", JDK,
                    "java.util.concurrent.CyclicBarrier",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "each thread writes its own result, awaits the round's barrier and reads every "
                            + "result. CyclicBarrier's javadoc orders actions before await before "
                            + "actions after the return in other threads (#1246)"),

            new RecordingSubject("idiom_cyclicBarrier_readsBeforeTheAwait", JDK,
                    "java.util.concurrent.CyclicBarrier",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same writes and await with every result read before the await, so "
                            + "nothing orders another thread's write before the read",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_cyclicBarrier_actionTotalsTheResults", JDK,
                    "java.util.concurrent.CyclicBarrier",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "each thread writes its own result and awaits a barrier whose action totals "
                            + "them, then reads the total. CyclicBarrier's javadoc orders actions "
                            + "before await before the action, and the action before every "
                            + "return (#1267)"),

            new RecordingSubject("idiom_cyclicBarrier_partyTotalsAfterTheAwait", JDK,
                    "java.util.concurrent.CyclicBarrier",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same results totalled by one party after its own return while the "
                            + "others read the total after theirs, so nothing orders the write "
                            + "before the reads",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_executorTermination_readsAfterAwaitTermination", JDK,
                    "java.util.concurrent.ThreadPoolExecutor",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "a task given to execute writes the output, the body shuts the pool down, "
                            + "awaits its termination and reads it: a pool terminates only once "
                            + "every task has ended (#1266)"),

            new RecordingSubject("idiom_executorTermination_readsBeforeAwaitTermination", JDK,
                    "java.util.concurrent.ThreadPoolExecutor",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same task with the output read before the shutdown, so nothing orders "
                            + "the task's write before the read",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_executorClose_readsAfterTheBlock", JDK,
                    "java.util.concurrent.ThreadPerTaskExecutor",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same task on a virtual-thread executor in try-with-resources, read after "
                            + "the block: close waits for every task, the idiom the JDK documents "
                            + "for virtual threads (#1266)"),

            new RecordingSubject("idiom_executorClose_readsInsideTheBlock", JDK,
                    "java.util.concurrent.ThreadPerTaskExecutor",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same block with the output read inside it, before close",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_phaser_readsAfterTheAdvance", JDK,
                    "java.util.concurrent.Phaser",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "each thread writes its own result, arrives at the round's phaser, waits for "
                            + "the advance and reads every result. Phaser's javadoc orders every "
                            + "arrival in a phase before every return from waiting for it (#1265)"),

            new RecordingSubject("idiom_phaser_readsBeforeTheAdvance", JDK,
                    "java.util.concurrent.Phaser",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same writes and arrival with every result read before it, so nothing "
                            + "orders another thread's write before the read",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_singleThreadExecute_readsAfterAwaitTermination", JDK,
                    "java.util.concurrent.Executors",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "a task given to execute on newSingleThreadExecutor writes the output, the "
                            + "body shuts the executor down, awaits its termination and reads it "
                            + "(#1269)"),

            new RecordingSubject("idiom_singleThreadExecute_readsBeforeAwaitTermination", JDK,
                    "java.util.concurrent.Executors",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same task with the output read before the shutdown, so nothing orders "
                            + "the task's write before the read; silent before #1269, when the "
                            + "task's accesses never reached the run",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_boundedAdmission_compareAndSetLoop", JDK,
                    "java.util.concurrent.atomic.AtomicInteger",
                    DetectorType.ATOMIC_NON_ATOMIC_UPDATE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "each thread admits itself with a get and compareAndSet loop, which re-checks "
                            + "the limit after every lost race"),

            new RecordingSubject("idiom_boundedAdmission_checkThenIncrement", JDK,
                    "java.util.concurrent.atomic.AtomicInteger",
                    DetectorType.ATOMIC_NON_ATOMIC_UPDATE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "each thread checks the count with get and then calls incrementAndGet, so two "
                            + "threads that pass the check together admit past the limit (#1249)",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_updaterAdmission_compareAndSetLoop", JDK,
                    "java.util.concurrent.atomic.AtomicIntegerFieldUpdater",
                    DetectorType.ATOMIC_NON_ATOMIC_UPDATE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same admission through an AtomicIntegerFieldUpdater: a get and "
                            + "compareAndSet loop that re-checks the limit after every lost race"),

            new RecordingSubject("idiom_updaterAdmission_checkThenIncrement", JDK,
                    "java.util.concurrent.atomic.AtomicIntegerFieldUpdater",
                    DetectorType.ATOMIC_NON_ATOMIC_UPDATE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same admission through an AtomicIntegerFieldUpdater: get, then "
                            + "incrementAndGet, so two threads that pass the check together admit "
                            + "past the limit. Silent before #1275",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_handleAdmission_compareAndSetLoop", JDK,
                    "java.lang.invoke.VarHandle",
                    DetectorType.ATOMIC_NON_ATOMIC_UPDATE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same admission through a VarHandle on a volatile int: a getVolatile and "
                            + "compareAndSet loop that re-checks the limit after every lost race"),

            new RecordingSubject("idiom_handleAdmission_checkThenIncrement", JDK,
                    "java.lang.invoke.VarHandle",
                    DetectorType.ATOMIC_NON_ATOMIC_UPDATE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same admission through a VarHandle: getVolatile, then getAndAdd. Silent "
                            + "before #1275's VarHandle part",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_longHandleAdmission_compareAndSetLoop", JDK,
                    "java.lang.invoke.VarHandle",
                    DetectorType.ATOMIC_NON_ATOMIC_UPDATE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same admission through a VarHandle on a volatile long: a getVolatile and "
                            + "compareAndSet loop that re-checks the limit after every lost race"),

            new RecordingSubject("idiom_longHandleAdmission_checkThenIncrement", JDK,
                    "java.lang.invoke.VarHandle",
                    DetectorType.ATOMIC_NON_ATOMIC_UPDATE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same admission through a long VarHandle: getVolatile, then getAndAdd. "
                            + "Silent before #1275's long VarHandle part",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_longUpdaterAdmission_compareAndSetLoop", JDK,
                    "java.util.concurrent.atomic.AtomicLongFieldUpdater",
                    DetectorType.ATOMIC_NON_ATOMIC_UPDATE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same admission through an AtomicLongFieldUpdater: a get and "
                            + "compareAndSet loop that re-checks the limit after every lost race"),

            new RecordingSubject("idiom_longUpdaterAdmission_checkThenIncrement", JDK,
                    "java.util.concurrent.atomic.AtomicLongFieldUpdater",
                    DetectorType.ATOMIC_NON_ATOMIC_UPDATE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same admission through an AtomicLongFieldUpdater: get, then "
                            + "incrementAndGet. Silent before #1275's long updater part",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_boundedMembership_sizeThenPutUnderTheMonitor", JDK,
                    "java.util.concurrent.ConcurrentHashMap",
                    DetectorType.CONCURRENT_MAP_CHECK_THEN_ACT, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "each thread checks the size and puts under the map's own monitor, so no put "
                            + "lands between a check and the put it decides"),

            new RecordingSubject("idiom_boundedMembership_sizeThenPut", JDK,
                    "java.util.concurrent.ConcurrentHashMap",
                    DetectorType.CONCURRENT_MAP_CHECK_THEN_ACT, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "each thread checks the size and then puts its own key, so two threads that "
                            + "pass the check together overfill the map; no key is shared, so only "
                            + "the size check ties the calls together (#1249)",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_takeOneJob_pollThenNullCheck", JDK,
                    "java.util.concurrent.ConcurrentLinkedQueue",
                    DetectorType.BLOCKING_QUEUE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "each thread takes a job with poll and tests the result for null, which no "
                            + "other thread's take can invalidate"),

            new RecordingSubject("idiom_takeOneJob_isEmptyThenRemove", JDK,
                    "java.util.concurrent.ConcurrentLinkedQueue",
                    DetectorType.BLOCKING_QUEUE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "each thread checks isEmpty and then removes, so a thread whose check another "
                            + "thread's take overtook removes a job it never saw, and throws on the "
                            + "last one (#1249)",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_takeOneJob_isEmptyThenCheckedPoll", JDK,
                    "java.util.concurrent.ConcurrentLinkedQueue",
                    DetectorType.BLOCKING_QUEUE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "each thread checks isEmpty and then polls, testing the result for null, so "
                            + "another thread's take between them only changes which job it gets (#1278)"),

            new RecordingSubject("idiom_takeOneJob_isEmptyThenUncheckedPoll", JDK,
                    "java.util.concurrent.ConcurrentLinkedQueue",
                    DetectorType.BLOCKING_QUEUE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "each thread checks isEmpty and then uses what poll returned untested, so a "
                            + "thread whose check another thread's take overtook uses a job it never "
                            + "saw, and would dereference null on the last one (#1278)",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_semaphore_signalsItsWaiters", JDK,
                    "java.util.concurrent.Semaphore",
                    DetectorType.SEMAPHORE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "one thread releases a permit per waiter and the others acquire one each, so "
                            + "the releases precede the acquisitions and the counts end equal"),

            new RecordingSubject("idiom_semaphore_takesWhatNobodySends", JDK,
                    "java.util.concurrent.Semaphore",
                    DetectorType.SEMAPHORE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "every thread acquires a permit and nothing releases one, so acquisitions "
                            + "exceed releases by one per thread",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_semaphore_signalWithStartingPermits", JDK,
                    "java.util.concurrent.Semaphore",
                    DetectorType.SEMAPHORE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the waiters take the starting permits first, then a thread that never holds "
                            + "one sends a permit per waiter and one more; releases outnumber "
                            + "acquisitions, but no thread returns a permit it took (#1292)"),

            new RecordingSubject("idiom_semaphore_holderReturnsItsPermitTwice", JDK,
                    "java.util.concurrent.Semaphore",
                    DetectorType.SEMAPHORE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "every thread takes a permit and returns it twice, so each holder released "
                            + "one permit more than it acquired",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_semaphore_openedForGood", JDK,
                    "java.util.concurrent.Semaphore",
                    DetectorType.SEMAPHORE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "each body takes three permits and then releases half of Integer.MAX_VALUE in "
                            + "one call, which lets every waiter through for good (#1763)"),

            new RecordingSubject("idiom_semaphore_returnsOnePermitTooMany", JDK,
                    "java.util.concurrent.Semaphore",
                    DetectorType.SEMAPHORE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "each body takes three permits and returns four in one call",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_semaphore_signalledByAThreadTheBodyStarted", JDK,
                    "java.util.concurrent.Semaphore",
                    DetectorType.SEMAPHORE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the body waits on a semaphore that a thread it started releases; the "
                            + "release is on a thread that is not a worker, and was dropped, so "
                            + "every such signal read as a leaked permit at VERDICT trust"),

            new RecordingSubject("idiom_semaphore_helperNeverReturnsThePermit", JDK,
                    "java.util.concurrent.Semaphore",
                    DetectorType.SEMAPHORE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the body takes the only permit and the helper it hands the work to never "
                            + "releases it",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_drainTo_handsOffAMutableObject", JDK,
                    "java.util.concurrent.LinkedBlockingQueue",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the producer writes the order before put() and the consumer writes it after "
                            + "draining it into a list. A drain is a removal like take, so the "
                            + "same happens-before edge orders the two threads' writes (#1295)"),

            new RecordingSubject("idiom_drainTo_producerKeepsWritingAfterThePut", JDK,
                    "java.util.concurrent.LinkedBlockingQueue",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the producer updates the order after putting it, so that write and the "
                            + "drainer's are unordered: the put published only what came before it",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_volatileStatus_lastWriterWins", JDK,
                    IDIOM_LANE + "Status",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "every thread stores its own value into one volatile field and none reads "
                            + "it first. A blind store makes no check, so there is no check/use "
                            + "window, and the volatile orders the stores (#1296)"),

            new RecordingSubject("idiom_volatileStatus_countsWithReadThenWrite", JDK,
                    IDIOM_LANE + "Status",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same volatile field read and then written by six threads: each step "
                            + "is visible and the pair is not atomic, so an increment is lost",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_computeIfAbsent_buildsACachedValueOnce", JDK,
                    "java.util.concurrent.ConcurrentHashMap",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the lazy cache: one thread builds the value inside computeIfAbsent and "
                            + "every thread reads what its own call returned. The map's "
                            + "memory-consistency contract orders the build before each read "
                            + "(#1294)"),

            new RecordingSubject("idiom_computeIfAbsent_fillsTheValueInAfterPublishingIt", JDK,
                    "java.util.concurrent.ConcurrentHashMap",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same cache with the value's field written after computeIfAbsent "
                            + "returned: the map published an empty object, and the write and "
                            + "the other threads' reads are unordered",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_copyOnWriteListeners_registeredThenWalked", JDK,
                    "java.util.concurrent.CopyOnWriteArrayList",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "one thread configures a listener and adds it to a CopyOnWriteArrayList, "
                            + "the others walk the list with a for-each and read it. The add "
                            + "publishes what was written before it to every later traversal "
                            + "(#1294)"),

            new RecordingSubject("idiom_copyOnWriteListeners_configuredAfterRegistering", JDK,
                    "java.util.concurrent.CopyOnWriteArrayList",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same listener configured after the add that published it: a reader "
                            + "already walking the list reads the field with nothing ordering "
                            + "it after the write",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_putIfAbsent_registersAValueReadWithGetOrDefault", JDK,
                    "java.util.concurrent.ConcurrentHashMap",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "one thread builds a value and registers it with putIfAbsent, the others "
                            + "read it through getOrDefault. The map orders the build before "
                            + "each read (#1294)"),

            new RecordingSubject("idiom_putIfAbsent_fillsTheValueInAfterRegisteringIt", JDK,
                    "java.util.concurrent.ConcurrentHashMap",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same registry with the value's field written after putIfAbsent "
                            + "published it: the write and the other threads' reads are "
                            + "unordered",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_copyOnWriteListeners_notifiedWithForEachAndAStream", JDK,
                    "java.util.concurrent.CopyOnWriteArrayList",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "a configured listener added to a CopyOnWriteArrayList and read by the "
                            + "other threads through forEach and through a stream: both are "
                            + "traversals the add published to (#1294)"),

            new RecordingSubject("idiom_copyOnWriteListeners_notifiedWhileStillBeingConfigured", JDK,
                    "java.util.concurrent.CopyOnWriteArrayList",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same listener configured after the add that published it, read "
                            + "through forEach and a stream with nothing ordering the reads "
                            + "after the write",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_bitSet_setUnderItsOwnMonitor", JDK,
                    "java.util.BitSet",
                    DetectorType.SHARED_COLLECTIONS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "every thread sets a bit of one BitSet and reads its cardinality inside "
                            + "synchronized on the BitSet, the external synchronization its "
                            + "javadoc asks for (#1297)"),

            new RecordingSubject("idiom_bitSet_setByEveryThread", JDK,
                    "java.util.BitSet",
                    DetectorType.SHARED_COLLECTIONS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same sets with no lock: set is a read-modify-write of one long word, "
                            + "so two threads setting bits of the same word lose one",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_bitSet_scannedUnderItsOwnMonitor", JDK,
                    "java.util.BitSet",
                    DetectorType.SHARED_COLLECTIONS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "one thread sets a bit and the others scan with previousSetBit, all inside "
                            + "synchronized on the BitSet (#1306)"),

            new RecordingSubject("idiom_bitSet_scannedWhileSet", JDK,
                    "java.util.BitSet",
                    DetectorType.SHARED_COLLECTIONS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same scan with no lock: previousSetBit reads the words set rewrites, and "
                            + "it was the readers' only call, so before #1306 nothing saw them",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_futureTask_runByOneThreadAndGotByTheRest", JDK,
                    "java.util.concurrent.FutureTask",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "one thread runs a FutureTask itself and the others get its result, the "
                            + "Memoizer idiom: get returns only after the callable finished, "
                            + "so its writes precede every read (#1307)"),

            new RecordingSubject("idiom_futureTask_resultWrittenAfterTheRun", JDK,
                    "java.util.concurrent.FutureTask",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same task with the runner writing the result's field after the run "
                            + "completed it, unordered with the other threads' reads",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_futureTask_runByAThreadOfItsOwn", JDK,
                    "java.util.concurrent.FutureTask",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "one thread starts new Thread(task) around a FutureTask and the others get "
                            + "its result: get returns only after the callable finished on that "
                            + "thread, so its writes precede every read (#1350)"),

            new RecordingSubject("idiom_futureTask_readWithoutTheGet", JDK,
                    "java.util.concurrent.FutureTask",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same task with the others reading what the callable writes without "
                            + "the get, unordered with the started thread's write",
                    IssueSeverity.HIGH),

            // --- A bug on a thread the body starts and joins (#1339): the detectors that judge one
            //     event on the thread it happens on heard nothing from such a thread.

            new RecordingSubject("idiom_helperThread_sleepsAfterReleasingTheLock", JDK,
                    "java.util.concurrent.locks.ReentrantLock",
                    DetectorType.SLEEP_IN_LOCK, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "a thread the body starts and joins takes a lock, releases it and then "
                            + "sleeps. Nothing waits on a sleeping holder (#1339)"),

            new RecordingSubject("idiom_helperThread_sleepsUnderTheLock", JDK,
                    "java.util.concurrent.locks.ReentrantLock",
                    DetectorType.SLEEP_IN_LOCK, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same helper thread sleeping with the lock held: the bug is the same "
                            + "one thread start away from the worker",
                    IssueSeverity.MEDIUM),

            new RecordingSubject("idiom_helperThread_unlocksOnlyWhatTryLockTook", JDK,
                    "java.util.concurrent.locks.ReentrantLock",
                    DetectorType.TRY_LOCK_MISUSE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the body holds a lock, a thread it starts tries it, fails and unlocks "
                            + "nothing, the unlock sitting inside the branch tryLock guards "
                            + "(#1339)"),

            new RecordingSubject("idiom_helperThread_unlocksAfterAFailedTryLock", JDK,
                    "java.util.concurrent.locks.ReentrantLock",
                    DetectorType.TRY_LOCK_MISUSE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same helper thread ignoring what tryLock returned and unlocking a "
                            + "lock the body holds",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_helperThread_leavesCollectionToTheJvm", JDK,
                    "java.lang.System",
                    DetectorType.EXPLICIT_GC, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "a thread the body starts fills and clears its scratch space and asks "
                            + "for no collection (#1339)"),

            new RecordingSubject("idiom_helperThread_callsSystemGc", JDK,
                    "java.lang.System",
                    DetectorType.EXPLICIT_GC, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same helper thread calling System.gc() after it clears its scratch "
                            + "space",
                    IssueSeverity.LOW),

            new RecordingSubject("idiom_helperThread_releasesTheLockItTook", JDK,
                    "java.util.concurrent.locks.ReentrantLock",
                    DetectorType.LOCK_LEAKS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "a thread the body starts and joins takes a lock and releases it in a "
                            + "finally (#1339)"),

            new RecordingSubject("idiom_helperThread_endsHoldingTheLock", JDK,
                    "java.util.concurrent.locks.ReentrantLock",
                    DetectorType.LOCK_LEAKS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same helper thread ending with the lock held: the lock names a "
                            + "holder that has finished, so nothing can ever release it",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_helperThread_waitsInALoop", JDK,
                    "java.lang.Object",
                    DetectorType.SPURIOUS_WAKEUP_HAZARD, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "a thread the body starts waits for a flag in a while loop, so every "
                            + "wakeup re-checks it (#1339)"),

            new RecordingSubject("idiom_helperThread_waitsUnderAnIf", JDK,
                    "java.lang.Object",
                    DetectorType.SPURIOUS_WAKEUP_HAZARD, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same helper thread waiting under an if: it goes on after one "
                            + "wakeup with the flag unchecked",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_helperThread_awaitsALatchAtZero", JDK,
                    "java.util.concurrent.CountDownLatch",
                    DetectorType.COUNTDOWN_LATCH, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "a thread the body starts awaits a latch the body already counted "
                            + "down to zero (#1339)"),

            new RecordingSubject("idiom_helperThread_awaitsALatchOneCountShort", JDK,
                    "java.util.concurrent.CountDownLatch",
                    DetectorType.COUNTDOWN_LATCH, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same helper thread awaiting a latch created for two countdowns "
                            + "and given one: the await times out and nothing ever reaches zero",
                    IssueSeverity.CRITICAL),

            new RecordingSubject("idiom_helperThread_notifiesThenWaitsInALoop", JDK,
                    "java.lang.Object",
                    DetectorType.MISSED_SIGNAL, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "a thread the body starts notifies before anyone waits, then waits for a "
                            + "flag in a while loop, which re-tests what the notify announced (#1339)"),

            new RecordingSubject("idiom_helperThread_notifiesThenWaitsOnce", JDK,
                    "java.lang.Object",
                    DetectorType.MISSED_SIGNAL, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same helper thread notifying before anyone waits and then waiting "
                            + "once: the wait began after its signal was already lost",
                    IssueSeverity.CRITICAL),

            new RecordingSubject("idiom_helperThread_signalsThenAwaitsInALoop", JDK,
                    "java.util.concurrent.locks.Condition",
                    DetectorType.CONDITION_VARIABLES, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "a thread the body starts signals a condition before anyone awaits it, "
                            + "then awaits a flag in a while loop (#1339)"),

            new RecordingSubject("idiom_helperThread_signalsThenAwaitsOnce", JDK,
                    "java.util.concurrent.locks.Condition",
                    DetectorType.CONDITION_VARIABLES, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same helper thread signalling before anyone awaits and then "
                            + "awaiting once: the await began after its signal was already lost",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_helperThread_awaitsALatchItsStarterCounts", JDK,
                    "java.util.concurrent.CountDownLatch",
                    DetectorType.LATCH_MISUSE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "a thread the body starts awaits a latch the body then counts down, and "
                            + "the await returns (#1339)"),

            new RecordingSubject("idiom_helperThread_awaitsALatchNobodyCounts", JDK,
                    "java.util.concurrent.CountDownLatch",
                    DetectorType.LATCH_MISUSE, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same helper thread giving up on a latch nobody counts down: the "
                            + "await came back without the latch ever reaching zero",
                    IssueSeverity.CRITICAL),

            // --- An object passed through thenCompose, and state filled by forEachOrdered: the
            //     inner task's end and the order between the actions reached nobody.

            new RecordingSubject("idiom_thenCompose_innerTaskUpdatesTheResult", JDK,
                    "java.util.concurrent.CompletableFuture",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "a stage builds an object, thenCompose hands it to a second supplyAsync that "
                            + "updates it, and the body reads it after joining the composed "
                            + "stage, which completes when that second task does. Reported while "
                            + "the join received nothing of the task behind the inner future"),

            new RecordingSubject("idiom_thenCompose_twoInnerTasksUpdateTheResult", JDK,
                    IDIOM_LANE + "Tally39",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same function starting two tasks that both increment the object at "
                            + "once: nothing orders one task's updates against the other's",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_forEachOrdered_fillsAnArrayList", JDK,
                    "java.util.stream.Stream",
                    DetectorType.SHARED_COLLECTIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "a parallel stream adds to an ArrayList through forEachOrdered, whose "
                            + "action for one element happens-before the action for the next, "
                            + "whichever threads run them. Reported while the actions were "
                            + "ordered like forEach's"),

            new RecordingSubject("idiom_forEach_fillsAnArrayList", JDK,
                    "java.util.ArrayList",
                    DetectorType.SHARED_COLLECTIONS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same fill through forEach: the pool's threads add to the list at once",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_forEachOrdered_sumsIntoAPlainField", JDK,
                    "java.util.stream.IntStream",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "a parallel stream sums into a plain field through forEachOrdered, one "
                            + "action after the other"),

            new RecordingSubject("idiom_forEach_sumsIntoAPlainField", JDK,
                    IDIOM_LANE + "Tally39",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same sum through forEach: read, add and store from several pool "
                            + "threads at once, losing updates",
                    IssueSeverity.HIGH),

            // --- Elements read by another name than get, peek or iterator (#1294): the reads
            //     the agent did not weave received nothing of what the add published.

            new RecordingSubject("idiom_vector_elementReadThroughFirstElement", JDK,
                    "java.util.Vector",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "one thread adds a built element to a Vector, the others read it "
                            + "through firstElement(). The collection orders the build before each "
                            + "read (#1294)"),

            new RecordingSubject("idiom_vector_elementFilledInAfterTheAdd", JDK,
                    "java.util.Vector",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same collection with the element's field written after the add "
                            + "published it: the write and the other threads' reads are "
                            + "unordered",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_stack_elementReadThroughPeek", JDK,
                    "java.util.Stack",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "one thread pushes a built element on a Stack, the others read it "
                            + "through peek(). The collection orders the build before each "
                            + "read (#1294)"),

            new RecordingSubject("idiom_stack_elementFilledInAfterThePush", JDK,
                    "java.util.Stack",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same collection with the element's field written after the push "
                            + "published it: the write and the other threads' reads are "
                            + "unordered",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_skipListSet_elementReadThroughFirst", JDK,
                    "java.util.concurrent.ConcurrentSkipListSet",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "one thread adds a built element to a sorted concurrent set, the others read it "
                            + "through first(). The collection orders the build before each "
                            + "read (#1294)"),

            new RecordingSubject("idiom_skipListSet_elementFilledInAfterTheAdd", JDK,
                    "java.util.concurrent.ConcurrentSkipListSet",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same collection with the element's field written after the add "
                            + "published it: the write and the other threads' reads are "
                            + "unordered",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_copyOnWriteList_elementReadThroughToArray", JDK,
                    "java.util.concurrent.CopyOnWriteArrayList",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "one thread adds a built element to a copy-on-write list, the others read it "
                            + "through toArray(T[]). The collection orders the build before each "
                            + "read (#1294)"),

            new RecordingSubject("idiom_copyOnWriteList_elementFilledInAfterTheAdd", JDK,
                    "java.util.concurrent.CopyOnWriteArrayList",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same collection with the element's field written after the add "
                            + "published it: the write and the other threads' reads are "
                            + "unordered",
                    IssueSeverity.HIGH),

            // --- Elements read through listIterator(), elements() and search (#1294): the
            //     reads the agent did not weave received nothing of what the add or put published.

            new RecordingSubject("idiom_copyOnWriteList_elementReadThroughListIterator", JDK,
                    "java.util.concurrent.CopyOnWriteArrayList",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "one thread adds a built element to a copy-on-write list, the others read it "
                            + "through listIterator(). The collection orders the build before each "
                            + "read (#1294)"),

            new RecordingSubject("idiom_copyOnWriteList_listIteratedElementFilledInLate", JDK,
                    "java.util.concurrent.CopyOnWriteArrayList",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same collection with the element's field written after the add "
                            + "published it: the write and the other threads' reads are "
                            + "unordered",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_hashtable_valueReadThroughElements", JDK,
                    "java.util.Hashtable",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "one thread puts a built value in a Hashtable, the others read it "
                            + "through elements(). The collection orders the build before each "
                            + "read (#1294)"),

            new RecordingSubject("idiom_hashtable_enumeratedValueFilledInLate", JDK,
                    "java.util.Hashtable",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same map with the element's field written after the put "
                            + "published it: the write and the other threads' reads are "
                            + "unordered",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_concurrentMap_valueReadThroughSearch", JDK,
                    "java.util.concurrent.ConcurrentHashMap",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "one thread puts a built value in a ConcurrentHashMap, the others read it "
                            + "through search(1, ...). The collection orders the build before each "
                            + "read (#1294)"),

            new RecordingSubject("idiom_concurrentMap_searchedValueFilledInLate", JDK,
                    "java.util.concurrent.ConcurrentHashMap",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same map with the element's field written after the put "
                            + "published it: the write and the other threads' reads are "
                            + "unordered",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_concurrentMap_valueReadThroughSearchValues", JDK,
                    "java.util.concurrent.ConcurrentHashMap",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "one thread puts a built value in a ConcurrentHashMap, the others read it "
                            + "through searchValues(1, ...). The collection orders the build before "
                            + "each read (#1375)"),

            new RecordingSubject("idiom_concurrentMap_searchValuesValueFilledInLate", JDK,
                    "java.util.concurrent.ConcurrentHashMap",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same map with the element's field written after the put "
                            + "published it: the write and the other threads' reads are "
                            + "unordered",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_concurrentMap_objectPublishedAsKey", JDK,
                    "java.util.concurrent.ConcurrentHashMap",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "one thread puts a built object in a ConcurrentHashMap as the key, the others "
                            + "read it through a keySet() for-each. The put publishes its key as it "
                            + "does its value (#1294)"),

            new RecordingSubject("idiom_concurrentMap_keyFilledInLate", JDK,
                    "java.util.concurrent.ConcurrentHashMap",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same map with the key's field written after the put "
                            + "published it: the write and the other threads' reads are "
                            + "unordered",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_skipListMap_valueReadThroughFirstEntry", JDK,
                    "java.util.concurrent.ConcurrentSkipListMap",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "one thread puts a built value in a sorted concurrent map, the others "
                            + "read it through firstEntry().getValue(). The map orders the "
                            + "build before each read (#1294)"),

            new RecordingSubject("idiom_skipListMap_valueFilledInAfterThePut", JDK,
                    "java.util.concurrent.ConcurrentSkipListMap",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same sorted map with the value's field written after the put "
                            + "published it: the write and the other threads' reads are "
                            + "unordered",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_concurrentHashMap_valuesReadThroughEntrySet", JDK,
                    "java.util.concurrent.ConcurrentHashMap",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "one thread puts a built value, the others loop over entrySet() and read "
                            + "each entry's value. The map orders the build before each "
                            + "read (#1294)"),

            new RecordingSubject("idiom_concurrentHashMap_entryValueFilledInAfterThePut", JDK,
                    "java.util.concurrent.ConcurrentHashMap",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same entrySet() loop with the value's field written after the put "
                            + "published it: the write and the other threads' reads are "
                            + "unordered",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_atomicFlag_publishesPlainData", JDK,
                    "java.util.concurrent.atomic.AtomicBoolean",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "one writer per round writes plain data and then sets an AtomicBoolean, and "
                            + "every reader spins on get before it reads the data: the set is a "
                            + "volatile write and the get that saw it a volatile read (#1315)"),

            new RecordingSubject("idiom_atomicFlag_setBeforeTheData", JDK,
                    "java.util.concurrent.atomic.AtomicBoolean",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same code with the flag set first and the data written after it, so a "
                            + "reader that saw the flag reads data nothing ordered",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_sharedFormat_perThreadFormatsABigDecimal", JDK,
                    "java.text.DecimalFormat",
                    DetectorType.SHARED_DECIMAL_FORMAT, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same call on a DecimalFormat held in a ThreadLocal, so no instance is "
                            + "reached by two threads"),

            new RecordingSubject("idiom_sharedFormat_formatsABigDecimal", JDK,
                    "java.text.DecimalFormat",
                    DetectorType.SHARED_DECIMAL_FORMAT, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "one static DecimalFormat formats a BigDecimal on every thread through "
                            + "Format.format(Object), the call a BigDecimal takes; it drives the "
                            + "same digit list format(double) does (#1319)",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_sharedMessageFormat_underItsMonitor", JDK,
                    "java.text.MessageFormat",
                    DetectorType.SHARED_DECIMAL_FORMAT, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same call inside synchronized (format), the external synchronization "
                            + "the javadoc asks for"),

            new RecordingSubject("idiom_sharedMessageFormat_formats", JDK,
                    "java.text.MessageFormat",
                    DetectorType.SHARED_DECIMAL_FORMAT, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "one static MessageFormat formats on every thread. Its javadoc states that "
                            + "message formats are not synchronized, and it formats a number "
                            + "argument through a NumberFormat it owns (#1319)",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_guardedHandOff_receiverUsesItOutsideTheMonitor", JDK,
                    IDIOM_LANE + "GuardedBox",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "one thread fills a mail and stores it in a field under a lock; the others "
                            + "take it under the same lock and read it outside the monitor. A "
                            + "taker has the mail only because the store put it there (#1247)"),

            new RecordingSubject("idiom_guardedHandOff_takerSkipsTheMonitor", JDK,
                    IDIOM_LANE + "GuardedBox",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same hand-off with the takers reading the field without the lock: the "
                            + "racy read of the reference orders nothing",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_guardedHandOff_throughSynchronizedMethods", JDK,
                    IDIOM_LANE + "GuardedBox",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the same hand-off through synchronized put and take methods of the box, "
                            + "both holding its own monitor (#1247)"),

            new RecordingSubject("idiom_guardedHandOff_giverWritesAfterTheHandOff", JDK,
                    IDIOM_LANE + "GuardedBox",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same methods with the giver writing the mail again after putting it: "
                            + "that write comes after what the takers acquired",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_pooledHandOff_nextOwnerTakesItUnderTheMonitor", JDK,
                    IDIOM_LANE + "ScratchPool",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "every thread takes a scratch object from a pool array under the array's "
                            + "monitor, fills it, and puts it back under the same monitor: the "
                            + "next owner has it only because the last one put it there (#1596)"),

            new RecordingSubject("idiom_pooledHandOff_ownerKeepsUsingItAfterGivingItBack", JDK,
                    IDIOM_LANE + "ScratchPool",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same pool with each owner writing the scratch again after putting it "
                            + "back: that write comes after what the next owner acquired",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_lockedPool_nextOwnerTakesItUnderTheLock", JDK,
                    IDIOM_LANE + "LockedPool",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "the pool above under a ReentrantLock, its array read and written only in "
                            + "helpers that run under their caller's lock, as Druid's are (#1723)"),

            new RecordingSubject("idiom_lockedPool_ownerKeepsUsingItAfterGivingItBack", JDK,
                    IDIOM_LANE + "LockedPool",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same pool with each owner writing the scratch again after putting it back",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_futureTask_runByAThreadInheritingNothing", JDK,
                    "java.util.concurrent.FutureTask",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "row 40 with the thread built by new Thread(group, task, name, stackSize, "
                            + "false), whose task the agent could not reach under the flag (#1442)"),

            new RecordingSubject("idiom_futureTask_inheritingNothingReadWithoutTheGet", JDK,
                    "java.util.concurrent.FutureTask",
                    DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "the same task and thread with the others reading what the callable writes "
                            + "without the get",
                    IssueSeverity.HIGH),

            new RecordingSubject("idiom_iterator_onePerThread", JDK,
                    "java.util.Iterator",
                    DetectorType.SHARED_ITERATOR, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_STAY_SILENT,
                    "every thread walks one immutable list with a for-each, an iterator of its own"),

            new RecordingSubject("idiom_iterator_sharedByEveryThread", JDK,
                    "java.util.Iterator",
                    DetectorType.SHARED_ITERATOR, Contract.NOT_THREAD_SAFE,
                    RecordingSubject.Expectation.MUST_FIRE,
                    "every thread checks hasNext and takes next from one iterator per round, one "
                            + "cursor between them (#1309)",
                    IssueSeverity.HIGH)
    );

    /**
     * Idiom rows whose body calls the manual recording API, each with the reason.
     *
     * <p>Every other body in the lane records nothing, and {@link IdiomRowPremise} fails the lane
     * if one does. A row belongs here only when no woven call site can show its detector the
     * idiom, so the body has to say what it did, the way a user following
     * {@code AsyncTestContext} would.
     */
    private static final Map<String, String> IDIOM_MANUAL_API_ROWS = Map.ofEntries(
            Map.entry("idiom_synchronizedCheckThenAct_onAConcurrentHashMap",
                    "the row is the registered VERDICT evidence for the detector and predates its "
                            + "agent feed: the woven containsKey and put now reach it too, and the "
                            + "agent-pair lane measures that path, while this row keeps the "
                            + "recording that made the pair deterministic"),
            Map.entry("idiom_synchronizedCheckThenAct_withoutTheMonitor",
                    "the twin of the row above, recording the same pair the same way"),
            Map.entry("idiom_threadLocalRandom_currentOnEveryThread",
                    "the agent does not weave ThreadLocalRandom.current(), so the obtain and the "
                            + "use are reported by the body"),
            Map.entry("idiom_threadLocalRandom_capturedByOneThread",
                    "the twin of the row above, recording the same obtain and use"),
            Map.entry("idiom_sharedRandom_drawnByEveryThread",
                    "the agent does not weave java.util.Random, so the draw is reported by the "
                            + "body"),
            Map.entry("idiom_sharedRandom_splittableDrawnByEveryThread",
                    "the twin of the row above, on the SplittableRandom recording API"),
            Map.entry("idiom_digestHolderPool_checkoutDeclared",
                    "the taker declares the checkout with AsyncTestContext.ownershipTaken, as the "
                            + "API documents for this shape (#747); the only way to silence the "
                            + "pool before #1752, and it must stay silent now the undeclared row is"),
            Map.entry("idiom_digestHolderPool_declaredButPeeked",
                    "the twin of the row above, making the same declaration"),
            Map.entry("idiom_checkThenAct_everyCallerPutsTheRoundsOneInstance",
                    "a check-then-act is no single call, and only the caller knows what it put, "
                            + "so the body records the pair with its value"),
            Map.entry("idiom_checkThenAct_everyCallerPutsItsOwnInstance",
                    "the twin of the row above, recording the same pair the same way")
    );

    /**
     * Correct idioms that still draw a finding from the detector they name, each with the reason.
     *
     * <p>A row here is correct code the happens-before model does not see yet, so its named detector still
     * reports on it. {@link CorpusGates#checkIdiomLane} holds each entry to that in both
     * directions: the row must still draw the finding, and the day a fix makes it silent the run
     * fails until the entry is deleted, so a closed gap cannot stay listed as open.
     */
    private static final Map<String, String> IDIOM_KNOWN_GAPS = Map.of();

    private static final Map<String, Subject> BY_METHOD = SUBJECTS.stream()
            .collect(Collectors.toUnmodifiableMap(Subject::testMethod, Function.identity()));

    private Corpus() {
    }

    static List<Subject> subjects() {
        return SUBJECTS;
    }

    static Subject byTestMethod(String testMethod) {
        return BY_METHOD.get(testMethod);
    }

    static long count(Contract contract) {
        return SUBJECTS.stream().filter(subject -> subject.contract() == contract).count();
    }

    /**
     * {@return the paired subjects of {@code lane}}
     *
     * <p>Both pair lanes are the same measurement over a different feed, so everything downstream
     * of the subject list - the report, the per-subject outcome gate, the exposure denominators -
     * is written once against this and reads the same either way.
     */
    static List<RecordingSubject> subjectsFor(CorpusLane lane) {
        if (lane == CorpusLane.AGENT_PAIRS_LIBRARY_EXCLUDED) {
            // The library rows only: a JDK row calls the JDK from the test file, so excluding the
            // libraries from weaving says nothing about where its finding came from.
            return AGENT_SUBJECTS.stream()
                    .filter(Corpus::wovenCallSiteIsInsideTheLibrary)
                    .toList();
        }
        if (lane == CorpusLane.IDIOMS) {
            return IDIOM_SUBJECTS;
        }
        return lane == CorpusLane.AGENT_PAIRS ? AGENT_SUBJECTS : RECORDING_SUBJECTS;
    }

    /** {@return the idiom rows that call the manual API, each with the reason it has to} */
    static Map<String, String> idiomManualApiRows() {
        return IDIOM_MANUAL_API_ROWS;
    }

    /** {@return the correct idiom rows still pinned as reporting, each with the reason} */
    static Map<String, String> idiomKnownGaps() {
        return IDIOM_KNOWN_GAPS;
    }

    /** {@return the detectors the idiom lane's manual-API rows record to} */
    static Set<DetectorType> idiomRecordedDetectors() {
        return IDIOM_SUBJECTS.stream()
                .filter(subject -> IDIOM_MANUAL_API_ROWS.containsKey(subject.testMethod()))
                .map(RecordingSubject::detector)
                .collect(Collectors.toCollection(() -> EnumSet.noneOf(DetectorType.class)));
    }

    /**
     * Agent rows whose subject type comes from a library but whose woven call site is the test
     * body (#692).
     *
     * <p>Lane five assumes a library row's finding comes from a call woven inside the library, so
     * with the library excluded the row must go silent. A hand-off is the other way round: the
     * woven {@code offer} and {@code poll} sit in the body, where the weaver matches the queue's
     * interface by name, and they are what excuses the second thread, so excluding the library
     * changes nothing and the firing row keeps firing. Such a row measures the real library type,
     * not library bytecode. It is kept out of lane five and out of {@link LibraryReach}, the two
     * places that claim the latter, and is an ordinary agent pair everywhere else.
     */
    private static final Set<String> BODY_CALL_SITE_ROWS = Set.of(
            "agent_jctoolsHandOff_offererWritesAfterTheOffer",
            "agent_jctoolsHandOff_offererLetsGo",
            "agent_nettyThread_sleepsOnAnEventLoopThread",
            "agent_nettyThread_sleepsOnAnOrdinaryThread",
            "agent_nettyThread_runBlockingOnAnEventLoopThread",
            "agent_nettyThread_runBlockingOnAnOrdinaryThread",
            "agent_kotlinMutex_lockedAgainByItsHolder",
            "agent_kotlinMutex_unlockedBetweenLocks",
            "agent_coroutineCancel_caughtAndReturned",
            "agent_coroutineCancel_caughtAndRethrown",
            "agent_coroutineLaunch_globalScopeOutlivesTheTest",
            "agent_coroutineLaunch_childOfRunBlocking",
            "agent_flowEmit_twoLaunchesIntoOneCollector",
            "agent_flowEmit_oneCollectorPerLaunch",
            "agent_channelSend_leftWaiting",
            "agent_channelSend_channelCancelled",
            "agent_jniCall_sleepOnTheVirtualWorker",
            "agent_jniCall_sleepOnAPlatformThread",
            "agent_genericObjectPool_readAfterReturn",
            "agent_genericObjectPool_readBeforeReturn");

    /**
     * What the named detector's report must mention on a row whose library draws other findings
     * from the same detector (#1707).
     *
     * <p>AtomicityValidator also lists JGroups' own header and buffer fields on the sending row, so
     * "it fired" would hold with the defective counter unreported.
     */
    private static final Map<String, String> REQUIRED_EVIDENCE = Map.of(
            "agent_jgroupsSend_everyThreadBumpsTheCounter",
            "org.jgroups.protocols.pbcast.NAKACK2.num_messages_sent:");

    /** {@return per firing row, the text its detector's report must contain} */
    static Map<String, String> requiredEvidence() {
        return REQUIRED_EVIDENCE;
    }

    /** {@return whether {@code subject}'s finding is claimed to come from a call woven inside its library} */
    static boolean wovenCallSiteIsInsideTheLibrary(RecordingSubject subject) {
        return !subject.library().startsWith("jdk:")
                && !BODY_CALL_SITE_ROWS.contains(subject.testMethod());
    }

    /** {@return the detectors {@code lane} pairs, which is its whole denominator} */
    static Set<DetectorType> pairedDetectors(CorpusLane lane) {
        return subjectsFor(lane).stream()
                .map(RecordingSubject::detector)
                .collect(Collectors.toCollection(() -> EnumSet.noneOf(DetectorType.class)));
    }

    /** {@return the subject of {@code lane} for {@code testMethod}, or {@code null}} */
    static RecordingSubject pairByTestMethod(CorpusLane lane, String testMethod) {
        return subjectsFor(lane).stream()
                .filter(subject -> subject.testMethod().equals(testMethod))
                .findFirst()
                .orElse(null);
    }

    /** {@return the recording lane's subjects} */
    static List<RecordingSubject> recordingSubjects() {
        return RECORDING_SUBJECTS;
    }

    /** {@return the detectors the recording lane records to, which is its whole denominator} */
    static Set<DetectorType> recordedDetectors() {
        return RECORDING_SUBJECTS.stream()
                .map(RecordingSubject::detector)
                .collect(Collectors.toCollection(() -> EnumSet.noneOf(DetectorType.class)));
    }

    /** {@return the subject for {@code testMethod} from any lane of rows, or {@code null}} */
    static RecordingSubject recordingByTestMethod(String testMethod) {
        // Every lane of rows, not just the recording one. Searching only RECORDING_SUBJECTS
        // silently restricted META-INF/async-test/verdict-evidence-corpus to recording rows: an
        // agent-lane pair could not back a tier at all, because the gate resolving the file's ids
        // would report the row as not existing. The idiom lane was left out the same way, so a
        // detector whose lock pair lives there could only cite a weaker one (#828). All three
        // lanes hold their rows to their stated outcomes on every run; the two kinds of idiom row
        // that lane does not hold to silence are refused as a silent half by CorpusGates.
        return java.util.stream.Stream.of(RECORDING_SUBJECTS, AGENT_SUBJECTS, IDIOM_SUBJECTS)
                .flatMap(List::stream)
                .filter(subject -> subject.testMethod().equals(testMethod))
                .findFirst()
                .orElse(null);
    }

    /**
     * {@return the lane whose rows declare {@code testMethod}, or {@code null} for none}
     *
     * <p>An agent-pair row answers {@link CorpusLane#AGENT_PAIRS}, including the library rows the
     * library-excluded lane re-runs: that lane declares no rows of its own.
     */
    static CorpusLane laneOf(String testMethod) {
        for (CorpusLane lane : List.of(CorpusLane.RECORDING, CorpusLane.AGENT_PAIRS, CorpusLane.IDIOMS)) {
            if (pairByTestMethod(lane, testMethod) != null) {
                return lane;
            }
        }
        return null;
    }
}

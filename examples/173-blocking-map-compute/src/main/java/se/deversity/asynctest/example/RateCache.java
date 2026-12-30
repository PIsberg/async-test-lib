package se.deversity.asynctest.example;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;

/**
 * Keeps exchange rates, each fetched once.
 *
 * <p>{@link #rateFetchedInTheMap} lets the map call the service. The map keeps the currency's bin
 * locked until the answer is there, and a bin holds other currencies too. {@link #rate} is the fix:
 * the function only stores a future, and the caller waits for it outside the map.
 */
public final class RateCache {

    /** The exchange rate service, a remote call. */
    public interface Service {
        double fetch(String currency);
    }

    private final Map<String, Double> rates = new ConcurrentHashMap<>();
    private final Map<String, CompletableFuture<Double>> pending = new ConcurrentHashMap<>();
    private final Executor executor;

    public RateCache(Executor executor) {
        this.executor = executor;
    }

    /** The bug: the remote call runs with the bin locked. */
    public double rateFetchedInTheMap(String currency, Service service) {
        return rates.computeIfAbsent(currency, service::fetch);
    }

    /** The fix: still one fetch per currency, and nobody waits but its own callers. */
    public double rate(String currency, Service service) {
        return pending.computeIfAbsent(currency,
                c -> CompletableFuture.supplyAsync(() -> service.fetch(c), executor)).join();
    }

    /** The maps, for a test to name in a record. */
    Map<?, ?> fetchedInTheMap() {
        return rates;
    }

    Map<?, ?> fetchedOutside() {
        return pending;
    }
}

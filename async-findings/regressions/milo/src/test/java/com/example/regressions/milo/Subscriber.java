package com.example.regressions.milo;

import org.eclipse.milo.opcua.sdk.client.OpcUaClient;
import org.eclipse.milo.opcua.sdk.client.SessionActivityListener;
import org.eclipse.milo.opcua.sdk.client.UaSession;
import org.eclipse.milo.opcua.sdk.client.subscriptions.EventFilterBuilder;
import org.eclipse.milo.opcua.sdk.client.subscriptions.OpcUaMonitoredItem;
import org.eclipse.milo.opcua.sdk.client.subscriptions.OpcUaSubscription;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;

import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;

/**
 * One client with one event subscription on the server object, publishing every 100 ms as in the
 * report's runs, recording the message of every event it receives and every time its session
 * becomes active again.
 */
final class Subscriber implements OpcUaSubscription.SubscriptionListener {

    final OpcUaClient client;
    private final Set<String> received = ConcurrentHashMap.newKeySet();
    private final Semaphore active = new Semaphore(0);

    Subscriber(OpcUaClient client) throws Exception {
        this.client = client;
        client.addSessionActivityListener(new SessionActivityListener() {
            @Override
            public void onSessionActive(UaSession session) {
                active.release();
            }
        });
        var subscription = new OpcUaSubscription(client, 100.0);
        subscription.setSubscriptionListener(this);
        subscription.create();
        var filter = new EventFilterBuilder().select(NodeIds.BaseEventType, new QualifiedName(0, "Message")).build();
        var item = OpcUaMonitoredItem.newEventItem(NodeIds.Server, filter);
        item.setQueueSize(uint(1024));
        subscription.addMonitoredItem(item);
        subscription.synchronizeMonitoredItems();
        if (!item.getCreateResult().map(StatusCode::isGood).orElse(false)) {
            throw new IllegalStateException("event item not created: " + item.getCreateResult());
        }
        active.drainPermits();
    }

    boolean received(String message) {
        return received.contains(message);
    }

    /** Forgets earlier reconnects, so {@link #awaitReconnected} waits for the next one. */
    void expectReconnect() {
        active.drainPermits();
    }

    void awaitReconnected() throws InterruptedException {
        if (!active.tryAcquire(60, TimeUnit.SECONDS)) {
            throw new IllegalStateException("the client did not reactivate its session within 60 s");
        }
    }

    @Override
    public void onEventReceived(OpcUaSubscription subscription, List<OpcUaMonitoredItem> items, List<Variant[]> fields) {
        for (Variant[] f : fields) {
            received.add(String.valueOf(((LocalizedText) f[0].value()).text()));
        }
    }

    void disconnect() {
        try {
            client.disconnectAsync().get(5, TimeUnit.SECONDS);
        } catch (Exception ignored) {
            // the server is going away with it
        }
    }
}

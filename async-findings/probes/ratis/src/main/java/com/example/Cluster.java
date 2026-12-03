package com.example;

import java.io.File;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.apache.ratis.client.RaftClient;
import org.apache.ratis.conf.RaftProperties;
import org.apache.ratis.grpc.GrpcConfigKeys;
import org.apache.ratis.protocol.Message;
import org.apache.ratis.protocol.RaftClientReply;
import org.apache.ratis.protocol.RaftGroup;
import org.apache.ratis.protocol.RaftGroupId;
import org.apache.ratis.protocol.RaftPeer;
import org.apache.ratis.retry.RetryPolicies;
import org.apache.ratis.server.RaftServer;
import org.apache.ratis.server.RaftServerConfigKeys;
import org.apache.ratis.util.TimeDuration;
import java.util.concurrent.TimeUnit;

/** Three Ratis peers over gRPC on localhost, in one JVM, each with its own storage directory. */
public class Cluster implements AutoCloseable {
    public final RaftGroup group;
    private final List<RaftPeer> peers = new ArrayList<>();
    private final File[] storage = new File[3];
    private final int[] ports = new int[3];
    public final RaftServer[] servers = new RaftServer[3];
    public final Counter[] counters = new Counter[3];
    private final boolean linearizable;

    public Cluster(boolean linearizable) throws Exception {
        this.linearizable = linearizable;
        for (int i = 0; i < 3; i++) {
            try (ServerSocket s = new ServerSocket(0)) {
                ports[i] = s.getLocalPort();
            }
            storage[i] = Files.createTempDirectory("ratis" + i).toFile();
            peers.add(RaftPeer.newBuilder().setId("n" + i).setAddress(new InetSocketAddress("127.0.0.1", ports[i])).build());
        }
        group = RaftGroup.valueOf(RaftGroupId.valueOf(UUID.randomUUID()), peers);
        for (int i = 0; i < 3; i++) start(i, true);
    }

    private RaftProperties properties(int i) {
        RaftProperties p = new RaftProperties();
        RaftServerConfigKeys.setStorageDir(p, List.of(storage[i]));
        GrpcConfigKeys.Server.setPort(p, ports[i]);
        RaftServerConfigKeys.Rpc.setTimeoutMin(p, TimeDuration.valueOf(300, TimeUnit.MILLISECONDS));
        RaftServerConfigKeys.Rpc.setTimeoutMax(p, TimeDuration.valueOf(600, TimeUnit.MILLISECONDS));
        if (linearizable) RaftServerConfigKeys.Read.setOption(p, RaftServerConfigKeys.Read.Option.LINEARIZABLE);
        return p;
    }

    public void start(int i, boolean format) throws Exception {
        counters[i] = new Counter();
        servers[i] = RaftServer.newBuilder().setServerId(peers.get(i).getId()).setGroup(group).setProperties(properties(i))
                .setStateMachine(counters[i])
                .setOption(format ? org.apache.ratis.server.storage.RaftStorage.StartupOption.FORMAT : org.apache.ratis.server.storage.RaftStorage.StartupOption.RECOVER)
                .build();
        servers[i].start();
    }

    public int leader() throws Exception {
        for (int i = 0; i < 3; i++) {
            if (servers[i] != null && servers[i].getDivision(group.getGroupId()).getInfo().isLeaderReady()) return i;
        }
        return -1;
    }

    public RaftClient client() {
        return RaftClient.newBuilder().setProperties(new RaftProperties()).setRaftGroup(group)
                .setRetryPolicy(RetryPolicies.retryUpToMaximumCountWithFixedSleep(100, TimeDuration.valueOf(100, TimeUnit.MILLISECONDS)))
                .build();
    }

    public static long number(RaftClientReply reply) {
        if (!reply.isSuccess()) throw new IllegalStateException("refused: " + reply.getException());
        return Long.parseLong(reply.getMessage().getContent().toStringUtf8());
    }

    public static long increment(RaftClient client) throws Exception {
        return number(client.io().send(Message.valueOf("INCREMENT")));
    }

    public static long read(RaftClient client) throws Exception {
        return number(client.io().sendReadOnly(Message.valueOf("GET")));
    }

    /** counter value, applied index/committed index and lifecycle state of one peer. */
    public String describe(int i) throws Exception {
        var division = servers[i].getDivision(group.getGroupId());
        return counters[i].value() + "(applied " + division.getInfo().getLastAppliedIndex() + "/committed "
                + division.getRaftLog().getLastCommittedIndex() + "/log " + division.getRaftLog().getNextIndex() + " "
                + division.getInfo().getLifeCycleState() + " " + division.getInfo().getCurrentRole() + ")";
    }

    @Override
    public void close() throws Exception {
        for (RaftServer s : servers) if (s != null) s.close();
    }
}

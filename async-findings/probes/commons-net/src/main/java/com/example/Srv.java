package com.example;

import java.nio.file.*;
import java.util.List;
import org.apache.ftpserver.FtpServer;
import org.apache.ftpserver.FtpServerFactory;
import org.apache.ftpserver.ftplet.Authority;
import org.apache.ftpserver.listener.ListenerFactory;
import org.apache.ftpserver.usermanager.impl.BaseUser;
import org.apache.ftpserver.usermanager.impl.WritePermission;

/** An embedded Apache FtpServer on a free port with user u/p and a temp home directory. */
public final class Srv implements AutoCloseable {
    public final FtpServer server;
    public final int port;
    public final Path home;

    public Srv() throws Exception {
        home = Files.createTempDirectory("cnet");
        try (var s = new java.net.ServerSocket(0)) { port = s.getLocalPort(); }
        var lf = new ListenerFactory(); lf.setPort(port);
        var sf = new FtpServerFactory(); sf.addListener("default", lf.createListener());
        var cc = new org.apache.ftpserver.ConnectionConfigFactory(); cc.setMaxLogins(1000); cc.setMaxAnonymousLogins(1000); cc.setMaxThreads(0);
        sf.setConnectionConfig(cc.createConnectionConfig());
        var user = new BaseUser(); user.setName("u"); user.setPassword("p"); user.setHomeDirectory(home.toString());
        user.setAuthorities(List.of((Authority) new WritePermission()));
        user.setMaxIdleTime(300);
        sf.getUserManager().save(user);
        server = sf.createServer(); server.start();
    }

    @Override public void close() throws Exception {
        server.stop();
        try (var w = Files.walk(home)) { w.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete()); }
    }
}

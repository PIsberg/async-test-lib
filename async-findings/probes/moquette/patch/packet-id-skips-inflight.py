#!/usr/bin/env python3
"""Candidate fix: do not give a new publish a packet id that is still in the in-flight window.
Usage: packet-id-skips-inflight.py <Session.java in> <Session.java out>"""
import sys

source = open(sys.argv[1], encoding="utf-8").read()
for old in ("int packetId = localMqttConnectionRef.nextPacketId();", "int sendPacketId = mqttConnection.nextPacketId();"):
    assert source.count(old) == 1, old
source = source.replace("int packetId = localMqttConnectionRef.nextPacketId();", "int packetId = freePacketId(localMqttConnectionRef);")
source = source.replace("int sendPacketId = mqttConnection.nextPacketId();", "int sendPacketId = freePacketId(mqttConnection);")
anchor = "    private boolean canSkipQueue("
assert source.count(anchor) == 1
source = source.replace(anchor, """    private int freePacketId(MQTTConnection connection) {
        int packetId = connection.nextPacketId();
        while (inflightWindow.containsKey(packetId)) {
            packetId = connection.nextPacketId();
        }
        return packetId;
    }

""" + anchor)
open(sys.argv[2], "w", encoding="utf-8", newline="\n").write(source)

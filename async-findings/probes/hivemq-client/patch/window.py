# Candidate fix, for confirming the cause: when a QoS 1/2 publish completes, run the outgoing handler again not only while
# resends remain but also while publishes are waiting in the queue.
#   python -I patch/window.py <directory with the extracted 1.4.2 sources>
import sys, pathlib
p = pathlib.Path(sys.argv[1]) / 'com/hivemq/client/internal/mqtt/handler/publish/outgoing/MqttOutgoingQosHandler.java'
s = p.read_text(encoding='utf-8').replace('\r\n', '\n')
old = """            packetIdentifiers.resize(sendMaximum);
        }

        if (resendPending != null) {"""
new = """            packetIdentifiers.resize(sendMaximum);
        }

        if ((resendPending != null) || (queuedCounter.get() > 0)) {"""
assert s.count(old) == 1
p.write_text(s.replace(old, new), encoding='utf-8', newline='\n')

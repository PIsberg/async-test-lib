# Candidate fix, for confirming the cause: a QoS 1 PUBLISH redelivered (DUP) on a resumed session while the first copy is
# still waiting to be acknowledged is the same message; keep the queued copy instead of queueing a second one.
#   python -I patch/redelivery.py <directory with the extracted 1.4.2 sources>
import sys, pathlib
p = pathlib.Path(sys.argv[1]) / 'com/hivemq/client/internal/mqtt/handler/publish/incoming/MqttIncomingQosHandler.java'
s = p.read_text(encoding='utf-8').replace('\r\n', '\n')
old = "                } else { // resent message or new message because session state on server differs, can not distinguish\n"
new = ("                } else if (publish.isDup()) {\n"
       "                    prevPublishWithFlows.connectionIndex = connectionIndex;\n"
       + old)
assert s.count(old) == 1
p.write_text(s.replace(old, new), encoding='utf-8', newline='\n')

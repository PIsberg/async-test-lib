# Candidate fix, for confirming the cause: check the per-response limit before taking a packet off the queue, in both
# long-polling encoders.
#   python -I patch/packet_limit.py <directory with the extracted 2.0.14 sources>
import sys, pathlib
p = pathlib.Path(sys.argv[1]) / 'com/corundumstudio/socketio/protocol/PacketEncoder.java'
s = p.read_text(encoding='utf-8').replace('\r\n', '\n')
old = """            Packet packet = packets.poll();
            if (packet == null || i == limit) {"""
new = """            Packet packet = i == limit ? null : packets.poll();
            if (packet == null) {"""
assert s.count(old) == 2, s.count(old)
p.write_text(s.replace(old, new), encoding='utf-8', newline='\n')

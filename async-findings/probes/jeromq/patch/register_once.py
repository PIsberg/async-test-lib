# Candidate fix, for confirming the cause: a failed inproc bind must leave the existing endpoint in place.
#   python -I patch/register_once.py <directory with the extracted 0.6.0 sources>
import sys, pathlib
p = pathlib.Path(sys.argv[1]) / 'zmq/Ctx.java'
s = p.read_text(encoding='utf-8').replace('\r\n', '\n')
old = 'inserted = endpoints.put(addr, endpoint);'
assert s.count(old) == 1
p.write_text(s.replace(old, 'inserted = endpoints.putIfAbsent(addr, endpoint);'), encoding='utf-8', newline='\n')

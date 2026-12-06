# Candidate fix, for confirming the cause: when a RESUME arrives while the session still has an active connection, close
# that connection now instead of waiting for it to be noticed as dead.
#   python -I patch/replace_active.py <directory with the extracted 1.1.5 sources>
import sys, pathlib
p = pathlib.Path(sys.argv[1]) / 'io/rsocket/resume/ServerRSocketSession.java'
s = p.read_text(encoding='utf-8').replace('\r\n', '\n')
old = """    if (WIP.getAndIncrement(this) != 0) {
      return;
    }
"""
new = """    if (WIP.getAndIncrement(this) != 0) {
      resumableConnection.disconnect();
      return;
    }
"""
assert s.count(old) == 1
p.write_text(s.replace(old, new), encoding='utf-8', newline='\n')

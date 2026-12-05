# Candidate fix, for confirming the cause: make "add to the room's set" and "drop the empty set" atomic per key.
#   python -I patch/room_map.py <directory with the extracted 2.0.14 sources>
import sys, pathlib, re
p = pathlib.Path(sys.argv[1]) / 'com/corundumstudio/socketio/namespace/Namespace.java'
s = p.read_text(encoding='utf-8').replace('\r\n', '\n')

def body(name, new):
    global s
    start = s.index('private <K, V> void %s(ConcurrentMap<K, Set<V>> map' % name)
    brace = s.index('{', start)
    depth, i = 0, brace
    while True:
        depth += {'{': 1, '}': -1}.get(s[i], 0)
        if depth == 0:
            break
        i += 1
    s = s[:brace] + new + s[i + 1:]

body('join', """{
        map.compute(key, (k, clients) -> {
            Set<V> set = clients != null ? clients
                    : Collections.newSetFromMap(PlatformDependent.<V, Boolean>newConcurrentHashMap());
            set.add(value);
            return set;
        });
    }""")
body('leave', """{
        map.computeIfPresent(room, (k, clients) -> {
            clients.remove(sessionId);
            return clients.isEmpty() ? null : clients;
        });
    }""")
p.write_text(s, encoding='utf-8', newline='\n')

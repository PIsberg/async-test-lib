"""cancel() on a response future that is already done changes nothing and returns false.

Run with python -I on a directory holding the extracted async-http-client 3.0.15 sources.
"""
import pathlib, sys

p = pathlib.Path(sys.argv[1]) / 'org/asynchttpclient/netty/NettyResponseFuture.java'
s = p.read_text(encoding='utf-8').replace('\r\n', '\n')
old = '    public boolean cancel(boolean force) {\n        releasePartitionKeyLock();'
assert s.count(old) == 1
s = s.replace(old, '    public boolean cancel(boolean force) {\n        if (isDone != 0) {\n            return false;\n        }\n        releasePartitionKeyLock();')
p.write_text(s, encoding='utf-8')

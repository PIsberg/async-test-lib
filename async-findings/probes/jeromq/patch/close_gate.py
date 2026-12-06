# Candidate fix, for confirming the cause: ZContext.createSocket and the closing of managed sockets exclude each other,
# and a socket cannot be added once destroy() has begun.
#   python -I patch/close_gate.py <directory with the extracted 0.6.0 sources>
import sys, pathlib
p = pathlib.Path(sys.argv[1]) / 'org/zeromq/ZContext.java'
s = p.read_text(encoding='utf-8').replace('\r\n', '\n')

def swap(old, new):
    global s
    assert s.count(old) == 1, old
    s = s.replace(old, new)

swap("""    public void destroy()
    {
        for (Socket socket : sockets) {
            socket.internalClose();
        }
        sockets.clear();
""", """    private final Object gate = new Object();
    private boolean destroying;

    public void destroy()
    {
        synchronized (gate) {
            destroying = true;
            for (Socket socket : sockets) {
                socket.internalClose();
            }
            sockets.clear();
        }
""")
start = s.index('    public Socket createSocket(SocketType type)\n')
end = s.index('return socket;', start)
body = s[start:end]
body = body.replace("""        // Create and register socket
        Socket socket = new Socket(this, type);""", """        // Create and register socket
        synchronized (gate) {
        if (destroying) {
            throw new zmq.ZError.CtxTerminatedException();
        }
        Socket socket = new Socket(this, type);""")
assert 'synchronized (gate)' in body
s = s[:start] + body + 'return socket;\n        }' + s[end + len('return socket;'):]
p.write_text(s, encoding='utf-8', newline='\n')

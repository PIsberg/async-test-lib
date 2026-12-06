# Candidate fixes, for confirming the causes: (timer) the retry timer decides under the pendingRequests lock, and reports no
# timeout for a request whose response has arrived; (cancel) cancel() also removes a retry that was
# registered while it waited for the request being retried.
# A second argument, 'timer' or 'cancel', applies one of the two.
#   python -I patch/snmp.py <directory with the extracted 3.13.2 sources>
import sys, pathlib
p = pathlib.Path(sys.argv[1]) / 'org/snmp4j/Snmp.java'
s = p.read_text(encoding='utf-8').replace('\r\n', '\n')
only = sys.argv[2] if len(sys.argv) > 2 else 'both'   # both, timer or cancel

def swap(old, new):
    global s
    assert s.count(old) == 1, (old, s.count(old))
    s = s.replace(old, new)

import re
if only != 'timer':
    swap("""            PendingRequest<?> pendingRequest = pendingRequests.remove(pending);
            if (pendingRequest != null) {
""", """            PendingRequest<?> pendingRequest;
            // a retry registered while this waited for its predecessor's monitor is removed on the next pass
            while ((pendingRequest = pendingRequests.remove(pending)) != null) {
""")
if only != 'cancel':
    m = re.search(r'( +)synchronized \(pendingRequests\) \{\s*(?://[^\n]*\n\s*)*this\.pendingRetry = \(!finished\) && \(retryCount > 0\) && \(!responseReceived\);\s*\}', s)
    assert m, 'retry decision not found'
    pad = m.group(1)
    s = s[:m.start()] + pad + 'boolean answered;\n' + pad + 'synchronized (pendingRequests) {\n' + pad + '    answered = responseReceived;\n' + pad + '    this.pendingRetry = (!finished) && (retryCount > 0) && (!answered);\n' + pad + '    if (!this.pendingRetry) {\n' + pad + '        pendingRequests.remove(m_key);\n' + pad + '    }\n' + pad + '}' + s[m.end():]
    swap('else if (!finished) {\n                    // request timed out', 'else if (!finished && !answered) {\n                    // request timed out') if 'else if (!finished) {\n                    // request timed out' in s else None
    if '!finished && !answered' not in s:
        s, n = re.subn(r'\} else if \(!finished\) \{', '} else if (!finished && !answered) {', s)
        assert n == 1, n
p.write_text(s, encoding='utf-8', newline='\n')

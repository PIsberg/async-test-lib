# Candidate fixes, for confirming the causes: (1) the retry timestamp is written before the state says OPEN; (2) in half
# open, only the call that was admitted as the probe decides the next state.
#   python -I patch/breaker.py <directory with the extracted 1.8.10 sources> [order] [probe]
import sys, pathlib
base = pathlib.Path(sys.argv[1]) / 'com/alibaba/csp/sentinel/slots/block/degrade/circuitbreaker'
which = sys.argv[2:] or ['order', 'probe']

def swap(name, old, new, count=1):
    p = base / name
    s = p.read_text(encoding='utf-8').replace('\r\n', '\n')
    assert s.count(old) == count, (name, old, s.count(old))
    p.write_text(s.replace(old, new), encoding='utf-8', newline='\n')

if 'order' in which:
    swap('AbstractCircuitBreaker.java', """        if (currentState.compareAndSet(prev, State.OPEN)) {
            updateNextRetryTimestamp();
""", """        updateNextRetryTimestamp();
        if (currentState.compareAndSet(prev, State.OPEN)) {
""")
    swap('AbstractCircuitBreaker.java', """        if (currentState.compareAndSet(State.HALF_OPEN, State.OPEN)) {
            updateNextRetryTimestamp();
""", """        updateNextRetryTimestamp();
        if (currentState.compareAndSet(State.HALF_OPEN, State.OPEN)) {
""")
if 'probe' in which:
    swap('AbstractCircuitBreaker.java', 'protected volatile long nextRetryTimestamp;', 'protected volatile long nextRetryTimestamp;\n    protected volatile Entry probe;')
    swap('AbstractCircuitBreaker.java', 'Entry entry = context.getCurEntry();\n            entry.whenTerminate', 'Entry entry = context.getCurEntry();\n            probe = entry;\n            entry.whenTerminate')
    for name in ('ExceptionCircuitBreaker.java', 'ResponseTimeCircuitBreaker.java'):
        p = base / name
        s = p.read_text(encoding='utf-8').replace('\r\n', '\n')
        start = s.index('public void onRequestComplete(Context context) {')
        at = s.index('handleStateChange', start)
        s = s[:at] + 'if (currentState.get() == State.HALF_OPEN && entry != probe) {\n            return;\n        }\n        ' + s[at:]
        p.write_text(s, encoding='utf-8', newline='\n')

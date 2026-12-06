# Candidate fixes, for confirming the causes: (list) an iterator does not unlink an entry a second time, and a new head
# has no predecessor; (interrupt) a dispatcher clears an interrupt a handler left behind unless the bus is stopping.
#   python -I patch/bus.py <directory with the extracted 1.3.2 sources>
import sys, pathlib
base = pathlib.Path(sys.argv[1]) / 'net/engio/mbassy'

def swap(name, old, new):
    p = base / name
    s = p.read_text(encoding='utf-8').replace('\r\n', '\n')
    assert s.count(old) == 1, (name, old, s.count(old))
    p.write_text(s.replace(old, new), encoding='utf-8', newline='\n')

swap('common/AbstractConcurrentSet.java', """                    head = head.next();
                    //oldHead.clear();""", """                    ((Entry<T>) listelement).removed = true;
                    head = head.next();
                    if (head != null) head.predecessor = null;
                    //oldHead.clear();""")
swap('common/AbstractConcurrentSet.java', """        private Entry<T> predecessor;""", """        Entry<T> predecessor;
        boolean removed;""")
swap('common/AbstractConcurrentSet.java', """        public void remove() {
            if (predecessor != null) {""", """        public void remove() {
            if (removed) return;
            removed = true;
            if (predecessor != null) {""")
swap('common/WeakConcurrentSet.java', """                        if (orphaned  == head) {
                            head = head.next();
                        }""", """                        if (orphaned  == head) {
                            head = head.next();
                            if (head != null) ((Entry<T>) head).predecessor = null;
                        }""")
swap('bus/AbstractSyncAsyncMessageBus.java', """    protected AbstractSyncAsyncMessageBus(IBusConfiguration configuration) {""", """    private volatile boolean stopping;

    protected AbstractSyncAsyncMessageBus(IBusConfiguration configuration) {""")
swap('bus/AbstractSyncAsyncMessageBus.java', """                            publication.execute();""", """                            publication.execute();
                            if (!stopping) Thread.interrupted();""")
swap('bus/AbstractSyncAsyncMessageBus.java', """    public void shutdown() {
        for""", """    public void shutdown() {
        stopping = true;
        for""")

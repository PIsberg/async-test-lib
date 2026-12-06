# Candidate fixes, for confirming the causes: (shutdown) a pending cancel is completed when the job returns during a
# shutdown; (remove) remove checks and removes under the lock schedule uses; (schedule) a job is not visible to cancel
# until it is planned.
#   python -I patch/scheduler.py <directory with the extracted 2.5.0 sources>
import sys, pathlib
p = pathlib.Path(sys.argv[1]) / 'com/coreoz/wisp/Scheduler.java'
s = p.read_text(encoding='utf-8').replace('\r\n', '\n')

def swap(old, new):
    global s
    assert s.count(old) == 1, (old, s.count(old))
    s = s.replace(old, new)

swap("""		if(shuttingDown) {
			return;
		}
		synchronized (this) {
			scheduleNextExecution(jobToRun);""", """		if(shuttingDown) {
			CompletableFuture<Job> pending = cancelHandles.remove(jobToRun.name());
			if(pending != null) {
				pending.complete(jobToRun);
			}
			return;
		}
		synchronized (this) {
			scheduleNextExecution(jobToRun);""")
swap("""	public void remove(String jobName) {
		Job jobToRemove""", """	public void remove(String jobName) {
		synchronized (indexedJobsByName) {
		Job jobToRemove""")
swap("""		indexedJobsByName.remove(jobName);
	}""", """		indexedJobsByName.remove(jobName);
		}
	}""")
swap('public Job schedule(String nullableName, Runnable runnable, Schedule when) {', 'public synchronized Job schedule(String nullableName, Runnable runnable, Schedule when) {')
p.write_text(s, encoding='utf-8', newline='\n')

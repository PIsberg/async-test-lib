# Candidate fix for the remove() race alone: remove only the job whose status was checked. The index is a
# ConcurrentHashMap, so the conditional remove is atomic, and a job schedule() put there after the check stays.
#   python -I patch/remove_if_same.py <directory with the extracted 2.5.0 sources>
import sys, pathlib
p = pathlib.Path(sys.argv[1]) / 'com/coreoz/wisp/Scheduler.java'
s = p.read_text(encoding='utf-8').replace('\r\n', '\n')
old = '\t\tindexedJobsByName.remove(jobName);\n\t}'
assert s.count(old) == 1, s.count(old)
s = s.replace(old, '\t\tindexedJobsByName.remove(jobName, jobToRemove);\n\t}')
p.write_text(s, encoding='utf-8', newline='\n')

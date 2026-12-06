"""Reads the open attribute once, so a concurrent removal or a missed read cannot unbox null.

Run with python -I on a directory holding the extracted spring-retry 2.0.13 sources.
"""
import pathlib, sys

p = pathlib.Path(sys.argv[1]) / 'org/springframework/retry/policy/CircuitBreakerRetryPolicy.java'
s = p.read_text(encoding='utf-8').replace('\r\n', '\n')
old = 'if (!hasAttribute(CIRCUIT_OPEN) || (Boolean) getAttribute(CIRCUIT_OPEN) == false) {'
assert s.count(old) == 1
s = s.replace(old, 'Boolean wasOpen = (Boolean) getAttribute(CIRCUIT_OPEN);\n\t\t\t\t\tif (wasOpen == null || !wasOpen) {')
p.write_text(s, encoding='utf-8')

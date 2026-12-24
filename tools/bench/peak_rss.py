#!/usr/bin/env python3
"""Run a command and print its peak resident memory (MB) and wall time to stderr."""
import resource, subprocess, sys, time
t = time.time()
rc = subprocess.call(sys.argv[1:])
ru = resource.getrusage(resource.RUSAGE_CHILDREN)
print(f"peak_rss_mb={ru.ru_maxrss/1024:.1f} wall_s={time.time()-t:.2f} cpu_s={ru.ru_utime+ru.ru_stime:.2f}", file=sys.stderr)
sys.exit(rc)

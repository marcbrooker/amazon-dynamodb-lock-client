#!/usr/bin/env python3
"""Mutants of the TLA+ model, each of which TLC must reject.

A model that is too weak, or an invariant that checks nothing, would still pass TLC. Each mutant here is a plausible
mistake in the protocol (a lease that starts late, a condition without the RVN check, a holder that keeps a released
lock, ...). The script applies each one to a copy of verification/tla, runs TLC on the small configuration, and
requires a violation of MutualExclusion. A mutant that survives is a gap in the model or its invariant.

    scripts/tla_mutants.py
    scripts/tla_mutants.py --only waiter-steals-at-lease

Needs JDK 11+ (JAVA_HOME or --java-home) and tla2tools.jar (--tla-jars, default ~/.local/opt/tla).
"""
import argparse
import os
import shutil
import subprocess
import sys
import tempfile
import time

SPEC = 'LockProtocol.tla'
CFG = 'SmallFixed.cfg'

MUTANTS = [
    ('acquire-lease-starts-at-reply', 'an acquire handle counts its lease from the reply',
     SPEC, 'lookup |-> req[i].st, lease |-> req[i].lease, rvn |-> i, rlq |-> FALSE]]',
     'lookup |-> now, lease |-> req[i].lease, rvn |-> i, rlq |-> FALSE]]'),
    ('heartbeat-lease-starts-at-reply', 'a heartbeat counts the new lease from the reply',
     SPEC, '![req[i].h].lookup = req[i].st,', '![req[i].h].lookup = now,'),
    ('waiter-steals-at-lease', 'a waiter steals once a full lease has passed, not more',
     SPEC, 'now - obsT[ClientOf(a)][r] > obsL[ClientOf(a)][r]', 'now - obsT[ClientOf(a)][r] >= obsL[ClientOf(a)][r]'),
    ('holder-trusts-one-more-tick', 'a handle stays live one tick past its lease',
     SPEC, 'now - hd[h].lookup <= hd[h].lease', 'now - hd[h].lookup <= hd[h].lease + 1'),
    ('expired-steal-ignores-rvn', 'taking an expired lock does not check the RVN',
     SPEC, '      [] OTHER             -> rec.ex /\\ rec.rvn = q.cond',
     '      [] q.kind = "acqExp" -> rec.ex\n      [] OTHER             -> rec.ex /\\ rec.rvn = q.cond'),
    ('heartbeat-ignores-rvn', 'a heartbeat does not check the RVN',
     SPEC, '      [] OTHER             -> rec.ex /\\ rec.rvn = q.cond',
     '      [] q.kind = "hb"     -> rec.ex\n      [] OTHER             -> rec.ex /\\ rec.rvn = q.cond'),
    ('released-acquire-ignores-released', 'acquiring a released lock does not check it is released',
     SPEC, '[] q.kind = "acqRel" -> rec.ex /\\ rec.rel /\\ (q.cond = NoId \\/ rec.rvn = q.cond)',
     '[] q.kind = "acqRel" -> rec.ex /\\ (q.cond = NoId \\/ rec.rvn = q.cond)'),
    ('new-acquire-ignores-existing', 'acquiring a new lock does not check it is absent',
     SPEC, 'CASE q.kind = "acqNew" -> ~rec.ex', 'CASE q.kind = "acqNew" -> TRUE'),
    ('release-does-not-relinquish', 'releaseLock leaves the handle live until the write is answered',
     SPEC, '    /\\ hd\' = [hd EXCEPT ![h].rlq = TRUE]\n', '    /\\ UNCHANGED hd\n'),
    ('ok-for-a-lost-write', 'a write that was never applied can be answered ok',
     SPEC, 'IF req[i].state = "applied" THEN {"ok", "err", "ccf"} ELSE {"err", "ccf"}',
     'IF req[i].state = "applied" THEN {"ok", "err", "ccf"} ELSE {"ok", "err", "ccf"}'),
    ('no-heartbeat-shrink', 'bugs/shorter-heartbeat-lease-overlap.md: no shrink before a shorter heartbeat',
     CFG, 'HeartbeatShrink = TRUE', 'HeartbeatShrink = FALSE'),
]


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument('--only', action='append')
    ap.add_argument('--java-home', default=os.environ.get('JAVA_HOME'))
    ap.add_argument('--tla-jars', default=os.path.expanduser('~/.local/opt/tla'))
    ap.add_argument('--workers', default='auto')
    args = ap.parse_args()
    root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    src = os.path.join(root, 'verification', 'tla')
    java = os.path.join(args.java_home, 'bin', 'java') if args.java_home else 'java'
    jars = os.path.join(args.tla_jars, 'tla2tools.jar')
    results = []
    for name, what, fname, old, new in MUTANTS:
        if args.only and name not in args.only:
            continue
        work = tempfile.mkdtemp(prefix='tla-mutant-')
        try:
            for f in os.listdir(src):
                if f.endswith('.tla') or f.endswith('.cfg'):
                    shutil.copy(os.path.join(src, f), work)
            p = os.path.join(work, fname)
            text = open(p).read()
            if text.count(old) != 1:
                results.append((name, 'STALE', f'pattern matches {text.count(old)} times in {fname}'))
                print(f'STALE     {name}', flush=True)
                continue
            open(p, 'w').write(text.replace(old, new))
            t0 = time.time()
            out = subprocess.run([java, '-XX:+UseParallelGC', '-cp', jars, 'tlc2.TLC', '-workers', args.workers,
                                  '-deadlock', '-config', CFG, 'MCLockProtocol'],
                                 cwd=work, capture_output=True, text=True).stdout
            if 'Invariant MutualExclusion is violated' in out:
                steps = out.count('\nState ')
                verdict, detail = 'caught', f'MutualExclusion violated in {steps} steps'
            elif 'No error has been found' in out:
                verdict, detail = 'SURVIVED', what
            else:
                verdict, detail = 'ERROR', out[-600:]
            results.append((name, verdict, f'{detail} ({time.time() - t0:.0f}s)'))
            print(f'{verdict:9} {name}: {results[-1][2]}', flush=True)
        finally:
            shutil.rmtree(work, ignore_errors=True)
    caught = sum(1 for r in results if r[1] == 'caught')
    print(f'\n{caught}/{len(results)} model mutants caught')
    return 0 if caught == len(results) else 1


if __name__ == '__main__':
    sys.exit(main())

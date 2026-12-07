#!/usr/bin/env python3
"""Hand-written mutants of the lock client, each of which the simulation must catch.

Each mutant is a small, plausible mistake in the client's safety logic: start a lease late, steal without waiting,
drop the record-version check from a condition, undo one of the fixes in bugs/, and so on. For each one the script
applies the change in a scratch git worktree, runs the simulation and scenario tests, and expects at least one to
fail. A mutant that survives is a gap in the tests (or an equivalent mutant, which the table below says).

Mutants are applied by exact text replacement. If a pattern no longer matches the code exactly once, the mutant is
reported STALE and the run fails: update the pattern after changing the client.

The worktree is made from HEAD, so commit the code you want to test. Needs JDK 24+ (JAVA_HOME or --java-home).

    scripts/sim_mutants.py                 # all mutants, 300 seeds per mode
    scripts/sim_mutants.py --seeds 100     # quicker
    scripts/sim_mutants.py --only steal-without-waiting
    scripts/sim_mutants.py --list
"""
import argparse
import os
import shutil
import subprocess
import sys
import tempfile
import time

CLIENT = 'src/main/java/com/amazonaws/services/dynamodbv2/AmazonDynamoDBLockClient.java'
ITEM = 'src/main/java/com/amazonaws/services/dynamodbv2/LockItem.java'

PUT_WRITE = '''        final long lastUpdatedTime = this.clock.millisecondTime();
        try {
            this.dynamoDB.putItem(putItemRequest);
        } catch (final ConditionalCheckFailedException conditionalCheckFailedException) {
            if (!this.writtenByThisRequest(key, sortKey, recordVersionNumber)) {
                throw conditionalCheckFailedException;
            }
        }
'''
UPDATE_WRITE = PUT_WRITE.replace('putItem(putItemRequest)', 'updateItem(updateItemRequest)')


def after_write(block):
    """The same write, with the lease start taken after the call returns instead of before it is sent."""
    first, rest = block.split('\n', 1)
    return rest + first + '\n'


# (name, what it breaks, which property should catch it, [(file, old, new), ...])
MUTANTS = [
    ('acquire-put-lease-starts-after-write',
     'holder counts its lease from after the PutItem returns', 'P1 (lossy: slow calls)',
     [(CLIENT, PUT_WRITE, after_write(PUT_WRITE))]),
    ('acquire-update-lease-starts-after-write',
     'holder counts its lease from after the UpdateItem returns (updateExistingLockRecord)', 'P1 (lossy)',
     [(CLIENT, UPDATE_WRITE, after_write(UPDATE_WRITE))]),
    ('heartbeat-lease-starts-after-write',
     'heartbeat counts the new lease from after the UpdateItem returns', 'P1 (lossy)',
     [(CLIENT, 'lockItem.updateRecordVersionNumber(recordVersionNumber, lastUpdateOfLock,',
       'lockItem.updateRecordVersionNumber(recordVersionNumber, this.clock.millisecondTime(),')]),
    ('waiter-timer-starts-early',
     'a reader starts the lease timer a quarter lease before its read', 'P1',
     [(CLIENT, '        final long lookupTime = this.clock.millisecondTime();\n',
       '        final long lookupTime = this.clock.millisecondTime() - this.leaseDurationInMilliseconds / 4;\n')]),
    ('steal-without-waiting',
     'a waiter takes a lock as soon as it sees the same RVN twice', 'P1 (calm)',
     [(CLIENT, 'if (existingLockKnownExpired || lockTryingToBeAcquired.isExpired()) {', 'if (true) {')]),
    ('skip-wait-trusts-second-sight',
     'shouldSkipBlockingWait treats a lock seen twice as expired', 'P1 (calm)',
     [(CLIENT, 'return cachedLock.isExpired(this.clock.millisecondTime());', 'return true;')]),
    ('expired-steal-ignores-rvn',
     'taking an expired lock does not check the RVN is still the one that expired', 'P1 (lossy)',
     [(CLIENT, '            conditionalExpression = PK_EXISTS_AND_RVN_IS_THE_SAME_CONDITION;\n',
       '            conditionalExpression = "attribute_exists(#pk) AND (#rvn = :rvn OR attribute_exists(#rvn))";\n')]),
    ('release-ignores-rvn',
     'release checks the owner only, so an old handle releases a newer acquisition', 'P1/P5 (stale handles)',
     [(CLIENT, '''                if (this.sortKeyName.isPresent()) {
                    conditionalExpression = PK_EXISTS_AND_SK_EXISTS_AND_OWNER_NAME_SAME_AND_RVN_SAME_CONDITION;
                    expressionAttributeNames.put(SK_PATH_EXPRESSION_VARIABLE, sortKeyName.get());
                } else {
                    conditionalExpression = PK_EXISTS_AND_OWNER_NAME_SAME_AND_RVN_SAME_CONDITION;
                }

                final Map<String, AttributeValue> key = getItemKeys(lockItem);''',
       '''                if (this.sortKeyName.isPresent()) {
                    conditionalExpression = "attribute_exists(#pk) AND attribute_exists(#sk) AND (#rvn = :rvn OR attribute_exists(#rvn)) AND #on = :on";
                    expressionAttributeNames.put(SK_PATH_EXPRESSION_VARIABLE, sortKeyName.get());
                } else {
                    conditionalExpression = "attribute_exists(#pk) AND (#rvn = :rvn OR attribute_exists(#rvn)) AND #on = :on";
                }

                final Map<String, AttributeValue> key = getItemKeys(lockItem);''')]),
    ('heartbeat-ignores-rvn',
     'heartbeat checks the owner only', 'P1 (shared owner names, slow calls)',
     [(CLIENT, '''            if (this.sortKeyName.isPresent()) {
                conditionalExpression = PK_EXISTS_AND_SK_EXISTS_AND_OWNER_NAME_SAME_AND_RVN_SAME_CONDITION;
                expressionAttributeNames.put(SK_PATH_EXPRESSION_VARIABLE, sortKeyName.get());
            } else {
                conditionalExpression = PK_EXISTS_AND_OWNER_NAME_SAME_AND_RVN_SAME_CONDITION;
            }

            final String recordVersionNumber = this.generateRecordVersionNumber();''',
       '''            if (this.sortKeyName.isPresent()) {
                conditionalExpression = "attribute_exists(#pk) AND attribute_exists(#sk) AND (#rvn = :rvn OR attribute_exists(#rvn)) AND #on = :on";
                expressionAttributeNames.put(SK_PATH_EXPRESSION_VARIABLE, sortKeyName.get());
            } else {
                conditionalExpression = "attribute_exists(#pk) AND (#rvn = :rvn OR attribute_exists(#rvn)) AND #on = :on";
            }

            final String recordVersionNumber = this.generateRecordVersionNumber();''')]),
    ('holder-lease-doubled',
     'a handle stays live for twice its lease', 'P1',
     [(ITEM, 'return this.now() - l.lookupTime > l.duration;', 'return this.now() - l.lookupTime > 2 * l.duration;')]),
    ('heartbeat-writes-half-lease',
     'heartbeat stores half the lease the holder uses', 'P1',
     [(CLIENT, 'AttributeValue.builder().s(String.valueOf(leaseDurationToEnsureInMilliseconds)).build());',
       'AttributeValue.builder().s(String.valueOf(leaseDurationToEnsureInMilliseconds / 2)).build());')]),
    ('acquire-writes-half-lease',
     'acquire stores half the lease the holder uses', 'P1',
     [(CLIENT, 'item.put(LEASE_DURATION, AttributeValue.builder().s(String.valueOf(this.leaseDurationInMilliseconds)).build());',
       'item.put(LEASE_DURATION, AttributeValue.builder().s(String.valueOf(this.leaseDurationInMilliseconds / 2)).build());')]),
    ('eventually-consistent-read',
     'lock reads are not strongly consistent', 'fake rejects the read',
     [(CLIENT, '.consistentRead(true)', '.consistentRead(false)')]),
    ('heartbeat-period-quadrupled',
     'the background thread heartbeats four times less often', 'P5 (calm)',
     [(CLIENT, 'this.clock.sleep(Math.max(this.heartbeatPeriodInMilliseconds - timeElapsed, 0));',
       'this.clock.sleep(Math.max(4 * this.heartbeatPeriodInMilliseconds - timeElapsed, 0));')]),
    ('is-expired-ignores-release',
     'a released handle still reports live', 'P2',
     [(ITEM, '    public boolean isExpired() {\n        if (this.isReleased || this.relinquished) {',
       '    public boolean isExpired() {\n        if (false) {')]),
    ('waiter-skips-lease-wait-budget',
     'acquireLock no longer adds the lease to its wait budget', 'P6 (crashed holders)',
     [(CLIENT, 'millisecondsToWait += existingLock.get().getLeaseDuration();', 'millisecondsToWait += 0;')]),
    # Undo each fix in bugs/: the tests must notice.
    ('undo-fix-stale-handle-identity',
     'bugs/stale-handle-drops-newer-lock.md: remove locks by key again', 'P5 (calm), scenarios',
     [(CLIENT, '(id, current) -> current == lockItem ? null : current', '(id, current) -> null')]),
    ('undo-fix-relinquish',
     'bugs/failed-release-leaves-handle-live.md: do not relinquish on release', 'P1 (lossy), scenarios',
     [(CLIENT, '                lockItem.relinquish();\n', '')]),
    ('undo-fix-update-clears-data',
     'bugs/update-acquire-keeps-old-data.md: keep old data on an update-form acquire', 'P12, scenarios',
     [(CLIENT, '        if (newLockData.isPresent()) {\n            return updateExpression;\n        }\n',
       '        if (true) {\n            return updateExpression;\n        }\n')]),
    ('undo-fix-adopt-failed-heartbeat',
     'bugs/failed-heartbeat-applied-drops-lock.md: never adopt an earlier failed heartbeat', 'P15, scenarios',
     [(ITEM, '            if (h.recordVersionNumber.equals(recordVersionNumber)) {', '            if (false) {')]),
    ('undo-fix-late-acquire',
     'bugs/late-acquire-replaces-newer-lock.md: install an acquire answered after its lease', 'P15, scenarios',
     [(CLIENT, '''        if (lockItem.isExpired()) {
            // The answer came after the lease this acquire started had already run out, so another client, or
            // another thread of this one, may hold the lock now. Do not install it over a newer acquisition.
            throw new LockNotGrantedException("The lock's lease ran out before the acquire's answer arrived");
        }
        this.locks.put(lockItem.getUniqueIdentifier(), lockItem);
        this.notMyLocks.remove(lockItem.getUniqueIdentifier());
        this.tryAddSessionMonitor(lockItem.getUniqueIdentifier(), lockItem);
        return this.unlessClosed(lockItem);
    }

    /**''', '''        this.locks.put(lockItem.getUniqueIdentifier(), lockItem);
        this.notMyLocks.remove(lockItem.getUniqueIdentifier());
        this.tryAddSessionMonitor(lockItem.getUniqueIdentifier(), lockItem);
        return this.unlessClosed(lockItem);
    }

    /**''')]),
    ('undo-fix-close-acquire',
     'bugs/close-races.md: an acquire during close() keeps its lock', 'P18, scenarios',
     [(CLIENT, '''        if (!this.shuttingDown) {
            return lockItem;
        }''', '''        if (true) {
            return lockItem;
        }''')]),
    ('undo-fix-close-monitors',
     'bugs/close-races.md: close() leaves monitors of failed releases running', 'P18, scenarios',
     [(CLIENT, '''            for (final String name : new ArrayList<>(this.sessionMonitors.keySet())) {
                this.removeKillSessionMonitor(name);
            }''', '')]),
    ('undo-fix-getlock-view',
     'bugs/getlock-view-looks-held.md: a getLock view is not marked relinquished', 'P17, scenarios',
     [(CLIENT, '''                lockItem.get().relinquish();
''', '')]),
    ('undo-fix-besteffort',
     'bugs/besteffort-release-throws.md: bestEffort ignores client errors only', 'P16, scenarios',
     [(CLIENT, '''            } catch (final SdkException sdkException) {
                // ReleaseLockOptions.withBestEffort''', '''            } catch (final SdkClientException sdkException) {
                // ReleaseLockOptions.withBestEffort''')]),
    ('undo-fix-danger-at-lease-end',
     'bugs/session-monitor-misses-short-lease.md: danger zone only at the safe time', 'P9, scenarios',
     [(ITEM, '        return Math.min(untilDangerFromLease, untilExpiry);', '        return untilDangerFromLease;')]),
    ('undo-fix-second-release',
     'bugs/second-release-rewrites-data.md: release an already released handle again', 'scenarios',
     [(CLIENT, '''            if (lockItem.isReleased()) {
                // Already released by an earlier call that succeeded.''', '''            if (false) {
                // Already released by an earlier call that succeeded.''')]),
    ('undo-fix-read-back',
     'bugs/retried-write-reports-lost-lock.md: never treat a failed condition as our own write', 'scenarios',
     [(CLIENT, '            return ours;\n', '            return false;\n')]),
]

TESTS = 'LockSimTest#calm+lossy,BugScenarioTest,LeaseTimingTest'


def run(cmd, cwd, env, log):
    with open(log, 'w') as f:
        return subprocess.run(cmd, cwd=cwd, env=env, stdout=f, stderr=subprocess.STDOUT).returncode


def first_failure(log):
    with open(log, errors='replace') as f:
        for line in f:
            if 'failed: java.lang.AssertionError: ' in line:
                return line.split('failed: java.lang.AssertionError: ', 1)[1].strip()[:110]
            if line.startswith('[ERROR]   ') and 'LockSimTest' not in line:
                return line[10:].strip()[:110]
    return '(see log)'


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument('--seeds', type=int, default=300)
    ap.add_argument('--only', action='append')
    ap.add_argument('--list', action='store_true')
    ap.add_argument('--java-home', default=os.environ.get('JDK25_HOME') or os.environ.get('JAVA_HOME'))
    ap.add_argument('--keep', action='store_true', help='keep the scratch worktree')
    args = ap.parse_args()
    if args.list:
        for name, what, caught, _ in MUTANTS:
            print(f'{name:42} {what}  [{caught}]')
        return 0
    repo = subprocess.check_output(['git', 'rev-parse', '--show-toplevel'], text=True).strip()
    env = dict(os.environ)
    if args.java_home:
        env['JAVA_HOME'] = args.java_home
        env['PATH'] = os.path.join(args.java_home, 'bin') + os.pathsep + env['PATH']
    work = tempfile.mkdtemp(prefix='lock-mutants-', dir=os.environ.get('KIROCREW_SCRATCH') or None)
    tree = os.path.join(work, 'tree')
    subprocess.check_call(['git', '-C', repo, 'worktree', 'add', '--detach', '-q', tree, 'HEAD'])
    mvn = ['mvn', '-B', '-q', 'test', '-Dtest=' + TESTS, f'-Dsim.seeds={args.seeds}']
    results = []
    try:
        log = os.path.join(work, 'baseline.log')
        t0 = time.time()
        if run(mvn, os.path.join(tree, 'verification'), env, log) != 0:
            print(f'baseline failed: unmutated code does not pass; see {log}')
            return 2
        print(f'baseline passed in {time.time() - t0:.0f}s')
        for name, what, caught, edits in MUTANTS:
            if args.only and name not in args.only:
                continue
            originals = {}
            stale = None
            for path, old, new in edits:
                p = os.path.join(tree, path)
                text = originals.get(p) or open(p).read()
                originals.setdefault(p, text)
                current = open(p).read()
                if current.count(old) != 1:
                    stale = f'pattern matches {current.count(old)} times in {path}'
                    break
                open(p, 'w').write(current.replace(old, new))
            if stale:
                results.append((name, 'STALE', stale))
            else:
                log = os.path.join(work, name + '.log')
                t0 = time.time()
                rc = run(mvn, os.path.join(tree, 'verification'), env, log)
                verdict = 'caught' if rc != 0 else 'SURVIVED'
                results.append((name, verdict, (first_failure(log) if rc != 0 else caught) + f' ({time.time() - t0:.0f}s)'))
            for p, text in originals.items():
                open(p, 'w').write(text)
            print(f'{results[-1][1]:9} {name}: {results[-1][2]}', flush=True)
    finally:
        if not args.keep:
            subprocess.call(['git', '-C', repo, 'worktree', 'remove', '--force', tree])
            shutil.rmtree(work, ignore_errors=True)
        else:
            print('worktree kept at', tree)
    caught = sum(1 for r in results if r[1] == 'caught')
    print(f'\n{caught}/{len(results)} mutants caught')
    return 0 if caught == len(results) else 1


if __name__ == '__main__':
    sys.exit(main())

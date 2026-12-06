# The session monitor thread can die with IllegalStateException when the lock is released

**Severity:** Low (an uncaught exception and stack trace; no lock is lost)
**Properties:** P9 (session monitor), P10 (thread safety)
**Status:** fixed on this fork

## What happens

A lock acquired with `withSessionMonitor(...)` has a monitor thread that loops:
compute the time until the danger zone with
`lock.millisecondsUntilDangerZoneEntered()`, sleep, repeat, and run the
callback once the danger zone is reached.

`releaseLock` marks the item released (`markReleased()`) and only then
interrupts and joins the monitor thread. If the monitor thread wakes between
those two steps, `millisecondsUntilDangerZoneEntered()` throws
`IllegalStateException("Lock is already released")`. The monitor loop catches
only `InterruptedException`, so the thread dies with an uncaught exception and
the JVM's default handler prints its stack trace. An application with its own
default `UncaughtExceptionHandler` (common in services, which often log those
as errors or exit) sees an error for a normal release.

## Reproduction

`verification/src/fray/java/.../LockClientFrayTest#releaseRacesSessionMonitor`
(run with `cd verification && mvn test -Pfray -Dtest=LockClientFrayTest#releaseRacesSessionMonitor`).
Fray found the interleaving on its first iteration:

```
Error found at iter: 1, step: 6736
Error: java.lang.IllegalStateException: Lock is already released
  thrown in thread "pk:1:k|sk:null-sessionMonitor"
```

The simulation cannot find it: in the simulation threads switch only at
blocking points, and there is none between `markReleased()` and the interrupt.

## Cause

`AmazonDynamoDBLockClient.lockSessionMonitorChecker`: the loop treats a released
lock as impossible, but `releaseLock` makes it visible before it stops the
thread.

## Fix

The monitor loop catches `IllegalStateException`; if the lock is released, the
thread removes its own registration and exits quietly. Any other
`IllegalStateException` is rethrown as before.

## Upstream

A three-line change in `lockSessionMonitorChecker`. A plain JUnit test can show
it only by chance (the window is a few instructions wide), so the PR would
point to the Fray test or describe the interleaving.

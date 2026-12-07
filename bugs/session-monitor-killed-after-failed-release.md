# The heartbeat thread kills the monitor that a failed release keeps

**Severity:** Low
**Property:** P9
**Status:** fixed on this fork
**Found by:** Specular (candidate D-5)

## What happens

When `releaseLock` throws, it keeps the session monitor on purpose ("there may be existing clients that depend on the
monitor firing if they get exceptions from this method"). But if the heartbeat thread had copied `locks` before the
release, its next `sendHeartbeat` saw the relinquished item and killed that monitor.

## Fix

`sendHeartbeat`'s clean-up of an abandoned item leaves the monitor alone when the item was relinquished by a release
that did not complete. The simulation's P9 check covers it (a release that threw keeps the warning).

# The README says clock skew is safe; clock rate drift is not

**Severity:** Medium (documentation; users can rely on a guarantee that does not hold)
**Property:** P1, under assumption A2
**Status:** open; documentation fix proposed

## What happens

The README section "How we handle clock skew" says that because only relative
lease durations are stored, "even if two different machines disagree about what
time it is, they will still avoid clobbering each other's locks."

That is true for clock *offsets*. It is not true for clock *rates*. The holder
measures its lease on its own clock from just before its last heartbeat; a
waiter measures the same lease on its own clock from just after it saw that
heartbeat. If the waiter's clock runs faster than the holder's by a fraction ρ,
the waiter's lease ends up to about ρ × lease earlier in real time. With both
clocks off by ρ in opposite directions it is about 2ρ × lease. The library adds
no margin, so in that window both consider themselves the holder.

Clock rate errors of this size are not common on healthy hosts (NTP keeps them
to parts per million), but they do happen: VMs after a pause or migration,
`nanoTime` on some virtualized platforms, a host whose time daemon slews hard.

## Reproduction

`verification/.../LockSimTest#clockRateDriftBreaksMutualExclusion`: with clock
rates differing by 2 to 10 % and holders that crash, seed 93 of the drift mode
gives two live handles for one lock. The same seeds with equal rates pass.

## Proposed fix

Documentation: say that offsets are tolerated, rate differences are not, and
that callers who need margin should check `isExpired()` against a shorter
time (a session monitor's `safeTimeWithoutHeartbeat` does this) or use a
lease long compared with the work they protect.

A code option would be a configurable safety margin: the holder treats its lease
as `lease × (1 − ρ)`, or waiters wait `lease × (1 + ρ)`. That changes timing for
every user, so it is a question for upstream.

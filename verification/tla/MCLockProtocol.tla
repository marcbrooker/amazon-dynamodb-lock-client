------------------------- MODULE MCLockProtocol --------------------------
(* Model-checking instance: two clients, three threads (c1 has two). *)
EXTENDS LockInvariant

MCClientOf(a) == IF a = "a1" \/ a = "a2" THEN "c1" ELSE "c2"

\* Keep only states where every request id in use is below next (it always is; this helps TLC prune nothing
\* but documents the shape) and bound the number of outstanding calls to keep the state space small.
MCConstraint == next <= MaxId + 1
=============================================================================

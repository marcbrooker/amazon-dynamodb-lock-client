--------------------------------- MODULE MC ---------------------------------
(***************************************************************************)
(* Model-checking wrapper for base.tla. Fault outcomes are counter-bounded: *)
(*   lose   - a request that never reaches the table (Lose)                 *)
(*   err    - an "err" answer (lost response, HTTP 500, timeout)            *)
(*   ccfApp - a "ccf" answer to an applied write (SDK retry of an applied   *)
(*            attempt)                                                      *)
(*   rbFail - a failed read-back in writtenByThisRequest                    *)
(* Caller calls are bounded per thread by MaxCalls, close() by MaxClose.   *)
(* Reactive steps (apply, the steps inside a call, monitor wake-ups, the    *)
(* heartbeat loop) are not bounded.                                         *)
(***************************************************************************)
EXTENDS base, TLC

CONSTANTS MaxLose, MaxErr, MaxCcfApplied, MaxRbFail, MaxCalls, MaxClose

VARIABLES fc, calls

mcVars == <<vars, fc, calls>>

MCInit ==
    /\ Init
    /\ fc = [lose |-> 0, err |-> 0, ccfApp |-> 0, rbFail |-> 0, close |-> 0]
    /\ calls = [t \in Threads |-> 0]

\* Is this answer a fault outcome? ("ccf" to a write that failed its condition is not.)
IsErr(out) == out = "err"
IsCcfApplied(a, out) == out = "ccf" /\ st[a].rid \in Ids /\ req[st[a].rid].state = "applied"

MCReply(a, out) ==
    /\ IsErr(out) => fc.err < MaxErr
    /\ IsCcfApplied(a, out) => fc.ccfApp < MaxCcfApplied
    /\ fc' = [fc EXCEPT !.err = IF IsErr(out) THEN @ + 1 ELSE @,
                        !.ccfApp = IF IsCcfApplied(a, out) THEN @ + 1 ELSE @]
    /\ Replies(a, out)

MCReadBack(a, ok) ==
    /\ ~ok => fc.rbFail < MaxRbFail
    /\ fc' = [fc EXCEPT !.rbFail = IF ok THEN @ ELSE @ + 1]
    /\ ReadBacks(a, ok)

MCLose(i) ==
    /\ fc.lose < MaxLose
    /\ fc' = [fc EXCEPT !.lose = @ + 1]
    /\ Lose(i)

\* close() is bounded separately (MaxClose) so that hunts that do not target it can leave it out.
MCCallerStart(a) ==
    /\ calls[a] < MaxCalls
    /\ calls' = [calls EXCEPT ![a] = @ + 1]
    /\ \/ CallerCall(a) /\ UNCHANGED fc
       \/ /\ fc.close < MaxClose
          /\ fc' = [fc EXCEPT !.close = @ + 1]
          /\ CloseBegin(a)

MCNext ==
    \/ Tick /\ UNCHANGED <<fc, calls>>
    \/ \E i \in Ids : Apply(i) /\ UNCHANGED <<fc, calls>>
    \/ \E i \in Ids : MCLose(i) /\ UNCHANGED calls
    \/ \E h \in Ids : MonCheck(h) /\ UNCHANGED <<fc, calls>>
    \/ \E a \in Threads : MCCallerStart(a)
    \/ \E a \in Actors :
         \/ ActorStep(a) /\ UNCHANGED <<fc, calls>>
         \/ \E out \in {"ok", "err", "ccf"} : MCReply(a, out) /\ UNCHANGED calls
         \/ \E ok \in BOOLEAN : MCReadBack(a, ok) /\ UNCHANGED calls
    \/ \E c \in Clients : HbThreadStep(c) /\ UNCHANGED <<fc, calls>>

MCSpec == MCInit /\ [][MCNext]_mcVars

\* Model values and operator overrides used by the cfgs.
MCClientOf2(t) == IF t = "t1" \/ t = "t2" THEN "c1" ELSE "c2"
MCClientOf1(t) == "c1"
MCOwnerUnique(c) == c
MCOwnerShared(c) == "host"

\* Keep the state space finite and the search focused: every request id in use is below next.
MCConstraint == next <= MaxId + 1

\* Typing of the counters.
MCTypeOK == TypeOK /\ fc.lose <= MaxLose /\ fc.err <= MaxErr /\ fc.ccfApp <= MaxCcfApplied
            /\ fc.rbFail <= MaxRbFail /\ fc.close <= MaxClose /\ \A t \in Threads : calls[t] <= MaxCalls
=============================================================================

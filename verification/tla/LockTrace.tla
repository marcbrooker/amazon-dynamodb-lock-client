---------------------------- MODULE LockTrace -----------------------------
(***************************************************************************)
(* Trace validation: replays one simulation log (SimTrace) through the     *)
(* actions of LockProtocol. Every logged step must be a step the model     *)
(* allows, from the model's state at that point, and every "handle" line   *)
(* must match a live handle in the model exactly (RVN, lease start, lease). *)
(*                                                                         *)
(* TLC explores the few choices the log leaves open (whether a read-back   *)
(* was lost). The log is accepted if some behavior consumes all of it:     *)
(* TLC then reports the invariant NotDone as violated.                     *)
(*                                                                         *)
(*   TRACE=path/to/log.ndjson java -cp tla2tools.jar:CommunityModules-deps.jar \  *)
(*       tlc2.TLC -deadlock -config LockTrace.cfg LockTrace                  *)
(***************************************************************************)
EXTENDS LockProtocol, Json, IOUtils, TLC, Sequences

Log == ndJsonDeserialize(IOEnv.TRACE)

SetMax(S) == CHOOSE m \in S : \A x \in S : x <= m

TraceActors == {Log[i].a : i \in DOMAIN Log}
TraceClients == {Log[i].c : i \in DOMAIN Log}
TraceClientOf(a) == Log[CHOOSE i \in DOMAIN Log : Log[i].a = a].c
TraceMaxId == SetMax({1} \cup {Log[i].id : i \in DOMAIN Log})
TraceMaxTime == SetMax({0} \cup {Log[i].t : i \in DOMAIN Log})

VARIABLE l   \* the next log line to explain

L == Log[l]
Step == l' = l + 1

TraceInit == Init /\ l = 1 /\ TLCSet(1, 1)

ReadE ==
    /\ L.e = "read"
    /\ (IF rec.ex THEN rec.rvn ELSE NoId) = L.rvn   \* the client saw what the model's item holds
    /\ Read(L.a)

SendE ==
    /\ L.e = "send"
    /\ next = L.id
    /\ CASE L.kind = "acqNew" -> SendAcqNew(L.a, L.lease)
         [] L.kind = "acqRel" -> SendAcqRel(L.a, L.lease, L.cond)
         [] L.kind = "acqExp" -> SendAcqExp(L.a, L.lease, L.cond)
         [] L.kind = "hb"     -> \E h \in Ids : hd[h].ex /\ hd[h].rvn = L.cond /\ SendHb(L.a, h, L.lease)
         [] OTHER             -> \E h \in Ids : hd[h].ex /\ hd[h].rvn = L.cond /\ SendRel(L.a, h, L.kind)

ApplyE ==
    /\ L.e = "apply"
    /\ Apply(L.id)
    /\ req'[L.id].state = (IF L.ok THEN "applied" ELSE "failed")   \* the condition came out the same

LoseE ==
    /\ L.e = "lose"
    /\ Lose(L.id)

ReplyE ==
    /\ L.e = "reply"
    /\ busy[L.a] = L.id
    /\ Reply(L.a, L.out)

HandleE ==
    /\ L.e = "handle"
    /\ \E h \in Ids : /\ hd[h].ex /\ ~hd[h].rlq
                      /\ hd[h].rvn = L.rvn /\ hd[h].lookup = L.lookup /\ hd[h].lease = L.lease
    /\ UNCHANGED vars

TraceNext ==
    \/ /\ l <= Len(Log)
       /\ now < L.t
       /\ now' = L.t
       /\ UNCHANGED <<rec, next, req, hd, obsT, obsL, busy, rbWait, l>>
    \/ /\ l <= Len(Log)
       /\ now = L.t
       /\ ReadE \/ SendE \/ ApplyE \/ LoseE \/ ReplyE \/ HandleE
       /\ Step
    \/ \E a \in Actors : SkipReadBack(a) /\ UNCHANGED l

\* Violated exactly when the whole log has been explained.
NotDone == l <= Len(Log)

\* Records the furthest line reached, for the report when a log is rejected.
Progress == TLCSet(1, IF l' > TLCGet(1) THEN l' ELSE TLCGet(1))
Report == PrintT(<<"furthest line explained", TLCGet(1) - 1, "of", Len(Log)>>)
=============================================================================

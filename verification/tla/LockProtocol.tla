--------------------------- MODULE LockProtocol ---------------------------
(***************************************************************************)
(* The AmazonDynamoDBLockClient protocol for one lock, as the client       *)
(* implements it (docs/spec.md).                                           *)
(*                                                                         *)
(* One DynamoDB item, linearizable (A1). Clocks run at the same rate (A2), *)
(* so one global time `now` stands for every client's clock; offsets do    *)
(* not matter because only differences are used.                           *)
(*                                                                         *)
(* An actor is one thread. It makes one call at a time, as the client's    *)
(* threads do. A call is a request with a fresh id; a write's id is also   *)
(* the record version number (RVN) it writes, and RVNs are unique (A4).    *)
(* A request is applied at most once, at any time after it is sent, or     *)
(* never (lost). Its reply can disagree with what happened: an applied     *)
(* write can be answered with an error (lost response, HTTP 500) or with a *)
(* condition failure (an SDK retry of the applied attempt).               *)
(*                                                                         *)
(* A handle is a LockItem returned to the caller. It is named by the id of *)
(* the acquire that created it. It is live while not relinquished and      *)
(* now - lookup <= lease, which is LockItem.isExpired() negated.           *)
(*                                                                         *)
(* Owner names are not modeled: every condition that checks the owner also *)
(* checks the RVN, which is unique, so the owner check adds nothing (A3).  *)
(***************************************************************************)
EXTENDS Integers, FiniteSets

CONSTANTS
    Actors,      \* threads
    Clients,     \* lock client instances
    ClientOf(_), \* the client an actor belongs to
    Leases,      \* lease durations a write may carry
    MaxId,       \* bound on request ids (for model checking)
    MaxTime,     \* bound on time (for model checking)
    HeartbeatShrink  \* TRUE: a heartbeat that may shorten the lease shortens the handle's view first

Ids == 1..MaxId
NoId == 0
Time == 0..MaxTime
NoTime == -1

Kinds == {"acqNew", "acqRel", "acqExp", "hb", "rel", "del"}
Writes == {"acqNew", "acqRel", "acqExp", "hb"}   \* writes that set a new RVN
Acquires == {"acqNew", "acqRel", "acqExp"}

Absent == [ex |-> FALSE, rvn |-> NoId, lease |-> 0, rel |-> FALSE]
NoReq == [kind |-> "none", actor |-> CHOOSE a \in Actors : TRUE, h |-> NoId, cond |-> NoId,
          st |-> 0, lease |-> 0, state |-> "none", out |-> "none"]
NoHandle == [ex |-> FALSE, lookup |-> 0, lease |-> 0, rvn |-> NoId, rlq |-> FALSE]

VARIABLES
    now,     \* global time
    rec,     \* the lock item in DynamoDB
    next,    \* next fresh request id
    req,     \* req[i]: request i
    hd,      \* hd[h]: handle h (h is the id of the acquire that made it)
    obsT,    \* obsT[c][r]: when client c first read the record with RVN r, or NoTime
    obsL,    \* obsL[c][r]: the lease it read with it
    busy,    \* busy[a]: the request actor a is waiting on, or NoId
    rbWait   \* rbWait[a]: a write of actor a that got a condition failure and awaits its read-back, or NoId

vars == <<now, rec, next, req, hd, obsT, obsL, busy, rbWait>>

TypeOK ==
    /\ now \in Time
    /\ rec \in [ex : BOOLEAN, rvn : Ids \cup {NoId}, lease : Leases \cup {0}, rel : BOOLEAN]
    /\ next \in 1..(MaxId + 1)
    /\ req \in [Ids -> [kind : Kinds \cup {"none"}, actor : Actors, h : Ids \cup {NoId}, cond : Ids \cup {NoId},
                        st : Time, lease : Leases \cup {0},
                        state : {"none", "pending", "applied", "failed"},
                        out : {"none", "ok", "err", "ccf"}]]
    /\ hd \in [Ids -> [ex : BOOLEAN, lookup : Time, lease : Int, rvn : Ids \cup {NoId}, rlq : BOOLEAN]]
    /\ obsT \in [Clients -> [Ids -> Time \cup {NoTime}]]
    /\ obsL \in [Clients -> [Ids -> Leases \cup {0}]]
    /\ busy \in [Actors -> Ids \cup {NoId}]
    /\ rbWait \in [Actors -> Ids \cup {NoId}]

Init ==
    /\ now = 0
    /\ rec = Absent
    /\ next = 1
    /\ req = [i \in Ids |-> NoReq]
    /\ hd = [h \in Ids |-> NoHandle]
    /\ obsT = [c \in Clients |-> [r \in Ids |-> NoTime]]
    /\ obsL = [c \in Clients |-> [r \in Ids |-> 0]]
    /\ busy = [a \in Actors |-> NoId]
    /\ rbWait = [a \in Actors |-> NoId]

Live(h) == hd[h].ex /\ ~hd[h].rlq /\ now - hd[h].lookup <= hd[h].lease

Idle(a) == busy[a] = NoId /\ rbWait[a] = NoId

Min(x, y) == IF x <= y THEN x ELSE y

\* What the handle looks like once write i is known to have been applied.
Adopt(i) ==
    IF req[i].kind \in Acquires
    THEN [hd EXCEPT ![i] = [ex |-> TRUE, lookup |-> req[i].st, lease |-> req[i].lease, rvn |-> i, rlq |-> FALSE]]
    ELSE IF req[i].kind = "hb" /\ hd[req[i].h].rvn = req[i].cond
         THEN [hd EXCEPT ![req[i].h].lookup = req[i].st, ![req[i].h].lease = req[i].lease, ![req[i].h].rvn = i]
         ELSE hd

-----------------------------------------------------------------------------
(* Time *)

Tick ==
    /\ now < MaxTime
    /\ now' = now + 1
    /\ UNCHANGED <<rec, next, req, hd, obsT, obsL, busy, rbWait>>

-----------------------------------------------------------------------------
(* Reads: a consistent GetItem, taken as atomic at its linearization point.  *)
(* The client starts its timer when the answer arrives, which is later; the *)
(* model uses the earliest time it could, which is the stronger check.     *)
(* A read also answers a pending read-back (writtenByThisRequest).          *)

\* For a heartbeat i whose condition failed: j is an earlier heartbeat of the same handle, answered "err", with the
\* same condition (the handle's RVN when both were sent). The client remembers those and adopts one if the item holds it.
EarlierHb(i, j) ==
    /\ req[i].kind = "hb" /\ j \in Ids /\ j # i
    /\ req[j].kind = "hb" /\ req[j].h = req[i].h /\ req[j].out = "err" /\ req[j].cond = req[i].cond

Read(a) ==
    /\ busy[a] = NoId
    /\ LET c == ClientOf(a)
           i == rbWait[a]
       IN /\ IF rec.ex /\ obsT[c][rec.rvn] = NoTime
                THEN /\ obsT' = [obsT EXCEPT ![c][rec.rvn] = now]
                     /\ obsL' = [obsL EXCEPT ![c][rec.rvn] = rec.lease]
                ELSE UNCHANGED <<obsT, obsL>>
          /\ rbWait' = [rbWait EXCEPT ![a] = NoId]
          /\ IF i # NoId /\ rec.ex /\ ~rec.rel /\ (rec.rvn = i \/ EarlierHb(i, rec.rvn))
                THEN hd' = Adopt(rec.rvn)    \* our write, or an earlier failed heartbeat, was applied after all
                ELSE UNCHANGED hd
    /\ UNCHANGED <<now, rec, next, req, busy>>

-----------------------------------------------------------------------------
(* Sending a request. The lease start of a write is the send time `st`.     *)

NewReq(a, kind, h, cond, lease) ==
    /\ next <= MaxId
    /\ next' = next + 1
    /\ req' = [req EXCEPT ![next] = [kind |-> kind, actor |-> a, h |-> h, cond |-> cond, st |-> now,
                                     lease |-> lease, state |-> "pending", out |-> "none"]]
    /\ busy' = [busy EXCEPT ![a] = next]

\* A free lock: PutItem/UpdateItem with attribute_not_exists.
SendAcqNew(a, l) ==
    /\ Idle(a)
    /\ NewReq(a, "acqNew", NoId, NoId, l)
    /\ UNCHANGED <<now, rec, hd, obsT, obsL, rbWait>>

\* A released lock: condition isReleased, and with acquireReleasedLocksConsistently also the RVN it read.
SendAcqRel(a, l, r) ==
    /\ Idle(a)
    /\ IF r = NoId THEN TRUE ELSE obsT[ClientOf(a)][r] # NoTime
    /\ NewReq(a, "acqRel", NoId, r, l)
    /\ UNCHANGED <<now, rec, hd, obsT, obsL, rbWait>>

\* An expired lock: the client saw RVN r, and more than its lease has passed since.
SendAcqExp(a, l, r) ==
    /\ Idle(a)
    /\ obsT[ClientOf(a)][r] # NoTime
    /\ now - obsT[ClientOf(a)][r] > obsL[ClientOf(a)][r]
    /\ NewReq(a, "acqExp", NoId, r, l)
    /\ UNCHANGED <<now, rec, hd, obsT, obsL, rbWait>>

\* A heartbeat (background thread, sendHeartbeat, or ensure) for a live handle of this client, conditioned
\* on the handle's RVN. With HeartbeatShrink the handle first takes the earlier of its own expiry and the new
\* lease's, since the write may be applied even if its answer never arrives.

SendHb(a, h, l) ==
    /\ Idle(a)
    /\ Live(h)
    /\ ClientOf(req[h].actor) = ClientOf(a)
    /\ NewReq(a, "hb", h, hd[h].rvn, l)
    /\ hd' = IF HeartbeatShrink
                THEN [hd EXCEPT ![h].lease = Min(@, now + l - hd[h].lookup)]
                ELSE hd
    /\ UNCHANGED <<now, rec, obsT, obsL, rbWait>>

\* releaseLock: the handle stops counting as held at once (relinquish), then the conditional update or delete.
\* The client also lets a caller release a handle again (to retry a failed release, or by mistake).
SendRel(a, h, kind) ==
    /\ Idle(a)
    /\ kind \in {"rel", "del"}
    /\ hd[h].ex                \* releaseLock may be called again on a relinquished handle
    /\ ClientOf(req[h].actor) = ClientOf(a)
    /\ NewReq(a, kind, h, hd[h].rvn, 0)
    /\ hd' = [hd EXCEPT ![h].rlq = TRUE]
    /\ UNCHANGED <<now, rec, obsT, obsL, rbWait>>

-----------------------------------------------------------------------------
(* DynamoDB applies a request atomically, or the request is lost.          *)

CondHolds(q) ==
    CASE q.kind = "acqNew" -> ~rec.ex
      [] q.kind = "acqRel" -> rec.ex /\ rec.rel /\ (q.cond = NoId \/ rec.rvn = q.cond)
      [] q.kind = "del"    -> rec.ex /\ rec.rvn = q.cond /\ rec.rel   \* releaseLock marks released, then deletes
      [] OTHER             -> rec.ex /\ rec.rvn = q.cond

Apply(i) ==
    /\ req[i].state = "pending"
    /\ LET q == req[i] IN
       IF CondHolds(q)
       THEN /\ rec' = CASE q.kind \in Writes -> [ex |-> TRUE, rvn |-> i, lease |-> q.lease, rel |-> FALSE]
                        [] q.kind = "rel"    -> [rec EXCEPT !.rel = TRUE]
                        [] q.kind = "del"    -> Absent
            /\ req' = [req EXCEPT ![i].state = "applied"]
       ELSE /\ req' = [req EXCEPT ![i].state = "failed"]
            /\ UNCHANGED rec
    /\ UNCHANGED <<now, next, hd, obsT, obsL, busy, rbWait>>

Lose(i) ==
    /\ req[i].state = "pending"
    /\ req' = [req EXCEPT ![i].state = "failed"]
    /\ UNCHANGED <<now, rec, next, hd, obsT, obsL, busy, rbWait>>

-----------------------------------------------------------------------------
(* The reply. "ok" only for an applied request; "ccf" for a failed condition *)
(* or a retry of an applied write; "err" for anything.                      *)

Reply(a, out) ==
    LET i == busy[a] IN
    /\ i # NoId
    /\ req[i].state \in {"applied", "failed"}
    /\ out \in (IF req[i].state = "applied" THEN {"ok", "err", "ccf"} ELSE {"err", "ccf"})
    /\ req' = [req EXCEPT ![i].out = out]
    /\ busy' = [busy EXCEPT ![a] = NoId]
    /\ hd' = IF out = "ok" THEN Adopt(i) ELSE hd
    /\ rbWait' = IF out = "ccf" /\ req[i].kind \in Writes THEN [rbWait EXCEPT ![a] = i] ELSE rbWait
    /\ UNCHANGED <<now, rec, next, obsT, obsL>>

\* After a condition failure the client may also give up without reading back (the read failed).
SkipReadBack(a) ==
    /\ rbWait[a] # NoId
    /\ rbWait' = [rbWait EXCEPT ![a] = NoId]
    /\ UNCHANGED <<now, rec, next, req, hd, obsT, obsL, busy>>

-----------------------------------------------------------------------------

Next ==
    \/ Tick
    \/ \E a \in Actors :
        \/ Read(a)
        \/ SkipReadBack(a)
        \/ \E out \in {"ok", "err", "ccf"} : Reply(a, out)
        \/ \E l \in Leases :
            \/ SendAcqNew(a, l)
            \/ \E r \in Ids \cup {NoId} : SendAcqRel(a, l, r)
            \/ \E r \in Ids : SendAcqExp(a, l, r)
            \/ \E h \in Ids : SendHb(a, h, l)
        \/ \E h \in Ids, k \in {"rel", "del"} : SendRel(a, h, k)
    \/ \E i \in Ids : Apply(i) \/ Lose(i)

Spec == Init /\ [][Next]_vars

-----------------------------------------------------------------------------
(* P1: at most one live handle. *)

MutualExclusion == \A h1, h2 \in Ids : Live(h1) /\ Live(h2) => h1 = h2

=============================================================================

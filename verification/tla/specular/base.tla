------------------------------- MODULE base -------------------------------
(***************************************************************************)
(* Client-level model of AmazonDynamoDBLockClient: several clients, each   *)
(* with caller threads, the background heartbeat thread (run()), session   *)
(* monitor threads, close(), the `locks`, `sessionMonitors` and            *)
(* `notMyLocks` maps, and several lock keys.                               *)
(*                                                                         *)
(* It extends the supplied protocol model (LockProtocol.tla, kept          *)
(* unchanged beside this file) to the scope the supplied model leaves out  *)
(* (modeling-brief.md section 1.3). The DynamoDB layer keeps the supplied  *)
(* semantics: one linearizable item per key (A1), one global clock (A2),   *)
(* requests with fresh ids that double as the record version number (RVN, *)
(* A4), applied at most once or lost, and answered ok / err / ccf          *)
(* independently of what happened (SDK retries, lost responses, HTTP 500). *)
(*                                                                         *)
(* Source abbreviations used in annotations:                               *)
(*   C  = src/main/java/com/amazonaws/services/dynamodbv2/                 *)
(*        AmazonDynamoDBLockClient.java                                    *)
(*   LI = .../LockItem.java      SM = .../SessionMonitor.java              *)
(*                                                                         *)
(* Granularity: every step that another thread can observe in between is  *)
(* its own action (a map operation, a DynamoDB call's linearization, the   *)
(* call's answer, entering or leaving `synchronized (lockItem)`). Local    *)
(* computation between two such points is folded into one action.         *)
(***************************************************************************)
EXTENDS Integers, FiniteSets

CONSTANTS
    Clients,        \* lock client instances; each also names its background heartbeat thread
    Threads,        \* caller threads
    ClientOf(_),    \* client of a caller thread
    OwnerOf(_),     \* owner name of a client (may be shared, docs/spec.md A3)
    Keys,           \* lock keys (partition key; sort key folded in, C:1528 uniqueIdentifier)
    Lease,          \* leaseDurationInMilliseconds of every client (C:340)
    HbLeases,       \* leases a caller's sendHeartbeat / ensure may ask for (C:1287-1290)
    Period,         \* heartbeatPeriodInMilliseconds (C:341)
    Safe,           \* safeTimeWithoutHeartbeat of a session monitor (SM:80)
    CacheMax,       \* maxLockObservationCacheSize (C:345)
    HbThreadOn,     \* createHeartbeatBackgroundThread (C:350-358)
    TimelyThreads,  \* TRUE: threads take their non-blocking steps before time moves on (see Urgent)
    Data,           \* lock data values
    OptReentrant, OptSkip, OptConsistent, OptMonitor, OptReplace, OptData, OptDelete,
                    \* acquire options a caller may choose (AcquireLockOptions)
    OptBestEffort, OptRelData,
                    \* release options a caller may choose (ReleaseLockOptions)
    MaxId,          \* bound on request ids
    MaxTime         \* bound on time

ASSUME Period < Safe /\ Safe < Lease          \* sessionMonitorArgsValidate C:1597-1604
ASSUME Lease >= 2 * Period                     \* constructor check C:351-356

Ids == 1..MaxId
NoId == 0
NoTime == -1
NoActor == "noActor"
NoOwner == "noOwner"
NoData == "noData"
KeepData == "keepData"     \* a write that leaves the data attribute as it is
Actors == Threads \cup Clients
CA(a) == IF a \in Clients THEN a ELSE ClientOf(a)

Acquires == {"acqNew", "acqRel", "acqExp"}
Writes == Acquires \cup {"hb"}

Absent == [ex |-> FALSE, rvn |-> NoId, lease |-> 0, rel |-> FALSE, own |-> NoOwner, data |-> NoData]
NoReq == [kind |-> "none", actor |-> NoActor, c |-> NoActor, k |-> CHOOSE k \in Keys : TRUE, h |-> NoId,
          cond |-> NoId, st |-> 0, lease |-> 0, data |-> NoData, inh |-> FALSE, vd |-> NoData,
          state |-> "none", out |-> "none"]
NoHandle == [ex |-> FALSE, c |-> NoActor, k |-> CHOOSE k \in Keys : TRUE, lookup |-> 0, lease |-> 0,
             rvn |-> NoId, rlq |-> FALSE, rel |-> FALSE, data |-> NoData, ret |-> FALSE,
             monCfg |-> FALSE, del |-> FALSE, relDone |-> "none", fired |-> FALSE, rbGaveUp |-> FALSE]
NoObs == [ok |-> FALSE, rvn |-> NoId, t |-> 0, lease |-> 0]
NoView == [ex |-> FALSE, rvn |-> NoId, lease |-> 0, rel |-> FALSE, own |-> NoOwner, data |-> NoData, lookup |-> 0]
DefaultOpts == [reent |-> FALSE, skip |-> FALSE, cons |-> FALSE, mon |-> FALSE, repl |-> FALSE,
                data |-> NoData, del |-> FALSE]
Opts == [reent : OptReentrant, skip : OptSkip, cons : OptConsistent, mon : OptMonitor,
         repl : OptReplace, data : OptData, del : OptDelete]
St0 == [pc |-> "idle", ret |-> "caller", k |-> CHOOSE k \in Keys : TRUE, h |-> NoId, rid |-> NoId,
        o |-> DefaultOpts, best |-> FALSE, rdata |-> NoData, vw |-> NoView, tr |-> NoView,
        trSet |-> FALSE, known |-> FALSE, todo |-> {}, wake |-> 0, nl |-> 0]
NoGhost == [lostClaim |-> FALSE, monKilledLive |-> FALSE, lostNoWarn |-> FALSE, firedAfterRel |-> FALSE,
            closeLeftLocks |-> FALSE, closeLeftLive |-> FALSE, closeLeftMon |-> FALSE,
            closeLeftHb |-> FALSE, stealEarly |-> FALSE, staleData |-> FALSE]

VARIABLES
    now,     \* global time (A2)
    rec,     \* rec[k]: the lock item for key k in DynamoDB
    next,    \* next fresh request id
    req,     \* req[i]: request i (a write's id is the RVN it writes)
    hd,      \* hd[h]: the LockItem made by acquire request h
    locks,   \* locks[c][k]: handle in client c's `locks` map (C:236), or NoId
    monReg,  \* monReg[c][k]: handle whose monitor thread is in `sessionMonitors` (C:238), or NoId
    mon,     \* mon[h]: state of handle h's session monitor thread
    cache,   \* cache[c][k]: client c's `notMyLocks` entry (C:237)
    sync,    \* sync[h]: actor inside synchronized (lockItem) for h, or NoActor
    shut,    \* shut[c]: shuttingDown (C:241)
    hbInt,   \* hbInt[c]: interrupt flag of c's background thread
    cl,      \* cl[c]: "no" | "running" | "done": close() of client c
    st,      \* st[a]: program counter and locals of actor a
    mine,    \* mine[t]: handles caller thread t has been given
    seen,    \* ghost: seen[c][r]: when client c first got an answer showing RVN r
    g        \* ghost: flags raised by actions that do something a property forbids

vars == <<now, rec, next, req, hd, locks, monReg, mon, cache, sync, shut, hbInt, cl, st, mine, seen, g>>

TypeOK ==
    /\ now \in 0..MaxTime
    /\ next \in 1..(MaxId + 1)
    /\ DOMAIN rec = Keys /\ DOMAIN req = Ids /\ DOMAIN hd = Ids
    /\ locks \in [Clients -> [Keys -> Ids \cup {NoId}]]
    /\ monReg \in [Clients -> [Keys -> Ids \cup {NoId}]]
    /\ mon \in [Ids -> {"none", "run", "fired", "dead", "exited"}]
    /\ sync \in [Ids -> Actors \cup {NoActor}]
    /\ shut \in [Clients -> BOOLEAN] /\ hbInt \in [Clients -> BOOLEAN]
    /\ cl \in [Clients -> {"no", "running", "done"}]
    /\ mine \in [Threads -> SUBSET Ids]
    /\ DOMAIN st = Actors

-----------------------------------------------------------------------------
(* Helpers *)

Max(x, y) == IF x >= y THEN x ELSE y

\* LockItem.isExpired() negated (LI:248-252): released or relinquished means expired.
Live(h) == hd[h].ex /\ ~hd[h].rlq /\ ~hd[h].rel /\ now - hd[h].lookup <= hd[h].lease

\* hasLock (C:634-638)
HasLock(c, k) == locks[c][k] # NoId /\ Live(locks[c][k])

\* The handle that owns RVN r (an acquire owns its own id; a heartbeat belongs to its handle).
Own(r) == IF req[r].kind \in Acquires THEN r ELSE req[r].h

\* A session monitor thread that must take its next step before time moves on: it is past
\* lookup + safe time (SM:80, LI:411-418) or its lock is released (LI:415-416). Threads are
\* scheduled promptly (assumption: no long pauses), so time cannot pass a due monitor.
MonDue(h) == mon[h] = "run" /\ (hd[h].rel \/ now - hd[h].lookup >= Safe)

\* removeLock (C:1550-1552): remove the entry only if it is this very LockItem.
RemoveLock(h) ==
    locks' = IF locks[hd[h].c][hd[h].k] = h THEN [locks EXCEPT ![hd[h].c][hd[h].k] = NoId] ELSE locks

\* killSessionMonitor (C:1573-1580) interrupts the monitor thread and joins it. The interrupt only takes
\* effect in clock.sleep (C:1612, caught at C:1620): a monitor in its danger zone does not sleep, so it runs the
\* callback (C:1613-1614) and the join waits for that. A monitor whose lock is released exits on its
\* IllegalStateException path. Otherwise it is sleeping and the interrupt ends it.
\* (lookupTime only grows, so a monitor that is not yet due is asleep or about to sleep.)
Unkillable(h) == ~hd[h].rel /\ now - hd[h].lookup >= Safe
KillTo(h) == IF Unkillable(h) THEN "fired" ELSE "dead"

\* removeKillSessionMonitor(LockItem) (C:1565-1570): stop this acquisition's monitor only if it
\* is the registered one.
KillsItemMon(h) == monReg[hd[h].c][hd[h].k] = h /\ mon[h] = "run"
KillByItemReg(h) ==
    IF monReg[hd[h].c][hd[h].k] = h THEN [monReg EXCEPT ![hd[h].c][hd[h].k] = NoId] ELSE monReg
KillByItemMon(h) ==
    IF KillsItemMon(h) THEN [mon EXCEPT ![h] = KillTo(h)] ELSE mon
\* The handle after the kill: a due monitor fired its callback.
KillByItemHd(h) ==
    IF KillsItemMon(h) /\ Unkillable(h) THEN [hd EXCEPT ![h].fired = TRUE] ELSE hd
\* ghosts of a kill: the monitor was stopped before it warned, for a lock neither released nor
\* relinquished (lostNoWarn); or it fired after releaseLock returned (firedAfterRel).
KillLostNoWarn(h) == KillsItemMon(h) /\ ~Unkillable(h) /\ ~hd[h].rlq /\ ~hd[h].rel
KillFiredAfterRel(h) == KillsItemMon(h) /\ Unkillable(h) /\ hd[h].relDone \in {"true", "false"}

\* A caller-visible operation finishes: back to the caller, the heartbeat loop, or close's loop.
Back(s) == [s EXCEPT !.pc = CASE s.ret = "caller" -> "idle"
                              [] s.ret = "loop"   -> "hbIter"
                              [] OTHER            -> "closeIter"]

SetSt(a, s) == st' = [st EXCEPT ![a] = s]

NewReq(a, kind, h, k, cond, lease, data, inh, vd) ==
    /\ next <= MaxId
    /\ req' = [req EXCEPT ![next] = [kind |-> kind, actor |-> a, c |-> CA(a), k |-> k, h |-> h, cond |-> cond,
                                     st |-> now, lease |-> lease, data |-> data, inh |-> inh, vd |-> vd,
                                     state |-> "pending", out |-> "none"]]
    /\ next' = next + 1

\* The answer to actor a's pending call (supplied LockProtocol.Reply): "ok" only if applied,
\* "ccf" for a failed condition or an SDK retry of an applied write, "err" for anything. A lost request
\* (no attempt reached the table) can only be answered "err": ConditionalCheckFailedException comes from
\* DynamoDB evaluating the condition, so some attempt must have reached the item.
ReplyOut(a, out) ==
    LET i == st[a].rid IN
    /\ i # NoId
    /\ req[i].state \in {"applied", "failed", "lost"}
    /\ req[i].out = "none"
    /\ out \in (CASE req[i].state = "applied" -> {"ok", "err", "ccf"}
                  [] req[i].state = "failed"  -> {"err", "ccf"}
                  [] OTHER                    -> {"err"})
    /\ req' = [req EXCEPT ![i].out = out]

\* writtenByThisRequest (C:1478-1495): the item is there, not released, carries this request's RVN and
\* this client's owner name.
WrittenBy(i) ==
    LET r == rec[req[i].k] IN r.ex /\ ~r.rel /\ r.rvn = i /\ r.own = OwnerOf(req[i].c)

\* Program counters at which an actor is not blocked: it is computing, or about to touch a map or enter
\* a synchronized block. Waiting for a DynamoDB answer (acqRead, acqReadRet, acqRb, hbRb, *Wait),
\* sleeping a refresh period (acqSleep) and being idle are blocking.
NonBlockingPcs == {"acqReGet", "acqCacheGet", "acqCachePut", "acqDecide", "acqPut", "acqMonKill",
                   "acqMonStart", "relSync", "relSend", "delSend", "relFinish", "relKill", "hbPre", "hbSync",
                   "hbUpd1", "hbUpd2", "hbTop", "hbIter", "closeIter", "closeShut"}

\* An actor that must take its next step before time moves on. Calls can be slow (the fault model's
\* slow calls), but no thread pauses inside the library between two of its own steps (the guidance's
\* no-long-pause assumption). With TimelyThreads = FALSE only monitors are urgent.
Urgent(a) ==
    LET s == st[a] IN
    \/ /\ s.pc \in NonBlockingPcs
       /\ s.pc \in {"relSync", "hbSync"} => sync[s.h] = NoActor
       \* Model bound, not code: a step that needs a fresh request id once MaxId is used up cannot be
       \* taken, so it must not stop time either.
       /\ ~(s.pc \in {"acqDecide", "relSend", "delSend", "hbSync"} /\ next > MaxId)
    \/ s.pc = "hbSleep" /\ (hbInt[a] \/ now >= s.wake)
    \/ s.pc = "closeJoin" /\ (~HbThreadOn \/ st[ClientOf(a)].pc = "exited")

-----------------------------------------------------------------------------
(* Time *)

Tick ==
    /\ now < MaxTime
    /\ ~\E h \in Ids : MonDue(h)
    /\ TimelyThreads => ~\E a \in Actors : Urgent(a)
    /\ now' = now + 1
    /\ UNCHANGED <<rec, next, req, hd, locks, monReg, mon, cache, sync, shut, hbInt, cl, st, mine, seen, g>>

-----------------------------------------------------------------------------
(* DynamoDB: a request is applied atomically, or lost (supplied LockProtocol.Apply / Lose). *)

CondHolds(q) ==
    LET r == rec[q.k] IN
    CASE q.kind = "acqNew" -> ~r.ex                                                \* C:184-186
      [] q.kind = "acqRel" -> r.ex /\ r.rel /\ (q.cond = NoId \/ r.rvn = q.cond)     \* C:196-230, C:713-729
      [] q.kind = "acqExp" -> r.ex /\ r.rvn = q.cond                                 \* C:216-219, C:686-691 (no isReleased check)
      [] q.kind = "del"    -> r.ex /\ r.rvn = q.cond /\ r.own = OwnerOf(q.c) /\ r.rel \* C:1027-1031
      [] OTHER             -> r.ex /\ r.rvn = q.cond /\ r.own = OwnerOf(q.c)           \* hb C:1323-1330, rel C:995-1000

Apply(i) ==
    /\ req[i].state = "pending"
    /\ LET q == req[i]
           r == rec[q.k] IN
       IF CondHolds(q)
       THEN /\ rec' = [rec EXCEPT ![q.k] =
                 CASE q.kind \in Acquires ->       \* PutItem replaces; UpdateItem SETs, REMOVEs isReleased and data-if-none (C:756-760, C:830-834)
                          [ex |-> TRUE, rvn |-> i, lease |-> q.lease, rel |-> FALSE, own |-> OwnerOf(q.c), data |-> q.data]
                   [] q.kind = "hb"  -> [r EXCEPT !.rvn = i, !.lease = q.lease]           \* C:1332-1345 (data options not modeled)
                   [] q.kind = "rel" -> [r EXCEPT !.rel = TRUE,                             \* C:1008-1015
                                                  !.data = IF q.data = KeepData THEN r.data ELSE q.data]
                   [] OTHER          -> Absent]                                             \* del C:1025-1036
            /\ req' = [req EXCEPT ![i].state = "applied"]
            \* ghost: an acquire that inherits data read earlier overwrites different data now in the item
            /\ g' = IF q.kind \in {"acqRel", "acqExp"} /\ q.inh /\ r.data # q.vd
                    THEN [g EXCEPT !.staleData = TRUE] ELSE g
       ELSE /\ req' = [req EXCEPT ![i].state = "failed"]
            /\ UNCHANGED <<rec, g>>
    /\ UNCHANGED <<now, next, hd, locks, monReg, mon, cache, sync, shut, hbInt, cl, st, mine, seen>>

Lose(i) ==
    /\ req[i].state = "pending"
    /\ req' = [req EXCEPT ![i].state = "lost"]
    /\ UNCHANGED <<now, rec, next, hd, locks, monReg, mon, cache, sync, shut, hbInt, cl, st, mine, seen, g>>

-----------------------------------------------------------------------------
(* acquireLock (C:453-625) *)

AcqBegin(a, k, o) ==
    /\ a \in Threads
    /\ st[a].pc = "idle"
    \* C:460: reentrant and hasLock -> getLock; else straight to the read loop
    /\ SetSt(a, [St0 EXCEPT !.k = k, !.o = o,
                            !.pc = IF o.reent /\ HasLock(ClientOf(a), k) THEN "acqReGet" ELSE "acqRead"])
    /\ UNCHANGED <<now, rec, next, req, hd, locks, monReg, mon, cache, sync, shut, hbInt, cl, mine, seen, g>>

\* C:461-465 getLock reads `locks` again (C:1107-1110). If the entry is gone, getLock reads DynamoDB and
\* returns a view whose lookup time is 0 (C:1123); the model takes that view as expired (brief D-11), so
\* the acquire falls through to the read loop.
AcqReGet(a) ==
    LET s == st[a]
        h == locks[ClientOf(a)][s.k] IN
    /\ s.pc = "acqReGet"
    /\ IF h # NoId /\ Live(h)
       THEN /\ SetSt(a, [s EXCEPT !.pc = "idle"])                      \* C:463-464 return the held handle
            /\ mine' = [mine EXCEPT ![a] = @ \cup {h}]
       ELSE /\ SetSt(a, [s EXCEPT !.pc = "acqRead"])
            /\ UNCHANGED mine
    /\ UNCHANGED <<now, rec, next, req, hd, locks, monReg, mon, cache, sync, shut, hbInt, cl, seen, g>>

\* C:512 getLockFromDynamoDB: the consistent GetItem's linearization point.
AcqRead(a) ==
    LET s == st[a] IN
    /\ s.pc = "acqRead"
    /\ SetSt(a, [s EXCEPT !.pc = "acqReadRet", !.known = FALSE,
                          !.vw = [ex |-> rec[s.k].ex, rvn |-> rec[s.k].rvn, lease |-> rec[s.k].lease,
                                  rel |-> rec[s.k].rel, own |-> rec[s.k].own, data |-> rec[s.k].data, lookup |-> 0]])
    /\ UNCHANGED <<now, rec, next, req, hd, locks, monReg, mon, cache, sync, shut, hbInt, cl, mine, seen, g>>

\* The answer arrives; createLockItem starts the view's clock now (C:1173).
\* C:519: with shouldSkipBlockingWait and a held (not expired) lock, consult the observation cache.
AcqReadRet(a) ==
    LET s == st[a]
        c == ClientOf(a)
        v == [s.vw EXCEPT !.lookup = now] IN
    /\ s.pc = "acqReadRet"
    /\ SetSt(a, [s EXCEPT !.vw = v,
                          !.pc = IF s.o.skip /\ v.ex /\ ~v.rel THEN "acqCacheGet" ELSE "acqDecide"])
    /\ seen' = IF v.ex /\ seen[c][v.rvn] = NoTime THEN [seen EXCEPT ![c][v.rvn] = now] ELSE seen
    /\ UNCHANGED <<now, rec, next, req, hd, locks, monReg, mon, cache, sync, shut, hbInt, cl, mine, g>>

\* observedLockIsExpired, first half (C:640-646): notMyLocks.get and the RVN comparison.
AcqCacheGet(a) ==
    LET s == st[a]
        e == cache[ClientOf(a)][s.k] IN
    /\ s.pc = "acqCacheGet"
    /\ IF e.ok /\ e.rvn = s.vw.rvn
       THEN IF now - e.t > e.lease                                       \* LockObservation.isExpired C:271-273
            THEN SetSt(a, [s EXCEPT !.known = TRUE, !.tr = s.vw, !.trSet = TRUE, !.pc = "acqDecide"])  \* C:530-531
            ELSE SetSt(a, [s EXCEPT !.pc = "idle"])                        \* C:526-527 LockCurrentlyUnavailable
       ELSE SetSt(a, [s EXCEPT !.pc = "acqCachePut"])
    /\ UNCHANGED <<now, rec, next, req, hd, locks, monReg, mon, cache, sync, shut, hbInt, cl, mine, seen, g>>

\* observedLockIsExpired, second half (C:647-651) with evictNotMyLocks (C:654-671), then the throw at C:527.
\* Eviction drops entries older than twice their lease, then arbitrary entries (iterator order) until
\* there is room for one.
AcqCachePut(a) ==
    LET s == st[a]
        c == ClientOf(a)
        okKeys(m) == {k2 \in Keys : m[k2].ok}
        size == Cardinality(okKeys(cache[c]))
        c1 == [k2 \in Keys |-> IF cache[c][k2].ok /\ now - cache[c][k2].t > 2 * cache[c][k2].lease
                               THEN NoObs ELSE cache[c][k2]]
        remaining == Cardinality(okKeys(c1)) - CacheMax + 1 IN
    /\ s.pc = "acqCachePut"
    /\ IF size >= CacheMax
       THEN \E R \in SUBSET okKeys(c1) :
               /\ Cardinality(R) = Max(remaining, 0)
               /\ cache' = [cache EXCEPT ![c] =
                     [k2 \in Keys |-> IF k2 = s.k THEN [ok |-> TRUE, rvn |-> s.vw.rvn, t |-> s.vw.lookup, lease |-> s.vw.lease]
                                      ELSE IF k2 \in R THEN NoObs ELSE c1[k2]]]
       ELSE cache' = [cache EXCEPT ![c][s.k] = [ok |-> TRUE, rvn |-> s.vw.rvn, t |-> s.vw.lookup, lease |-> s.vw.lease]]
    /\ SetSt(a, [s EXCEPT !.pc = "idle"])
    /\ UNCHANGED <<now, rec, next, req, hd, locks, monReg, mon, sync, shut, hbInt, cl, mine, seen, g>>

\* Sends an acquiring write (C:543-552 builds the item with a fresh RVN; the lease start is the time
\* before the call, C:776 / C:851).
SendAcq(a, s, kind, cond, nd, inh) ==
    /\ NewReq(a, kind, NoId, s.k, cond, Lease, nd, inh, s.vw.data)
    /\ SetSt(a, [s EXCEPT !.rid = next, !.pc = "acqWait"])
    \* ghost: a steal must come more than a lease after this client first saw the RVN
    /\ g' = IF kind = "acqExp" /\ ~(now - seen[CA(a)][cond] > req[cond].lease)
            THEN [g EXCEPT !.stealEarly = TRUE] ELSE g

\* The decision after a read (C:533-590). Local computation only, except the write it may send.
AcqDecide(a) ==
    LET s == st[a]
        v == s.vw
        d0 == IF s.o.repl THEN s.o.data ELSE IF v.ex THEN v.data ELSE NoData     \* C:533-538
        nd == IF d0 = NoData THEN s.o.data ELSE d0                               \* C:540-542
        inh == ~s.o.repl /\ v.ex /\ v.data # NoData IN
    /\ s.pc = "acqDecide"
    /\ CASE ~v.ex ->                                                             \* C:555-557 upsertAndMonitorNewLock
              SendAcq(a, s, "acqNew", NoId, nd, inh)
         [] v.rel ->                                                             \* C:558-560 upsertAndMonitorReleasedLock
              SendAcq(a, s, "acqRel", IF s.o.cons THEN v.rvn ELSE NoId, nd, inh)
         [] ~s.trSet ->                                                          \* C:564-576 first sight: wait a lease
              /\ SetSt(a, [s EXCEPT !.tr = v, !.trSet = TRUE, !.pc = "acqSleep"])
              /\ UNCHANGED <<req, next, g>>
         [] s.tr.rvn = v.rvn ->                                                  \* C:578-584
              IF s.known \/ now - s.tr.lookup > s.tr.lease
              THEN SendAcq(a, s, "acqExp", v.rvn, nd, inh)                       \* upsertAndMonitorExpiredLock
              ELSE /\ SetSt(a, [s EXCEPT !.pc = "acqSleep"])
                   /\ UNCHANGED <<req, next, g>>
         [] OTHER ->                                                             \* C:585-590 RVN changed: restart the wait
              /\ SetSt(a, [s EXCEPT !.tr = v, !.pc = "acqSleep"])
              /\ UNCHANGED <<req, next, g>>
    /\ UNCHANGED <<now, rec, hd, locks, monReg, mon, cache, sync, shut, hbInt, cl, mine, seen>>

\* C:612-623: give up (wait budget spent, LockNotGrantedException, or an interrupt in clock.sleep), or
\* sleep a refresh period and read again. The budget is a caller choice, so both are allowed.
AcqSleep(a) ==
    LET s == st[a] IN
    /\ s.pc = "acqSleep"
    /\ \/ SetSt(a, [s EXCEPT !.pc = "idle"])
       \/ SetSt(a, [s EXCEPT !.pc = "acqRead"])
    /\ UNCHANGED <<now, rec, next, req, hd, locks, monReg, mon, cache, sync, shut, hbInt, cl, mine, seen, g>>

\* The new LockItem (C:783-786, C:859-862): lease start = time before the write, client lease.
NewHandle(a, s) ==
    [ex |-> TRUE, c |-> ClientOf(a), k |-> s.k, lookup |-> req[s.rid].st, lease |-> Lease, rvn |-> s.rid,
     rlq |-> FALSE, rel |-> FALSE, data |-> req[s.rid].data, ret |-> FALSE, monCfg |-> s.o.mon,
     del |-> s.o.del, relDone |-> "none", fired |-> FALSE, rbGaveUp |-> FALSE]

AcqReply(a, out) ==
    LET s == st[a] IN
    /\ s.pc = "acqWait"
    /\ ReplyOut(a, out)
    /\ CASE out = "ok"  -> /\ hd' = [hd EXCEPT ![s.rid] = NewHandle(a, s)]
                           /\ SetSt(a, [s EXCEPT !.pc = "acqPut"])
         [] out = "ccf" -> /\ SetSt(a, [s EXCEPT !.pc = "acqRb"])                 \* C:779-780 / C:854-855
                           /\ UNCHANGED hd
         [] OTHER       -> /\ SetSt(a, [s EXCEPT !.pc = "acqSleep"])              \* C:605-611 (SdkClientException) or propagates
                           /\ UNCHANGED hd
    /\ UNCHANGED <<now, rec, next, locks, monReg, mon, cache, sync, shut, hbInt, cl, mine, seen, g>>

\* writtenByThisRequest after a condition failure (C:1478-1495).
AcqRb(a, readOk) ==
    LET s == st[a] IN
    /\ s.pc = "acqRb"
    /\ IF readOk /\ WrittenBy(s.rid)
       THEN /\ hd' = [hd EXCEPT ![s.rid] = NewHandle(a, s)]
            /\ SetSt(a, [s EXCEPT !.pc = "acqPut"])
       ELSE /\ SetSt(a, [s EXCEPT !.pc = IF s.o.skip THEN "idle" ELSE "acqSleep"])   \* C:592-598 then C:612-617
            /\ UNCHANGED hd
    /\ UNCHANGED <<now, rec, next, req, locks, monReg, mon, cache, sync, shut, hbInt, cl, mine, seen, g>>

\* C:787-788 / C:863-864: locks.put overwrites whatever entry the key has; notMyLocks.remove.
AcqPut(a) ==
    LET s == st[a]
        c == ClientOf(a) IN
    /\ s.pc = "acqPut"
    /\ locks' = [locks EXCEPT ![c][s.k] = s.rid]
    /\ cache' = [cache EXCEPT ![c][s.k] = NoObs]
    /\ SetSt(a, [s EXCEPT !.pc = "acqMonKill"])
    /\ UNCHANGED <<now, rec, next, req, hd, monReg, mon, sync, shut, hbInt, cl, mine, seen, g>>

\* tryAddSessionMonitor, first statement (C:1536): removeKillSessionMonitor(lockName) stops whatever
\* monitor is registered under the key (C:1557-1559).
AcqMonKill(a) ==
    LET s == st[a]
        c == ClientOf(a)
        i == s.rid
        old == monReg[c][s.k] IN
    /\ s.pc = "acqMonKill"
    /\ monReg' = [monReg EXCEPT ![c][s.k] = NoId]
    /\ mon' = IF old # NoId /\ mon[old] = "run" THEN [mon EXCEPT ![old] = KillTo(old)] ELSE mon
    \* ghost: the monitor killed (not fired) belongs to another acquisition that is still live;
    \* a due monitor fires instead (KillTo)
    /\ g' = [g EXCEPT
              !.monKilledLive = @ \/ (old # NoId /\ old # i /\ mon[old] = "run" /\ ~Unkillable(old) /\ Live(old)),
              !.firedAfterRel = @ \/ (old # NoId /\ mon[old] = "run" /\ Unkillable(old)
                                     /\ hd[old].relDone \in {"true", "false"})]
    /\ LET hd1 == IF old # NoId /\ mon[old] = "run" /\ Unkillable(old) THEN [hd EXCEPT ![old].fired = TRUE] ELSE hd IN
       IF hd[i].monCfg                                                    \* C:1537
       THEN /\ SetSt(a, [s EXCEPT !.pc = "acqMonStart"])
            /\ hd' = hd1
            /\ UNCHANGED mine
       ELSE /\ SetSt(a, [s EXCEPT !.pc = "idle"])                         \* C:790 return the LockItem
            /\ hd' = [hd1 EXCEPT ![i].ret = TRUE]
            /\ mine' = [mine EXCEPT ![a] = @ \cup {i}]
    /\ UNCHANGED <<now, rec, next, req, locks, cache, sync, shut, hbInt, cl, seen>>

\* C:1538-1542: start the monitor thread and register it; then return the LockItem.
AcqMonStart(a) ==
    LET s == st[a]
        i == s.rid IN
    /\ s.pc = "acqMonStart"
    /\ mon' = [mon EXCEPT ![i] = "run"]
    /\ monReg' = [monReg EXCEPT ![ClientOf(a)][s.k] = i]
    /\ hd' = [hd EXCEPT ![i].ret = TRUE]
    /\ mine' = [mine EXCEPT ![a] = @ \cup {i}]
    /\ SetSt(a, [s EXCEPT !.pc = "idle"])
    /\ UNCHANGED <<now, rec, next, req, locks, cache, sync, shut, hbInt, cl, seen, g>>

-----------------------------------------------------------------------------
(* releaseLock (C:953-1066). Also called by close() through releaseAllLocks (ret = "close"). *)

RelBegin(a, h, best, rdata) ==
    /\ a \in Threads
    /\ st[a].pc = "idle"
    /\ h \in mine[a]
    /\ SetSt(a, [St0 EXCEPT !.pc = "relSync", !.h = h, !.k = hd[h].k, !.best = best, !.rdata = rdata])
    /\ UNCHANGED <<now, rec, next, req, hd, locks, monReg, mon, cache, sync, shut, hbInt, cl, mine, seen, g>>

\* C:965-975: enter synchronized (lockItem), removeLock, relinquish.
RelSync(a) ==
    LET s == st[a] IN
    /\ s.pc = "relSync"
    /\ sync[s.h] = NoActor
    /\ sync' = [sync EXCEPT ![s.h] = a]
    /\ RemoveLock(s.h)
    /\ hd' = [hd EXCEPT ![s.h].rlq = TRUE]
    /\ SetSt(a, [s EXCEPT !.pc = "relSend"])
    /\ UNCHANGED <<now, rec, next, req, monReg, mon, cache, shut, hbInt, cl, mine, seen, g>>

\* C:1008-1022: UpdateItem SET isReleased (and data, if given and not deleting), conditioned on RVN and owner.
RelSend(a) ==
    LET s == st[a] IN
    /\ s.pc = "relSend"
    /\ NewReq(a, "rel", s.h, s.k, hd[s.h].rvn, 0,
              IF s.rdata # NoData /\ ~hd[s.h].del THEN s.rdata ELSE KeepData, FALSE, NoData)
    /\ SetSt(a, [s EXCEPT !.rid = next, !.pc = "relWait"])
    /\ UNCHANGED <<now, rec, hd, locks, monReg, mon, cache, sync, shut, hbInt, cl, mine, seen, g>>

\* Leave the synchronized block with a result.
RelExit(a, s, result) ==
    /\ sync' = [sync EXCEPT ![s.h] = NoActor]
    /\ hd' = [hd EXCEPT ![s.h].relDone = result]
    /\ SetSt(a, Back(s))

RelReply(a, out) ==
    LET s == st[a] IN
    /\ s.pc = "relWait"
    /\ ReplyOut(a, out)
    /\ CASE out = "ok"  -> /\ SetSt(a, [s EXCEPT !.pc = IF hd[s.h].del THEN "delSend" ELSE "relFinish"])  \* C:1024
                           /\ UNCHANGED <<sync, hd>>
         [] out = "ccf" -> RelExit(a, s, "false")                     \* C:1045-1047: return false, monitor left running
         [] OTHER       -> \/ /\ s.best                                \* C:1049-1050 bestEffort swallows SdkClientException
                              /\ SetSt(a, [s EXCEPT !.pc = "relFinish"])
                              /\ UNCHANGED <<sync, hd>>
                           \/ RelExit(a, s, "threw")                  \* C:1052 rethrow (or AwsServiceException)
    /\ UNCHANGED <<now, rec, next, locks, monReg, mon, cache, shut, hbInt, cl, mine, seen, g>>

\* C:1025-1043: conditional delete; every outcome is swallowed.
DelSend(a) ==
    LET s == st[a] IN
    /\ s.pc = "delSend"
    /\ NewReq(a, "del", s.h, s.k, hd[s.h].rvn, 0, KeepData, FALSE, NoData)
    /\ SetSt(a, [s EXCEPT !.rid = next, !.pc = "delWait"])
    /\ UNCHANGED <<now, rec, hd, locks, monReg, mon, cache, sync, shut, hbInt, cl, mine, seen, g>>

DelReply(a, out) ==
    LET s == st[a] IN
    /\ s.pc = "delWait"
    /\ ReplyOut(a, out)
    /\ SetSt(a, [s EXCEPT !.pc = "relFinish"])
    /\ UNCHANGED <<now, rec, next, hd, locks, monReg, mon, cache, sync, shut, hbInt, cl, mine, seen, g>>

\* C:1061 markReleased
RelFinish(a) ==
    LET s == st[a] IN
    /\ s.pc = "relFinish"
    /\ hd' = [hd EXCEPT ![s.h].rel = TRUE]
    /\ SetSt(a, [s EXCEPT !.pc = "relKill"])
    /\ UNCHANGED <<now, rec, next, req, locks, monReg, mon, cache, sync, shut, hbInt, cl, mine, seen, g>>

\* C:1062 removeKillSessionMonitor(lockItem); leave synchronized; return true (C:1065).
RelKill(a) ==
    LET s == st[a] IN
    /\ s.pc = "relKill"
    /\ monReg' = KillByItemReg(s.h)
    /\ mon' = KillByItemMon(s.h)
    /\ RelExit(a, s, "true")          \* rel is set (RelFinish), so the monitor is not Unkillable
    /\ UNCHANGED <<now, rec, next, req, locks, cache, shut, hbInt, cl, mine, seen, g>>

-----------------------------------------------------------------------------
(* sendHeartbeat (C:1279-1395). Called by a caller (sendHeartbeat / ensure, ret = "caller") or by  *)
(* the background thread's loop (ret = "loop").                                                 *)

HbBegin(a, h, l) ==
    /\ a \in Threads
    /\ st[a].pc = "idle"
    /\ h \in mine[a]
    /\ SetSt(a, [St0 EXCEPT !.pc = "hbPre", !.h = h, !.k = hd[h].k, !.nl = l])
    /\ UNCHANGED <<now, rec, next, req, hd, locks, monReg, mon, cache, sync, shut, hbInt, cl, mine, seen, g>>

\* The abandon path (C:1294-1302, C:1305-1310): removeLock, stop this acquisition's monitor, throw.
\* ghost lostNoWarn: the lock was neither released nor relinquished, and its monitor never warned.
Abandon(a, s) ==
    /\ RemoveLock(s.h)
    /\ monReg' = KillByItemReg(s.h)
    /\ mon' = KillByItemMon(s.h)
    /\ hd' = KillByItemHd(s.h)
    /\ g' = [g EXCEPT !.lostNoWarn = @ \/ KillLostNoWarn(s.h), !.firedAfterRel = @ \/ KillFiredAfterRel(s.h)]

\* C:1294 the check outside synchronized.
HbPre(a) ==
    LET s == st[a] IN
    /\ s.pc = "hbPre"
    /\ IF ~Live(s.h)
       THEN /\ Abandon(a, s)
            /\ SetSt(a, Back(s))
       ELSE /\ SetSt(a, [s EXCEPT !.pc = "hbSync"])
            /\ UNCHANGED <<locks, monReg, mon, g, hd>>
    /\ UNCHANGED <<now, rec, next, req, cache, sync, shut, hbInt, cl, mine, seen>>

\* C:1304-1364: enter synchronized, check again, shortenExpiryTo (LI:271-276), send the UpdateItem.
HbSync(a) ==
    LET s == st[a]
        h == s.h IN
    /\ s.pc = "hbSync"
    /\ sync[h] = NoActor
    /\ IF ~Live(h)
       THEN /\ Abandon(a, s)
            /\ SetSt(a, Back(s))
            /\ UNCHANGED <<sync, req, next>>
       ELSE /\ sync' = [sync EXCEPT ![h] = a]
            /\ hd' = IF now + s.nl < hd[h].lookup + hd[h].lease
                     THEN [hd EXCEPT ![h].lease = now + s.nl - hd[h].lookup] ELSE hd
            /\ NewReq(a, "hb", h, s.k, hd[h].rvn, s.nl, KeepData, FALSE, NoData)
            /\ SetSt(a, [s EXCEPT !.rid = next, !.pc = "hbWait"])
            /\ UNCHANGED <<locks, monReg, mon, g>>
    /\ UNCHANGED <<now, rec, cache, shut, hbInt, cl, mine, seen>>

\* The heartbeat failed: removeLock, stop the monitor, throw LockNotGrantedException (C:1376-1382).
\* ghost lostClaim: the read-back succeeded and the item still carries an RVN this handle owns, so
\* "someone else acquired the lock" is false. (After a failed read-back the client assumes the worst by
\* design, C:1491-1494; that case is not flagged.)
HbLost(a, s, readOk) ==
    LET r == rec[s.k] IN
    /\ RemoveLock(s.h)
    /\ monReg' = KillByItemReg(s.h)
    /\ mon' = KillByItemMon(s.h)
    \* ghost rbGaveUp: the client gave this handle up because its read-back failed (by design)
    /\ hd' = [KillByItemHd(s.h) EXCEPT ![s.h].rbGaveUp = @ \/ ~readOk]
    /\ g' = [g EXCEPT !.lostClaim = @ \/ (readOk /\ r.ex /\ ~r.rel /\ Own(r.rvn) = s.h),
                      !.lostNoWarn = @ \/ KillLostNoWarn(s.h),
                      !.firedAfterRel = @ \/ KillFiredAfterRel(s.h)]
    /\ sync' = [sync EXCEPT ![s.h] = NoActor]
    /\ SetSt(a, Back(s))

HbReply(a, out) ==
    LET s == st[a] IN
    /\ s.pc = "hbWait"
    /\ ReplyOut(a, out)
    /\ CASE out = "ok"  -> /\ SetSt(a, [s EXCEPT !.pc = "hbUpd1"])
                           /\ UNCHANGED sync
         [] out = "ccf" -> /\ SetSt(a, [s EXCEPT !.pc = "hbRb"])              \* C:1365-1366
                           /\ UNCHANGED sync
         [] OTHER       -> /\ sync' = [sync EXCEPT ![s.h] = NoActor]          \* C:1384-1392 rethrow; handle unchanged
                           /\ SetSt(a, Back(s))
    /\ UNCHANGED <<now, rec, next, hd, locks, monReg, mon, cache, shut, hbInt, cl, mine, seen, g>>

HbRb(a, readOk) ==
    LET s == st[a] IN
    /\ s.pc = "hbRb"
    /\ IF readOk /\ WrittenBy(s.rid)
       THEN /\ SetSt(a, [s EXCEPT !.pc = "hbUpd1"])
            /\ UNCHANGED <<locks, monReg, mon, g, sync, hd>>
       ELSE HbLost(a, s, readOk)
    /\ UNCHANGED <<now, rec, next, req, cache, shut, hbInt, cl, mine, seen>>

\* updateRecordVersionNumber (LI:349-356): RVN and lookup time first ...
HbUpd1(a) ==
    LET s == st[a] IN
    /\ s.pc = "hbUpd1"
    /\ hd' = [hd EXCEPT ![s.h].rvn = s.rid, ![s.h].lookup = req[s.rid].st]
    /\ SetSt(a, [s EXCEPT !.pc = "hbUpd2"])
    /\ UNCHANGED <<now, rec, next, req, locks, monReg, mon, cache, sync, shut, hbInt, cl, mine, seen, g>>

\* ... then the lease duration (LI:355), a separate atomic store; then leave synchronized.
HbUpd2(a) ==
    LET s == st[a] IN
    /\ s.pc = "hbUpd2"
    /\ hd' = [hd EXCEPT ![s.h].lease = req[s.rid].lease]
    /\ sync' = [sync EXCEPT ![s.h] = NoActor]
    /\ SetSt(a, Back(s))
    /\ UNCHANGED <<now, rec, next, req, locks, monReg, mon, cache, shut, hbInt, cl, mine, seen, g>>

-----------------------------------------------------------------------------
(* The background heartbeat thread, run() (C:1415-1448). Actor c is client c's thread. *)

\* C:1418-1422: stop if shutting down; copy `locks`.
HbTop(c) ==
    LET s == st[c] IN
    /\ s.pc = "hbTop"
    /\ IF shut[c]
       THEN SetSt(c, [s EXCEPT !.pc = "exited"])
       ELSE SetSt(c, [s EXCEPT !.pc = "hbIter", !.todo = {locks[c][k] : k \in Keys} \ {NoId},
                               !.wake = now + Period])
    /\ UNCHANGED <<now, rec, next, req, hd, locks, monReg, mon, cache, sync, shut, hbInt, cl, mine, seen, g>>

\* C:1423-1437: heartbeat each copied item with the client's lease; then check shuttingDown.
HbIter(c) ==
    LET s == st[c] IN
    /\ s.pc = "hbIter"
    /\ IF s.todo # {}
       THEN \E h \in s.todo :
               SetSt(c, [s EXCEPT !.todo = s.todo \ {h}, !.h = h, !.k = hd[h].k, !.nl = Lease,
                                  !.ret = "loop", !.pc = "hbPre"])
       ELSE SetSt(c, [s EXCEPT !.pc = IF shut[c] THEN "exited" ELSE "hbSleep"])
    /\ UNCHANGED <<now, rec, next, req, hd, locks, monReg, mon, cache, sync, shut, hbInt, cl, mine, seen, g>>

\* C:1439-1442: sleep the rest of the period; an interrupt ends the thread.
HbSleep(c) ==
    LET s == st[c] IN
    /\ s.pc = "hbSleep"
    /\ hbInt[c] \/ now >= s.wake
    /\ SetSt(c, [s EXCEPT !.pc = IF hbInt[c] THEN "exited" ELSE "hbTop"])
    /\ UNCHANGED <<now, rec, next, req, hd, locks, monReg, mon, cache, sync, shut, hbInt, cl, mine, seen, g>>

-----------------------------------------------------------------------------
(* close() (C:1453-1470) and releaseAllLocks (C:1085-1093). *)

CloseBegin(a) ==
    /\ a \in Threads
    /\ st[a].pc = "idle"
    /\ cl[ClientOf(a)] = "no"
    /\ cl' = [cl EXCEPT ![ClientOf(a)] = "running"]
    /\ SetSt(a, [St0 EXCEPT !.pc = "closeIter", !.ret = "close",
                            !.todo = {locks[ClientOf(a)][k] : k \in Keys} \ {NoId}])   \* C:1086 copy of locks.values()
    /\ UNCHANGED <<now, rec, next, req, hd, locks, monReg, mon, cache, sync, shut, hbInt, mine, seen, g>>

\* C:1086-1092: releaseLock(lockItem) on each copied item (default options); exceptions are caught.
CloseIter(a) ==
    LET s == st[a] IN
    /\ s.pc = "closeIter"
    /\ IF s.todo # {}
       THEN \E h \in s.todo :
               SetSt(a, [s EXCEPT !.todo = s.todo \ {h}, !.h = h, !.k = hd[h].k, !.best = FALSE,
                                  !.rdata = NoData, !.pc = "relSync"])
       ELSE SetSt(a, [s EXCEPT !.pc = "closeShut"])
    /\ UNCHANGED <<now, rec, next, req, hd, locks, monReg, mon, cache, sync, shut, hbInt, cl, mine, seen, g>>

\* C:1459-1461: shuttingDown = true; interrupt the background thread.
CloseShut(a) ==
    LET s == st[a]
        c == ClientOf(a) IN
    /\ s.pc = "closeShut"
    /\ IF HbThreadOn
       THEN /\ shut' = [shut EXCEPT ![c] = TRUE]
            /\ hbInt' = [hbInt EXCEPT ![c] = TRUE]
       ELSE UNCHANGED <<shut, hbInt>>
    /\ SetSt(a, [s EXCEPT !.pc = "closeJoin"])
    /\ UNCHANGED <<now, rec, next, req, hd, locks, monReg, mon, cache, sync, cl, mine, seen, g>>

\* C:1463 join; close() returns. ghosts: what the client still holds or runs when close() returns.
CloseJoin(a) ==
    LET s == st[a]
        c == ClientOf(a) IN
    /\ s.pc = "closeJoin"
    /\ ~HbThreadOn \/ st[c].pc = "exited"
    /\ cl' = [cl EXCEPT ![c] = "done"]
    /\ g' = [g EXCEPT
              !.closeLeftLocks = @ \/ \E k \in Keys : locks[c][k] # NoId,
              !.closeLeftLive  = @ \/ \E h \in Ids : hd[h].c = c /\ hd[h].ret /\ Live(h),
              !.closeLeftMon   = @ \/ \E h \in Ids : hd[h].c = c /\ mon[h] = "run",
              !.closeLeftHb    = @ \/ (HbThreadOn /\ st[c].pc # "exited")]
    /\ SetSt(a, [s EXCEPT !.pc = "idle", !.ret = "caller"])
    /\ UNCHANGED <<now, rec, next, req, hd, locks, monReg, mon, cache, sync, shut, hbInt, mine, seen>>

-----------------------------------------------------------------------------
(* Session monitor thread of handle h, lockSessionMonitorChecker (C:1606-1634). *)

\* One wake-up of the loop: released -> IllegalStateException -> exit (C:1622-1628); in the danger
\* zone -> runSessionMonitor (spawns the callback, SM:86-91), deregister itself, exit (C:1613-1618).
\* ghost firedAfterRel: releaseLock already returned (true or false) for this acquisition.
MonCheck(h) ==
    /\ MonDue(h)
    /\ IF hd[h].rel
       THEN /\ mon' = [mon EXCEPT ![h] = "exited"]
            /\ UNCHANGED <<hd, g>>
       ELSE /\ mon' = [mon EXCEPT ![h] = "fired"]
            /\ hd' = [hd EXCEPT ![h].fired = TRUE]
            /\ g' = IF hd[h].relDone \in {"true", "false"} THEN [g EXCEPT !.firedAfterRel = TRUE] ELSE g
    /\ monReg' = IF monReg[hd[h].c][hd[h].k] = h THEN [monReg EXCEPT ![hd[h].c][hd[h].k] = NoId] ELSE monReg
    /\ UNCHANGED <<now, rec, next, req, locks, cache, sync, shut, hbInt, cl, st, mine, seen>>

-----------------------------------------------------------------------------

Init ==
    /\ now = 0
    /\ rec = [k \in Keys |-> Absent]
    /\ next = 1
    /\ req = [i \in Ids |-> NoReq]
    /\ hd = [h \in Ids |-> NoHandle]
    /\ locks = [c \in Clients |-> [k \in Keys |-> NoId]]
    /\ monReg = [c \in Clients |-> [k \in Keys |-> NoId]]
    /\ mon = [h \in Ids |-> "none"]
    /\ cache = [c \in Clients |-> [k \in Keys |-> NoObs]]
    /\ sync = [h \in Ids |-> NoActor]
    /\ shut = [c \in Clients |-> FALSE]
    /\ hbInt = [c \in Clients |-> FALSE]
    /\ cl = [c \in Clients |-> "no"]
    /\ st = [a \in Actors |-> IF a \in Clients
                              THEN [St0 EXCEPT !.pc = IF HbThreadOn THEN "hbTop" ELSE "none", !.ret = "loop"]
                              ELSE St0]
    /\ mine = [t \in Threads |-> {}]
    /\ seen = [c \in Clients |-> [i \in Ids |-> NoTime]]
    /\ g = NoGhost

\* Caller-initiated calls.
CallerCall(a) ==
    \/ \E k \in Keys, o \in Opts : AcqBegin(a, k, o)
    \/ \E h \in mine[a], b \in OptBestEffort, d \in OptRelData : RelBegin(a, h, b, d)
    \/ \E h \in mine[a], l \in HbLeases : HbBegin(a, h, l)

CallerStart(a) == CallerCall(a) \/ CloseBegin(a)

\* Steps of an actor that is inside a call. Reply and read-back actions are listed with their outcome
\* parameter so that the MC layer can bound the fault outcomes.
ActorStep(a) ==
    \/ AcqReGet(a) \/ AcqRead(a) \/ AcqReadRet(a) \/ AcqCacheGet(a) \/ AcqCachePut(a)
    \/ AcqDecide(a) \/ AcqSleep(a) \/ AcqPut(a) \/ AcqMonKill(a) \/ AcqMonStart(a)
    \/ RelSync(a) \/ RelSend(a) \/ DelSend(a) \/ RelFinish(a) \/ RelKill(a)
    \/ HbPre(a) \/ HbSync(a) \/ HbUpd1(a) \/ HbUpd2(a)
    \/ CloseIter(a) \/ CloseShut(a) \/ CloseJoin(a)

Replies(a, out) ==
    \/ AcqReply(a, out) \/ RelReply(a, out) \/ DelReply(a, out) \/ HbReply(a, out)

ReadBacks(a, readOk) == AcqRb(a, readOk) \/ HbRb(a, readOk)

HbThreadStep(c) == HbTop(c) \/ HbIter(c) \/ HbSleep(c)

Next ==
    \/ Tick
    \/ \E i \in Ids : Apply(i) \/ Lose(i)
    \/ \E h \in Ids : MonCheck(h)
    \/ \E a \in Threads : CallerStart(a)
    \/ \E a \in Actors :
         \/ ActorStep(a)
         \/ \E out \in {"ok", "err", "ccf"} : Replies(a, out)
         \/ \E ok \in BOOLEAN : ReadBacks(a, ok)
    \/ \E c \in Clients : HbThreadStep(c)

Spec == Init /\ [][Next]_vars

-----------------------------------------------------------------------------
(* Properties (modeling-brief.md section 5) *)

\* P1 (docs/spec.md): at most one live handle per lock, across clients and threads.
MutualExclusion ==
    \A h1, h2 \in Ids : Live(h1) /\ Live(h2) /\ hd[h1].k = hd[h2].k => h1 = h2

\* A live handle never outlives the lease of the write that made its RVN (the supplied InvExpiry,
\* stated on the handle the caller reads).
HandleWithinLease ==
    \A h \in Ids : Live(h) => now <= req[hd[h].rvn].st + req[hd[h].rvn].lease

\* P5 / P11: a live handle the caller holds is the one in `locks`, so hasLock is true and the
\* background thread heartbeats it.
\* Exception: a handle the client gave up after a failed read-back (C:1491-1494 assume the write was not
\* applied, by design).
HeldIsTracked ==
    \A h \in Ids : hd[h].ex /\ hd[h].ret /\ Live(h) /\ ~hd[h].rbGaveUp => locks[hd[h].c][hd[h].k] = h

\* P9: a live held handle with a session monitor has its monitor running (or already fired).
MonitorAliveWhileHeld ==
    \A h \in Ids : hd[h].ex /\ hd[h].monCfg /\ hd[h].ret /\ Live(h) => mon[h] \in {"run", "fired"}

\* P9 / P8: no operation kills another acquisition's live monitor.
NoKillOfLiveMonitor == ~g.monKilledLive

\* Q4: a monitored lock is not given up without its callback having fired first.
NoLostWithoutWarning == ~g.lostNoWarn

\* Q5 / P5: sendHeartbeat does not report "someone else acquired the lock" while the item is this
\* handle's.
NoFalseLossClaim == ~g.lostClaim

\* Q4: the callback does not fire after releaseLock returned for that acquisition.
NoCallbackAfterRelease == ~g.firedAfterRel

\* Q3: when close() returns, the client holds no locks ...
CloseReleasesAll == ~g.closeLeftLocks /\ ~g.closeLeftLive

\* ... and its threads have stopped.
CloseStopsThreads == ~g.closeLeftMon /\ ~g.closeLeftHb

\* Q3: with the background thread, once close() has returned the client's `locks` map stays empty: an
\* entry there has hasLock true while the stopped thread no longer heartbeats it (D-6).
NoLockAfterClose ==
    HbThreadOn => \A c \in Clients : cl[c] = "done" => \A k \in Keys : locks[c][k] = NoId

\* Q2 / P6: an expired-lock write comes more than the read lease after this client first saw the RVN.
NoEarlySteal == ~g.stealEarly

\* P12: a live handle's data equals the item's data while the item carries the handle's RVN.
HandleDataMatches ==
    \A h \in Ids : Live(h) /\ rec[hd[h].k].ex /\ rec[hd[h].k].rvn = hd[h].rvn => hd[h].data = rec[hd[h].k].data

\* Additional exploration: an acquire that keeps the old data (replaceData = false) writes the data
\* the item holds when the write applies, not older data from its read.
NoStaleDataInherit == ~g.staleData

\* Structural: a monitor fires at most once per acquisition and only past the danger zone (by construction).
MonitorStructure ==
    \A h \in Ids : mon[h] # "none" => hd[h].ex /\ hd[h].monCfg

\* Structural: whoever is inside synchronized(lockItem) is working on that item.
SyncStructure ==
    \A h \in Ids : sync[h] # NoActor => st[sync[h]].h = h

=============================================================================

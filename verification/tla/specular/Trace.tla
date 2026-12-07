-------------------------------- MODULE Trace --------------------------------
(***************************************************************************)
(* Trace validation for base.tla (Category A pattern: one linear NDJSON log  *)
(* per run, cursor l). The deterministic simulation (harness/supplied/*.java)*)
(* runs every thread of every client on one scheduler, so its events are    *)
(* totally ordered. Event names are base.tla action names; instrumentation- *)
(* spec.md lists their fields.                                              *)
(*                                                                          *)
(* The first line is a "Config" event carrying the run's constants. Every   *)
(* later event is matched by exactly one base action for its actor, after   *)
(* time has been advanced to the event's `t`. Optional post-state fields     *)
(* are compared when present.                                               *)
(*                                                                          *)
(* The supplied protocol-level trace check (LockTrace.tla with the logs in  *)
(* ../traces/*-k*.ndjson) stays as it is; this module is for client-level   *)
(* logs produced by the Phase 2.5 harness.                                  *)
(***************************************************************************)
EXTENDS base, Json, IOUtils, TLC, Sequences

JsonFile ==
    IF "JSON" \in DOMAIN IOEnv THEN IOEnv.JSON
    ELSE "../traces/client-trace.ndjson"

Log == ndJsonDeserialize(JsonFile)
Cfg == Log[1]

SetMax(S) == CHOOSE m \in S : \A x \in S : x <= m
SeqToSet(s) == {s[i] : i \in DOMAIN s}

TraceClients == SeqToSet(Cfg.clients)
TraceThreads == SeqToSet(Cfg.threads)
TraceClientOf(t) == Cfg.clientOf[t]
TraceOwnerOf(c) == Cfg.ownerOf[c]
TraceKeys == SeqToSet(Cfg.keys)
TraceLease == Cfg.lease
TraceHbLeases == SeqToSet(Cfg.hbLeases)
TracePeriod == Cfg.period
TraceSafe == Cfg.safe
TraceCacheMax == Cfg.cacheMax
TraceHbThreadOn == Cfg.hbThread
TraceData == SeqToSet(Cfg.data)
TraceOptData == TraceData \cup {"noData"}
TraceMaxId == SetMax({1} \cup {Log[i].id : i \in {j \in DOMAIN Log : "id" \in DOMAIN Log[j]}})
TraceMaxTime == SetMax({0} \cup {Log[i].t : i \in {j \in DOMAIN Log : "t" \in DOMAIN Log[j]}})

VARIABLE l

L == Log[l]
Has(f) == f \in DOMAIN L

TraceInit == Init /\ l = 2

\* Post-state comparison: only the fields the event carries.
ValidatePostState ==
    /\ Has("lk")    => locks'[CA(L.a)][L.k] = L.lk
    /\ Has("mr")    => monReg'[CA(L.a)][L.k] = L.mr
    /\ Has("hrvn")  => hd'[L.h].rvn = L.hrvn
    /\ Has("hlookup") => hd'[L.h].lookup = L.hlookup
    /\ Has("hlease") => hd'[L.h].lease = L.hlease
    /\ Has("hrlq")  => hd'[L.h].rlq = L.hrlq
    /\ Has("hrel")  => hd'[L.h].rel = L.hrel
    /\ Has("monst") => mon'[L.h] = L.monst
    /\ Has("rex")   => rec'[L.k].ex = L.rex
    /\ Has("rrvn")  => rec'[L.k].rvn = L.rrvn
    /\ Has("rrel")  => rec'[L.k].rel = L.rrel
    /\ Has("rdata") => rec'[L.k].data = L.rdata
    /\ Has("pc")    => st'[L.a].pc = L.pc
    /\ Has("cacheKeys") => {k \in Keys : cache'[CA(L.a)][k].ok} = SeqToSet(L.cacheKeys)
    \* Phase 2.5 additions: fields the harness reads from the code and the fake table.
    /\ Has("qcond")  => req'[L.id].cond = L.qcond       \* the request put on the wire (from the SDK request)
    /\ Has("qlease") => req'[L.id].lease = L.qlease
    /\ Has("rlease") => rec'[L.k].lease = L.rlease      \* the item after Apply
    /\ Has("rown")   => rec'[L.k].own = L.rown
    /\ Has("hdata")  => hd'[L.h].data = L.hdata         \* LockItem.getData()
    /\ Has("hdel")   => hd'[L.h].del = L.hdel           \* LockItem.getDeleteLockItemOnClose()
    /\ Has("hmon")   => hd'[L.h].monCfg = L.hmon        \* session monitor with a callback
    /\ Has("shut")   => shut'[CA(L.a)] = L.shut         \* shuttingDown
    /\ Has("hbint")  => hbInt'[CA(L.a)] = L.hbint       \* the background thread's interrupt flag

EventOpts == [reent |-> L.reent, skip |-> L.skip, cons |-> L.cons, mon |-> L.mon, repl |-> L.repl,
              data |-> L.data, del |-> L.del]

MatchEvent ==
    CASE L.e = "AcqBegin"    -> AcqBegin(L.a, L.k, EventOpts)
      [] L.e = "AcqReGet"    -> AcqReGet(L.a)
      [] L.e = "AcqRead"     -> AcqRead(L.a) /\ st'[L.a].vw.rvn = L.rvn
      [] L.e = "AcqReadRet"  -> AcqReadRet(L.a)
      [] L.e = "AcqCacheGet" -> AcqCacheGet(L.a)
      [] L.e = "AcqCachePut" -> AcqCachePut(L.a)
      [] L.e = "AcqDecide"   -> AcqDecide(L.a) /\ (Has("id") => next = L.id)
      [] L.e = "AcqSleep"    -> AcqSleep(L.a) /\ st'[L.a].pc = (IF L.retry THEN "acqRead" ELSE "idle")
      [] L.e = "AcqPut"      -> AcqPut(L.a)
      [] L.e = "AcqMonKill"  -> AcqMonKill(L.a)
      [] L.e = "AcqMonStart" -> AcqMonStart(L.a)
      [] L.e = "RelBegin"    -> RelBegin(L.a, L.h, L.best, L.rdataOpt)
      [] L.e = "RelSync"     -> RelSync(L.a)
      [] L.e = "RelSend"     -> RelSend(L.a) /\ next = L.id
      [] L.e = "DelSend"     -> DelSend(L.a) /\ next = L.id
      [] L.e = "RelFinish"   -> RelFinish(L.a)
      [] L.e = "RelKill"     -> RelKill(L.a)
      [] L.e = "HbBegin"     -> HbBegin(L.a, L.h, L.lease)
      [] L.e = "HbPre"       -> HbPre(L.a)
      [] L.e = "HbSync"      -> HbSync(L.a) /\ (Has("id") => next = L.id)
      [] L.e = "HbUpd1"      -> HbUpd1(L.a)
      [] L.e = "HbUpd2"      -> HbUpd2(L.a)
      [] L.e = "HbTop"       -> HbTop(L.a)
      [] L.e = "HbIter"      -> HbIter(L.a) /\ (IF L.h = NoId THEN st'[L.a].pc # "hbPre" ELSE st'[L.a].h = L.h)
      [] L.e = "HbSleep"     -> HbSleep(L.a)
      [] L.e = "CloseBegin"  -> CloseBegin(L.a)
      [] L.e = "CloseIter"   -> CloseIter(L.a) /\ (IF L.h = NoId THEN st'[L.a].pc = "closeShut" ELSE st'[L.a].h = L.h)
      [] L.e = "CloseShut"   -> CloseShut(L.a)
      [] L.e = "CloseJoin"   -> CloseJoin(L.a)
      [] L.e = "Reply"       -> Replies(L.a, L.out)
      [] L.e = "ReadBack"    -> ReadBacks(L.a, L.ok)
      [] L.e = "Apply"       -> Apply(L.id) /\ req'[L.id].state = (IF L.ok THEN "applied" ELSE "failed")
      [] L.e = "Lose"        -> Lose(L.id)
      [] L.e = "MonCheck"    -> MonCheck(L.h)
      [] OTHER               -> FALSE

TraceNext ==
    \/ /\ l <= Len(Log)
       /\ now < L.t
       /\ Tick
       /\ UNCHANGED l
    \/ /\ l <= Len(Log)
       /\ now = L.t
       /\ MatchEvent
       /\ ValidatePostState
       /\ l' = l + 1

TraceSpec == TraceInit /\ [][TraceNext]_<<vars, l>> /\ WF_<<vars, l>>(TraceNext)

TraceLog == Log

\* The whole log was explained.
TraceMatched == <>(l > Len(TraceLog))

\* Violated exactly when the whole log has been explained (the supplied LockTrace convention).
NotDone == l <= Len(Log)
=============================================================================

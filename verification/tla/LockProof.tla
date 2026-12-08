----------------------------- MODULE LockProof -----------------------------
(***************************************************************************)
(* TLAPS proof that LockProtocol (with HeartbeatShrink) keeps MutualExclusion *)
(* for any number of clients, threads, requests, leases and any time bound. *)
(* The work is showing Inv (LockInvariant.tla) inductive: one lemma per    *)
(* action, one step per conjunct of Inv.                                   *)
(*                                                                         *)
(* Check with: scripts/tlaps.sh (runs tlapm in a container if needed).     *)
(*                                                                         *)
(* STATUS: not finished. Checked: the theorem's structure, the initial     *)
(* state, stuttering, Tick, SkipReadBack, and the final safety step. The   *)
(* other nine action lemmas are OMITTED. Inv itself is checked by TLC on   *)
(* the small model (SmallInv.cfg: 51 million states). See                  *)
(* docs/verification.md.                                                   *)
(***************************************************************************)
EXTENDS LockInvariant, TLAPS

ASSUME ConstantsOK ==
    /\ MaxId \in Nat
    /\ MaxTime \in Nat
    /\ Leases \subseteq Nat
    /\ Actors # {}
    /\ \A a \in Actors : ClientOf(a) \in Clients
    /\ HeartbeatShrink = TRUE

USE ConstantsOK
USE DEF Ids, Time, NoId, NoTime, Kinds, Writes, Acquires, HandleOps, CondWrites, Absent, NoReq, NoHandle

LEMMA InitInv == Init => Inv
  BY DEF Init, Inv, TypeOK, InvReq, InvActors, InvRec, InvObs, InvHandles, InvHandleOps, InvSteal, InvReplaced, InvStale, InvShrink, InvAhead, InvExpiry, InvAdoptable, InvLive, Sent, Own, ExpOf, HExp, Adoptable, Live, Absent, NoReq, NoHandle, Ids, Time, NoId, NoTime, Kinds, Writes, Acquires, HandleOps, CondWrites, Idle, Min

LEMMA InvSafe == Inv => MutualExclusion
  BY DEF Inv, InvLive, MutualExclusion

LEMMA StutterStep == Inv /\ UNCHANGED vars => Inv'
  BY DEF vars, Inv, TypeOK, InvReq, InvActors, InvRec, InvObs, InvHandles, InvHandleOps, InvSteal, InvReplaced, InvStale, InvShrink, InvAhead, InvExpiry, InvAdoptable, InvLive, Sent, Own, ExpOf, HExp, Adoptable, Live, Absent, NoReq, NoHandle, Ids, Time, NoId, NoTime, Kinds, Writes, Acquires, HandleOps, CondWrites, Idle, Min

LEMMA TickStep == ASSUME Inv, Tick PROVE Inv'
  <1> USE DEF Inv
  <1>1. TypeOK'
    BY DEF TypeOK, Tick, InvReq, InvActors, InvRec, InvObs, InvHandles, InvHandleOps, InvSteal, InvReplaced, InvStale, InvShrink, InvAhead, InvExpiry, InvAdoptable, InvLive, Sent, Own, ExpOf, HExp, Adoptable, Live, Absent, NoReq, NoHandle, Ids, Time, NoId, NoTime, Kinds, Writes, Acquires, HandleOps, CondWrites, Idle, Min
  <1>2. InvReq'
    BY DEF InvReq, Tick, TypeOK, InvActors, InvRec, InvObs, InvHandles, InvHandleOps, InvSteal, InvReplaced, InvStale, InvShrink, InvAhead, InvExpiry, InvAdoptable, InvLive, Sent, Own, ExpOf, HExp, Adoptable, Live, Absent, NoReq, NoHandle, Ids, Time, NoId, NoTime, Kinds, Writes, Acquires, HandleOps, CondWrites, Idle, Min
  <1>3. InvActors'
    BY DEF InvActors, Tick, TypeOK, InvReq, InvRec, InvObs, InvHandles, InvHandleOps, InvSteal, InvReplaced, InvStale, InvShrink, InvAhead, InvExpiry, InvAdoptable, InvLive, Sent, Own, ExpOf, HExp, Adoptable, Live, Absent, NoReq, NoHandle, Ids, Time, NoId, NoTime, Kinds, Writes, Acquires, HandleOps, CondWrites, Idle, Min
  <1>4. InvRec'
    BY DEF InvRec, Tick, TypeOK, InvReq, InvActors, InvObs, InvHandles, InvHandleOps, InvSteal, InvReplaced, InvStale, InvShrink, InvAhead, InvExpiry, InvAdoptable, InvLive, Sent, Own, ExpOf, HExp, Adoptable, Live, Absent, NoReq, NoHandle, Ids, Time, NoId, NoTime, Kinds, Writes, Acquires, HandleOps, CondWrites, Idle, Min
  <1>5. InvObs'
    BY DEF InvObs, Tick, TypeOK, InvReq, InvActors, InvRec, InvHandles, InvHandleOps, InvSteal, InvReplaced, InvStale, InvShrink, InvAhead, InvExpiry, InvAdoptable, InvLive, Sent, Own, ExpOf, HExp, Adoptable, Live, Absent, NoReq, NoHandle, Ids, Time, NoId, NoTime, Kinds, Writes, Acquires, HandleOps, CondWrites, Idle, Min
  <1>6. InvHandles'
    BY DEF InvHandles, Tick, TypeOK, InvReq, InvActors, InvRec, InvObs, InvHandleOps, InvSteal, InvReplaced, InvStale, InvShrink, InvAhead, InvExpiry, InvAdoptable, InvLive, Sent, Own, ExpOf, HExp, Adoptable, Live, Absent, NoReq, NoHandle, Ids, Time, NoId, NoTime, Kinds, Writes, Acquires, HandleOps, CondWrites, Idle, Min
  <1>7. InvHandleOps'
    BY DEF InvHandleOps, Tick, TypeOK, InvReq, InvActors, InvRec, InvObs, InvHandles, InvSteal, InvReplaced, InvStale, InvShrink, InvAhead, InvExpiry, InvAdoptable, InvLive, Sent, Own, ExpOf, HExp, Adoptable, Live, Absent, NoReq, NoHandle, Ids, Time, NoId, NoTime, Kinds, Writes, Acquires, HandleOps, CondWrites, Idle, Min
  <1>8. InvSteal'
    BY DEF InvSteal, Tick, TypeOK, InvReq, InvActors, InvRec, InvObs, InvHandles, InvHandleOps, InvReplaced, InvStale, InvShrink, InvAhead, InvExpiry, InvAdoptable, InvLive, Sent, Own, ExpOf, HExp, Adoptable, Live, Absent, NoReq, NoHandle, Ids, Time, NoId, NoTime, Kinds, Writes, Acquires, HandleOps, CondWrites, Idle, Min
  <1>9. InvReplaced'
    BY DEF InvReplaced, Tick, TypeOK, InvReq, InvActors, InvRec, InvObs, InvHandles, InvHandleOps, InvSteal, InvStale, InvShrink, InvAhead, InvExpiry, InvAdoptable, InvLive, Sent, Own, ExpOf, HExp, Adoptable, Live, Absent, NoReq, NoHandle, Ids, Time, NoId, NoTime, Kinds, Writes, Acquires, HandleOps, CondWrites, Idle, Min
  <1>10. InvStale'
    BY DEF InvStale, Tick, TypeOK, InvReq, InvActors, InvRec, InvObs, InvHandles, InvHandleOps, InvSteal, InvReplaced, InvShrink, InvAhead, InvExpiry, InvAdoptable, InvLive, Sent, Own, ExpOf, HExp, Adoptable, Live, Absent, NoReq, NoHandle, Ids, Time, NoId, NoTime, Kinds, Writes, Acquires, HandleOps, CondWrites, Idle, Min
  <1>11. InvShrink'
    BY DEF InvShrink, Tick, TypeOK, InvReq, InvActors, InvRec, InvObs, InvHandles, InvHandleOps, InvSteal, InvReplaced, InvStale, InvAhead, InvExpiry, InvAdoptable, InvLive, Sent, Own, ExpOf, HExp, Adoptable, Live, Absent, NoReq, NoHandle, Ids, Time, NoId, NoTime, Kinds, Writes, Acquires, HandleOps, CondWrites, Idle, Min
  <1>12. InvAhead'
    BY DEF InvAhead, Tick, TypeOK, InvReq, InvActors, InvRec, InvObs, InvHandles, InvHandleOps, InvSteal, InvReplaced, InvStale, InvShrink, InvExpiry, InvAdoptable, InvLive, Sent, Own, ExpOf, HExp, Adoptable, Live, Absent, NoReq, NoHandle, Ids, Time, NoId, NoTime, Kinds, Writes, Acquires, HandleOps, CondWrites, Idle, Min
  <1>13. InvExpiry'
    BY DEF InvExpiry, Tick, TypeOK, InvReq, InvActors, InvRec, InvObs, InvHandles, InvHandleOps, InvSteal, InvReplaced, InvStale, InvShrink, InvAhead, InvAdoptable, InvLive, Sent, Own, ExpOf, HExp, Adoptable, Live, Absent, NoReq, NoHandle, Ids, Time, NoId, NoTime, Kinds, Writes, Acquires, HandleOps, CondWrites, Idle, Min
  <1>14. InvAdoptable'
    <2>1. rec' = rec /\ req' = req /\ hd' = hd /\ rbWait' = rbWait /\ next' = next /\ now' = now + 1
      BY DEF Tick
    <2>2. ASSUME NEW i \in Ids, Adoptable(i)', i \in Sent'
          PROVE (rec'.ex /\ rec'.rvn = i /\ ~rec'.rel) \/ now' > ExpOf(i)' \/ (req'[i].kind = "hb" /\ hd'[req'[i].h].rlq)
      <3>1. Adoptable(i) /\ i \in Sent
        BY <2>1, <2>2 DEF Adoptable, Sent
      <3>2. (rec.ex /\ rec.rvn = i /\ ~rec.rel) \/ now > ExpOf(i) \/ (req[i].kind = "hb" /\ hd[req[i].h].rlq)
        BY <3>1 DEF InvAdoptable
      <3>3. req[i].st \in Time /\ req[i].lease \in Leases /\ now \in Time
        BY <3>1 DEF InvReq, TypeOK, Adoptable
      <3>4. QED
        BY <2>1, <3>2, <3>3 DEF ExpOf, Time
    <2>3. Sent' \subseteq Ids
      BY <2>1 DEF Sent, TypeOK
    <2>4. QED
      BY <2>2, <2>3 DEF InvAdoptable
  <1>15. InvLive'
    BY DEF InvLive, Tick, TypeOK, InvReq, InvActors, InvRec, InvObs, InvHandles, InvHandleOps, InvSteal, InvReplaced, InvStale, InvShrink, InvAhead, InvExpiry, InvAdoptable, Sent, Own, ExpOf, HExp, Adoptable, Live, Absent, NoReq, NoHandle, Ids, Time, NoId, NoTime, Kinds, Writes, Acquires, HandleOps, CondWrites, Idle, Min
  <1>16. QED
    BY <1>1, <1>2, <1>3, <1>4, <1>5, <1>6, <1>7, <1>8, <1>9, <1>10, <1>11, <1>12, <1>13, <1>14, <1>15 DEF Inv

LEMMA LoseStep == ASSUME Inv, NEW i \in Ids, Lose(i) PROVE Inv'
  OMITTED

LEMMA SkipStep == ASSUME Inv, NEW a \in Actors, SkipReadBack(a) PROVE Inv'
  <1> USE DEF Inv
  <1>1. TypeOK'
    BY DEF TypeOK, SkipReadBack, InvReq, InvActors, InvRec, InvObs, InvHandles, InvHandleOps, InvSteal, InvReplaced, InvStale, InvShrink, InvAhead, InvExpiry, InvAdoptable, InvLive, Sent, Own, ExpOf, HExp, Adoptable, Live, Absent, NoReq, NoHandle, Ids, Time, NoId, NoTime, Kinds, Writes, Acquires, HandleOps, CondWrites, Idle, Min
  <1>2. InvReq'
    BY DEF InvReq, SkipReadBack, TypeOK, InvActors, InvRec, InvObs, InvHandles, InvHandleOps, InvSteal, InvReplaced, InvStale, InvShrink, InvAhead, InvExpiry, InvAdoptable, InvLive, Sent, Own, ExpOf, HExp, Adoptable, Live, Absent, NoReq, NoHandle, Ids, Time, NoId, NoTime, Kinds, Writes, Acquires, HandleOps, CondWrites, Idle, Min
  <1>3. InvActors'
    BY DEF InvActors, SkipReadBack, TypeOK, InvReq, InvRec, InvObs, InvHandles, InvHandleOps, InvSteal, InvReplaced, InvStale, InvShrink, InvAhead, InvExpiry, InvAdoptable, InvLive, Sent, Own, ExpOf, HExp, Adoptable, Live, Absent, NoReq, NoHandle, Ids, Time, NoId, NoTime, Kinds, Writes, Acquires, HandleOps, CondWrites, Idle, Min
  <1>4. InvRec'
    BY DEF InvRec, SkipReadBack, TypeOK, InvReq, InvActors, InvObs, InvHandles, InvHandleOps, InvSteal, InvReplaced, InvStale, InvShrink, InvAhead, InvExpiry, InvAdoptable, InvLive, Sent, Own, ExpOf, HExp, Adoptable, Live, Absent, NoReq, NoHandle, Ids, Time, NoId, NoTime, Kinds, Writes, Acquires, HandleOps, CondWrites, Idle, Min
  <1>5. InvObs'
    BY DEF InvObs, SkipReadBack, TypeOK, InvReq, InvActors, InvRec, InvHandles, InvHandleOps, InvSteal, InvReplaced, InvStale, InvShrink, InvAhead, InvExpiry, InvAdoptable, InvLive, Sent, Own, ExpOf, HExp, Adoptable, Live, Absent, NoReq, NoHandle, Ids, Time, NoId, NoTime, Kinds, Writes, Acquires, HandleOps, CondWrites, Idle, Min
  <1>6. InvHandles'
    BY DEF InvHandles, SkipReadBack, TypeOK, InvReq, InvActors, InvRec, InvObs, InvHandleOps, InvSteal, InvReplaced, InvStale, InvShrink, InvAhead, InvExpiry, InvAdoptable, InvLive, Sent, Own, ExpOf, HExp, Adoptable, Live, Absent, NoReq, NoHandle, Ids, Time, NoId, NoTime, Kinds, Writes, Acquires, HandleOps, CondWrites, Idle, Min
  <1>7. InvHandleOps'
    BY DEF InvHandleOps, SkipReadBack, TypeOK, InvReq, InvActors, InvRec, InvObs, InvHandles, InvSteal, InvReplaced, InvStale, InvShrink, InvAhead, InvExpiry, InvAdoptable, InvLive, Sent, Own, ExpOf, HExp, Adoptable, Live, Absent, NoReq, NoHandle, Ids, Time, NoId, NoTime, Kinds, Writes, Acquires, HandleOps, CondWrites, Idle, Min
  <1>8. InvSteal'
    BY DEF InvSteal, SkipReadBack, TypeOK, InvReq, InvActors, InvRec, InvObs, InvHandles, InvHandleOps, InvReplaced, InvStale, InvShrink, InvAhead, InvExpiry, InvAdoptable, InvLive, Sent, Own, ExpOf, HExp, Adoptable, Live, Absent, NoReq, NoHandle, Ids, Time, NoId, NoTime, Kinds, Writes, Acquires, HandleOps, CondWrites, Idle, Min
  <1>9. InvReplaced'
    BY DEF InvReplaced, SkipReadBack, TypeOK, InvReq, InvActors, InvRec, InvObs, InvHandles, InvHandleOps, InvSteal, InvStale, InvShrink, InvAhead, InvExpiry, InvAdoptable, InvLive, Sent, Own, ExpOf, HExp, Adoptable, Live, Absent, NoReq, NoHandle, Ids, Time, NoId, NoTime, Kinds, Writes, Acquires, HandleOps, CondWrites, Idle, Min
  <1>10. InvStale'
    BY DEF InvStale, SkipReadBack, TypeOK, InvReq, InvActors, InvRec, InvObs, InvHandles, InvHandleOps, InvSteal, InvReplaced, InvShrink, InvAhead, InvExpiry, InvAdoptable, InvLive, Sent, Own, ExpOf, HExp, Adoptable, Live, Absent, NoReq, NoHandle, Ids, Time, NoId, NoTime, Kinds, Writes, Acquires, HandleOps, CondWrites, Idle, Min
  <1>11. InvShrink'
    BY DEF InvShrink, SkipReadBack, TypeOK, InvReq, InvActors, InvRec, InvObs, InvHandles, InvHandleOps, InvSteal, InvReplaced, InvStale, InvAhead, InvExpiry, InvAdoptable, InvLive, Sent, Own, ExpOf, HExp, Adoptable, Live, Absent, NoReq, NoHandle, Ids, Time, NoId, NoTime, Kinds, Writes, Acquires, HandleOps, CondWrites, Idle, Min
  <1>12. InvAhead'
    BY DEF InvAhead, SkipReadBack, TypeOK, InvReq, InvActors, InvRec, InvObs, InvHandles, InvHandleOps, InvSteal, InvReplaced, InvStale, InvShrink, InvExpiry, InvAdoptable, InvLive, Sent, Own, ExpOf, HExp, Adoptable, Live, Absent, NoReq, NoHandle, Ids, Time, NoId, NoTime, Kinds, Writes, Acquires, HandleOps, CondWrites, Idle, Min
  <1>13. InvExpiry'
    BY DEF InvExpiry, SkipReadBack, TypeOK, InvReq, InvActors, InvRec, InvObs, InvHandles, InvHandleOps, InvSteal, InvReplaced, InvStale, InvShrink, InvAhead, InvAdoptable, InvLive, Sent, Own, ExpOf, HExp, Adoptable, Live, Absent, NoReq, NoHandle, Ids, Time, NoId, NoTime, Kinds, Writes, Acquires, HandleOps, CondWrites, Idle, Min
  <1>14. InvAdoptable'
    BY DEF InvAdoptable, SkipReadBack, TypeOK, InvReq, InvActors, InvRec, InvObs, InvHandles, InvHandleOps, InvSteal, InvReplaced, InvStale, InvShrink, InvAhead, InvExpiry, InvLive, Sent, Own, ExpOf, HExp, Adoptable, Live, Absent, NoReq, NoHandle, Ids, Time, NoId, NoTime, Kinds, Writes, Acquires, HandleOps, CondWrites, Idle, Min
  <1>15. InvLive'
    BY DEF InvLive, SkipReadBack, TypeOK, InvReq, InvActors, InvRec, InvObs, InvHandles, InvHandleOps, InvSteal, InvReplaced, InvStale, InvShrink, InvAhead, InvExpiry, InvAdoptable, Sent, Own, ExpOf, HExp, Adoptable, Live, Absent, NoReq, NoHandle, Ids, Time, NoId, NoTime, Kinds, Writes, Acquires, HandleOps, CondWrites, Idle, Min
  <1>16. QED
    BY <1>1, <1>2, <1>3, <1>4, <1>5, <1>6, <1>7, <1>8, <1>9, <1>10, <1>11, <1>12, <1>13, <1>14, <1>15 DEF Inv

LEMMA ReadStep == ASSUME Inv, NEW a \in Actors, Read(a) PROVE Inv'
  OMITTED

LEMMA ReplyStep == ASSUME Inv, NEW a \in Actors, NEW out \in {"ok", "err", "ccf"}, Reply(a, out) PROVE Inv'
  OMITTED

LEMMA AcqNewStep == ASSUME Inv, NEW a \in Actors, NEW l \in Leases, SendAcqNew(a, l) PROVE Inv'
  OMITTED

LEMMA AcqRelStep == ASSUME Inv, NEW a \in Actors, NEW l \in Leases, NEW r \in Ids \cup {NoId}, SendAcqRel(a, l, r) PROVE Inv'
  OMITTED

LEMMA AcqExpStep == ASSUME Inv, NEW a \in Actors, NEW l \in Leases, NEW r \in Ids, SendAcqExp(a, l, r) PROVE Inv'
  OMITTED

LEMMA HbStep == ASSUME Inv, NEW a \in Actors, NEW h \in Ids, NEW l \in Leases, SendHb(a, h, l) PROVE Inv'
  OMITTED

LEMMA RelStep == ASSUME Inv, NEW a \in Actors, NEW h \in Ids, NEW k \in {"rel", "del"}, SendRel(a, h, k) PROVE Inv'
  OMITTED

LEMMA ApplyStep == ASSUME Inv, NEW i \in Ids, Apply(i) PROVE Inv'
  OMITTED


THEOREM Safety == Spec => []MutualExclusion
  <1>1. Init => Inv
    BY InitInv
  <1>2. Inv /\ [Next]_vars => Inv'
    <2> SUFFICES ASSUME Inv, [Next]_vars PROVE Inv'
      OBVIOUS
    <2>1. CASE Tick
      BY <2>1, TickStep
    <2>2. CASE UNCHANGED vars
      BY <2>2, StutterStep
    <2>3. ASSUME NEW a \in Actors, Read(a) PROVE Inv'
      BY <2>3, ReadStep
    <2>4. ASSUME NEW a \in Actors, SkipReadBack(a) PROVE Inv'
      BY <2>4, SkipStep
    <2>5. ASSUME NEW a \in Actors, NEW out \in {"ok", "err", "ccf"}, Reply(a, out) PROVE Inv'
      BY <2>5, ReplyStep
    <2>6. ASSUME NEW a \in Actors, NEW l \in Leases, SendAcqNew(a, l) PROVE Inv'
      BY <2>6, AcqNewStep
    <2>7. ASSUME NEW a \in Actors, NEW l \in Leases, NEW r \in Ids \cup {NoId}, SendAcqRel(a, l, r) PROVE Inv'
      BY <2>7, AcqRelStep
    <2>8. ASSUME NEW a \in Actors, NEW l \in Leases, NEW r \in Ids, SendAcqExp(a, l, r) PROVE Inv'
      BY <2>8, AcqExpStep
    <2>9. ASSUME NEW a \in Actors, NEW h \in Ids, NEW l \in Leases, SendHb(a, h, l) PROVE Inv'
      BY <2>9, HbStep
    <2>10. ASSUME NEW a \in Actors, NEW h \in Ids, NEW k \in {"rel", "del"}, SendRel(a, h, k) PROVE Inv'
      BY <2>10, RelStep
    <2>11. ASSUME NEW i \in Ids, Apply(i) PROVE Inv'
      BY <2>11, ApplyStep
    <2>12. ASSUME NEW i \in Ids, Lose(i) PROVE Inv'
      BY <2>12, LoseStep
    <2>13. QED
      BY <2>1, <2>2, <2>3, <2>4, <2>5, <2>6, <2>7, <2>8, <2>9, <2>10, <2>11, <2>12 DEF Next
  <1>3. Inv => MutualExclusion
    BY InvSafe
  <1>4. QED
    BY <1>1, <1>2, <1>3, PTL DEF Spec
=============================================================================

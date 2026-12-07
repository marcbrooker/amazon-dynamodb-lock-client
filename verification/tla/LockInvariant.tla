--------------------------- MODULE LockInvariant ---------------------------
(***************************************************************************)
(* An inductive invariant for LockProtocol (with HeartbeatShrink) that     *)
(* implies MutualExclusion. LockProof.tla proves it with TLAPS; TLC checks *)
(* it as an ordinary invariant on the small models first.                 *)
(*                                                                         *)
(* The argument, in words:                                                 *)
(*  - A live handle owns the item's current RVN, and the item is held.     *)
(*  - The owner's expiry is no later than send time + lease of the write   *)
(*    that made the current RVN (the lease start is the send time, and a   *)
(*    heartbeat with a shorter lease shrinks the handle before sending).    *)
(*  - A waiter reads an RVN no earlier than it was sent, and steals only    *)
(*    after more than its lease, so a steal comes after the owner expired.  *)
(*  - A write that may still be adopted (its answer is pending, or it is    *)
(*    waiting for its read-back) is either still the item's RVN, or has    *)
(*    expired, or its handle has been relinquished.                         *)
(*  - The record never returns to an RVN that a later write replaced, so a  *)
(*    request conditioned on an old RVN can never apply.                   *)
(***************************************************************************)
EXTENDS LockProtocol

Sent == 1..(next - 1)
Own(i) == IF req[i].kind \in Acquires THEN i ELSE req[i].h
ExpOf(i) == req[i].st + req[i].lease
HExp(h) == hd[h].lookup + hd[h].lease
Adoptable(i) ==
    /\ req[i].kind \in Writes
    /\ req[i].state = "applied"
    /\ \/ req[i].out = "none"
       \/ req[i].out = "ccf" /\ rbWait[req[i].actor] = i
       \/ req[i].out = "err" /\ req[i].kind = "hb" /\ hd[req[i].h].rvn = req[i].cond   \* a later heartbeat may adopt it
HandleOps == {"hb", "rel", "del"}
CondWrites == {"hb", "acqExp"}   \* writes whose condition names an RVN that they replace

\* Requests: fresh ids are untouched; sent ones are well formed and in the past.
InvReq ==
    /\ \A i \in Ids : i >= next => req[i] = NoReq /\ ~hd[i].ex
    /\ \A i \in Sent :
        /\ req[i].kind \in Kinds
        /\ req[i].state \in {"pending", "applied", "failed"}
        /\ req[i].st <= now
        /\ req[i].kind \in Writes => req[i].lease \in Leases
        /\ req[i].state = "pending" => req[i].out = "none"

\* Each unanswered request is its actor's current call; read-backs point at answered writes.
InvActors ==
    /\ \A a \in Actors : busy[a] # NoId =>
           /\ busy[a] \in Sent /\ req[busy[a]].actor = a /\ req[busy[a]].out = "none"
    /\ \A i \in Sent : req[i].out = "none" => busy[req[i].actor] = i
    /\ \A a \in Actors : rbWait[a] # NoId =>
           /\ rbWait[a] \in Sent /\ req[rbWait[a]].actor = a /\ req[rbWait[a]].out = "ccf"
           /\ req[rbWait[a]].kind \in Writes /\ busy[a] = NoId

\* The item holds an RVN written by an applied write, with that write's lease.
InvRec ==
    rec.ex => /\ rec.rvn \in Sent /\ req[rec.rvn].kind \in Writes /\ req[rec.rvn].state = "applied"
              /\ rec.lease = req[rec.rvn].lease

\* An observation of RVN r is no earlier than r was sent, with r's lease.
InvObs ==
    \A c \in Clients, r \in Ids : obsT[c][r] # NoTime =>
        /\ r \in Sent /\ req[r].kind \in Writes
        /\ obsT[c][r] >= req[r].st /\ obsT[c][r] <= now
        /\ obsL[c][r] = req[r].lease

\* Handles: made by an applied acquire; their RVN is an applied write they own; adopted writes are not adoptable.
InvHandles ==
    \A h \in Ids : hd[h].ex =>
        /\ h \in Sent /\ req[h].kind \in Acquires /\ req[h].state = "applied"
        /\ hd[h].rvn \in Sent /\ req[hd[h].rvn].kind \in Writes /\ req[hd[h].rvn].state = "applied"
        /\ Own(hd[h].rvn) = h
        /\ ~Adoptable(hd[h].rvn)
        /\ ~Adoptable(h)

\* Heartbeats and releases target an existing handle and a condition that was its RVN.
InvHandleOps ==
    \A i \in Sent : req[i].kind \in HandleOps =>
        /\ hd[req[i].h].ex
        /\ req[i].cond \in Sent /\ req[req[i].cond].kind \in Writes /\ req[req[i].cond].state = "applied"
        /\ Own(req[i].cond) = req[i].h
        /\ ~Adoptable(req[i].cond)
        /\ req[i].kind \in {"rel", "del"} => hd[req[i].h].rlq

\* A pending expired-lock acquire was sent more than a lease after its RVN was sent.
InvSteal ==
    \A i \in Sent : req[i].kind = "acqExp" =>
        /\ req[i].cond \in Sent /\ req[req[i].cond].kind \in Writes
        /\ req[i].st > ExpOf(req[i].cond)

\* Applied writes conditioned on an RVN replaced it for good; so two of them never share a condition.
InvReplaced ==
    /\ \A j \in Sent : req[j].kind \in CondWrites /\ req[j].state = "applied" =>
           /\ req[req[j].cond].state = "applied"
           /\ ~(rec.ex /\ rec.rvn = req[j].cond)
    /\ \A j, k \in Sent : /\ req[j].kind \in CondWrites /\ req[j].state = "applied"
                          /\ req[k].kind \in CondWrites /\ req[k].state = "applied"
                          /\ req[j].cond = req[k].cond
                          => j = k

\* A pending request whose condition is no longer its handle's RVN can never apply.
InvStale ==
    \A i \in Sent : req[i].kind \in HandleOps /\ req[i].state = "pending" /\ req[i].cond # hd[req[i].h].rvn =>
        ~(rec.ex /\ rec.rvn = req[i].cond)

\* A pending heartbeat on the handle's current RVN ends no earlier than the handle does.
InvShrink ==
    \A i \in Sent : req[i].kind = "hb" /\ req[i].state = "pending" /\ req[i].cond = hd[req[i].h].rvn =>
        HExp(req[i].h) <= ExpOf(i) \/ hd[req[i].h].rlq

\* If the item's RVN belongs to a handle in use, it is the handle's RVN or one heartbeat ahead of it.
InvAhead ==
    rec.ex /\ hd[Own(rec.rvn)].ex /\ ~hd[Own(rec.rvn)].rlq =>
        \/ rec.rvn = hd[Own(rec.rvn)].rvn
        \/ req[rec.rvn].kind = "hb" /\ req[rec.rvn].cond = hd[Own(rec.rvn)].rvn

\* The owner of the held item expires no later than the write that made its RVN.
InvExpiry ==
    rec.ex /\ ~rec.rel /\ hd[Own(rec.rvn)].ex /\ ~hd[Own(rec.rvn)].rlq =>
        HExp(Own(rec.rvn)) <= ExpOf(rec.rvn)

\* A write that may still be adopted is still the item's RVN, or has expired, or its handle is relinquished.
InvAdoptable ==
    \A i \in Sent : Adoptable(i) =>
        \/ rec.ex /\ rec.rvn = i /\ ~rec.rel
        \/ now > ExpOf(i)
        \/ req[i].kind = "hb" /\ hd[req[i].h].rlq

\* A live handle owns the held item.
InvLive ==
    \A h \in Ids : Live(h) => rec.ex /\ ~rec.rel /\ Own(rec.rvn) = h

Inv ==
    /\ TypeOK
    /\ InvReq /\ InvActors /\ InvRec /\ InvObs /\ InvHandles /\ InvHandleOps
    /\ InvSteal /\ InvReplaced /\ InvStale /\ InvShrink /\ InvAhead /\ InvExpiry
    /\ InvAdoptable /\ InvLive
=============================================================================

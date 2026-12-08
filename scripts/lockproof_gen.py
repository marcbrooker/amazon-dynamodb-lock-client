"""Generates verification/tla/LockProof.tla: one lemma per action, one step per conjunct of Inv.

    scripts/lockproof_gen.py Tick Skip      # write real proofs for these actions, OMITTED for the rest

PRE holds per-action "frame" steps (what the action changes, field by field), and OVERRIDES hand-written proofs for
single (action, conjunct) steps. The default step unfolds everything, which the SMT backend can do for the simple
actions only. This is work in progress: see the STATUS note in LockProof.tla.
"""
import os
import sys

CONJ = ['TypeOK', 'InvReq', 'InvActors', 'InvRec', 'InvObs', 'InvHandles', 'InvHandleOps', 'InvSteal',
        'InvReplaced', 'InvStale', 'InvShrink', 'InvAhead', 'InvExpiry', 'InvAdoptable', 'InvLive']
HELP = ('Sent, Own, ExpOf, HExp, Adoptable, Live, Absent, NoReq, NoHandle, Ids, Time, NoId, NoTime, '
        'Kinds, Writes, Acquires, HandleOps, CondWrites, Idle, Min')

# name, parameters (TLA+ "NEW" declarations), action expression, action definitions to unfold
ACTIONS = [
    ('Tick', '', 'Tick', 'Tick'),
    ('Lose', 'NEW i \\in Ids', 'Lose(i)', 'Lose'),
    ('Skip', 'NEW a \\in Actors', 'SkipReadBack(a)', 'SkipReadBack'),
    ('Read', 'NEW a \\in Actors', 'Read(a)', 'Read, Adopt'),
    ('Reply', 'NEW a \\in Actors, NEW out \\in {"ok", "err", "ccf"}', 'Reply(a, out)', 'Reply, Adopt'),
    ('AcqNew', 'NEW a \\in Actors, NEW l \\in Leases', 'SendAcqNew(a, l)', 'SendAcqNew, NewReq'),
    ('AcqRel', 'NEW a \\in Actors, NEW l \\in Leases, NEW r \\in Ids \\cup {NoId}', 'SendAcqRel(a, l, r)', 'SendAcqRel, NewReq'),
    ('AcqExp', 'NEW a \\in Actors, NEW l \\in Leases, NEW r \\in Ids', 'SendAcqExp(a, l, r)', 'SendAcqExp, NewReq'),
    ('Hb', 'NEW a \\in Actors, NEW h \\in Ids, NEW l \\in Leases', 'SendHb(a, h, l)', 'SendHb, NewReq'),
    ('Rel', 'NEW a \\in Actors, NEW h \\in Ids, NEW k \\in {"rel", "del"}', 'SendRel(a, h, k)', 'SendRel, NewReq'),
    ('Apply', 'NEW i \\in Ids', 'Apply(i)', 'Apply, CondHolds'),
]

OVERRIDES = {
    # Tick changes only `now`, so Adoptable is unchanged and a write past its expiry stays past it.
    ('Tick', 'InvAdoptable'): '''    <2>1. rec' = rec /\\ req' = req /\\ hd' = hd /\\ rbWait' = rbWait /\\ next' = next /\\ now' = now + 1
      BY DEF Tick
    <2>2. ASSUME NEW i \\in Ids, Adoptable(i)', i \\in Sent'
          PROVE (rec'.ex /\\ rec'.rvn = i /\\ ~rec'.rel) \\/ now' > ExpOf(i)' \\/ (req'[i].kind = "hb" /\\ hd'[req'[i].h].rlq)
      <3>1. Adoptable(i) /\\ i \\in Sent
        BY <2>1, <2>2 DEF Adoptable, Sent
      <3>2. (rec.ex /\\ rec.rvn = i /\\ ~rec.rel) \\/ now > ExpOf(i) \\/ (req[i].kind = "hb" /\\ hd[req[i].h].rlq)
        BY <3>1 DEF InvAdoptable
      <3>3. req[i].st \\in Time /\\ req[i].lease \\in Leases /\\ now \\in Time
        BY <3>1 DEF InvReq, TypeOK, Adoptable
      <3>4. QED
        BY <2>1, <3>2, <3>3 DEF ExpOf, Time
    <2>3. Sent' \\subseteq Ids
      BY <2>1 DEF Sent, TypeOK
    <2>4. QED
      BY <2>2, <2>3 DEF InvAdoptable''',
}  # (action, conjunct) -> proof text replacing the default "BY DEF ..."

HEADER = '''----------------------------- MODULE LockProof -----------------------------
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
    /\\ MaxId \\in Nat
    /\\ MaxTime \\in Nat
    /\\ Leases \\subseteq Nat
    /\\ Actors # {}
    /\\ \\A a \\in Actors : ClientOf(a) \\in Clients
    /\\ HeartbeatShrink = TRUE

USE ConstantsOK
USE DEF Ids, Time, NoId, NoTime, Kinds, Writes, Acquires, HandleOps, CondWrites, Absent, NoReq, NoHandle

LEMMA InitInv == Init => Inv
  BY DEF Init, Inv, %(conj)s, %(help)s

LEMMA InvSafe == Inv => MutualExclusion
  BY DEF Inv, InvLive, MutualExclusion
''' % {'conj': ', '.join(CONJ), 'help': HELP}

FOOTER = '''
THEOREM Safety == Spec => []MutualExclusion
  <1>1. Init => Inv
    BY InitInv
  <1>2. Inv /\\ [Next]_vars => Inv'
    <2> SUFFICES ASSUME Inv, [Next]_vars PROVE Inv'
      OBVIOUS
    <2>1. CASE Tick
      BY <2>1, TickStep
    <2>2. CASE UNCHANGED vars
      BY <2>2, StutterStep
    <2>3. ASSUME NEW a \\in Actors, Read(a) PROVE Inv'
      BY <2>3, ReadStep
    <2>4. ASSUME NEW a \\in Actors, SkipReadBack(a) PROVE Inv'
      BY <2>4, SkipStep
    <2>5. ASSUME NEW a \\in Actors, NEW out \\in {"ok", "err", "ccf"}, Reply(a, out) PROVE Inv'
      BY <2>5, ReplyStep
    <2>6. ASSUME NEW a \\in Actors, NEW l \\in Leases, SendAcqNew(a, l) PROVE Inv'
      BY <2>6, AcqNewStep
    <2>7. ASSUME NEW a \\in Actors, NEW l \\in Leases, NEW r \\in Ids \\cup {NoId}, SendAcqRel(a, l, r) PROVE Inv'
      BY <2>7, AcqRelStep
    <2>8. ASSUME NEW a \\in Actors, NEW l \\in Leases, NEW r \\in Ids, SendAcqExp(a, l, r) PROVE Inv'
      BY <2>8, AcqExpStep
    <2>9. ASSUME NEW a \\in Actors, NEW h \\in Ids, NEW l \\in Leases, SendHb(a, h, l) PROVE Inv'
      BY <2>9, HbStep
    <2>10. ASSUME NEW a \\in Actors, NEW h \\in Ids, NEW k \\in {"rel", "del"}, SendRel(a, h, k) PROVE Inv'
      BY <2>10, RelStep
    <2>11. ASSUME NEW i \\in Ids, Apply(i) PROVE Inv'
      BY <2>11, ApplyStep
    <2>12. ASSUME NEW i \\in Ids, Lose(i) PROVE Inv'
      BY <2>12, LoseStep
    <2>13. QED
      BY <2>1, <2>2, <2>3, <2>4, <2>5, <2>6, <2>7, <2>8, <2>9, <2>10, <2>11, <2>12 DEF Next
  <1>3. Inv => MutualExclusion
    BY InvSafe
  <1>4. QED
    BY <1>1, <1>2, <1>3, PTL DEF Spec
=============================================================================
'''


REQ_FIELDS = ['kind', 'actor', 'h', 'cond', 'st', 'lease', 'state', 'out']
HD_FIELDS = ['ex', 'lookup', 'lease', 'rvn', 'rlq']


def req_frame(changes, where):
    """changes: field -> new value expression for request `where`; other ids unchanged."""
    lines = []
    for f in REQ_FIELDS:
        if f in changes:
            lines.append(f"req'[j].{f} = IF j = {where} THEN {changes[f]} ELSE req[j].{f}")
        else:
            lines.append(f"req'[j].{f} = req[j].{f}")
    return '\\A j \\in Ids : ' + ' /\\ '.join(lines)


def hd_frame(changes, where):
    lines = []
    for f in HD_FIELDS:
        if f in changes:
            lines.append(f"hd'[j].{f} = IF j = {where} THEN {changes[f]} ELSE hd[j].{f}")
        else:
            lines.append(f"hd'[j].{f} = hd[j].{f}")
    return '\\A j \\in Ids : ' + ' /\\ '.join(lines)


PRE = {
    'Lose': [
        ('i \\in Sent /\\ req[i].state = "pending"', 'BY DEF Lose, InvReq, TypeOK, Sent'),
        ("req' \\in [Ids -> [kind : Kinds \\cup {\"none\"}, actor : Actors, h : Ids \\cup {NoId}, cond : Ids \\cup {NoId}, "
         "st : Time, lease : Leases \\cup {0}, state : {\"none\", \"pending\", \"applied\", \"failed\"}, "
         "out : {\"none\", \"ok\", \"err\", \"ccf\"}]]", 'BY DEF Lose, TypeOK'),
        (req_frame({'state': '"failed"'}, 'i'), 'BY DEF Lose, TypeOK'),
        ('UNCHANGED <<now, rec, next, hd, obsT, obsL, busy, rbWait>>', 'BY DEF Lose'),
    ],
}


def lemma(name, params, expr, defs):
    hyps = 'Inv' + (', ' + params if params else '') + ', ' + expr
    out = [f"LEMMA {name}Step == ASSUME {hyps} PROVE Inv'"]
    out.append('  <1> USE DEF Inv')
    pre = PRE.get(name, [])
    for n, (claim, proof) in enumerate(pre):
        out.append(f'  <1>p{n}. {claim}')
        out.append(f'    {proof}')
    if pre:
        out.append('  <1> USE ' + ', '.join(f'<1>p{n}' for n in range(len(pre))))
    for n, c in enumerate(CONJ, 1):
        out.append(f"  <1>{n}. {c}'")
        body = OVERRIDES.get((name, c))
        if body is None:
            action_defs = '' if pre else defs + ', '
            body = f'    BY DEF {c}, {action_defs}{", ".join(x for x in CONJ if x != c)}, {HELP}'
        out.append(body)
    out.append(f'  <1>{len(CONJ) + 1}. QED')
    out.append('    BY ' + ', '.join(f'<1>{n}' for n in range(1, len(CONJ) + 1)) + ' DEF Inv')
    return '\n'.join(out)


def main():
    only = set(sys.argv[1:])
    parts = [HEADER]
    parts.append('''LEMMA StutterStep == Inv /\\ UNCHANGED vars => Inv'
  BY DEF vars, Inv, %s, %s
''' % (', '.join(CONJ), HELP))
    for name, params, expr, defs in ACTIONS:
        if only and name not in only:
            parts.append(f'LEMMA {name}Step == ASSUME Inv{", " + params if params else ""}, {expr} PROVE Inv\'\n  OMITTED\n')
        else:
            parts.append(lemma(name, params, expr, defs) + '\n')
    parts.append(FOOTER)
    open(os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), 'verification', 'tla', 'LockProof.tla'), 'w').write('\n'.join(parts))


if __name__ == '__main__':
    main()

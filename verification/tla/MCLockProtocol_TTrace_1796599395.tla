---- MODULE MCLockProtocol_TTrace_1796599395 ----
EXTENDS Sequences, TLCExt, MCLockProtocol, Toolbox, Naturals, TLC

_expression ==
    LET MCLockProtocol_TEExpression == INSTANCE MCLockProtocol_TEExpression
    IN MCLockProtocol_TEExpression!expression
----

_trace ==
    LET MCLockProtocol_TETrace == INSTANCE MCLockProtocol_TETrace
    IN MCLockProtocol_TETrace!trace
----

_inv ==
    ~(
        TLCGet("level") = Len(_TETrace)
        /\
        next = (4)
        /\
        rec = ([ex |-> TRUE, rvn |-> 3, lease |-> 1, rel |-> FALSE])
        /\
        rbWait = ([a1 |-> 0, a3 |-> 0])
        /\
        now = (3)
        /\
        obsT = ([c1 |-> <<-1, -1, -1>>, c2 |-> <<-1, 1, -1>>])
        /\
        busy = ([a1 |-> 2, a3 |-> 0])
        /\
        hd = (<<[ex |-> TRUE, rvn |-> 1, lease |-> 2, lookup |-> 1, rlq |-> FALSE], [ex |-> FALSE, rvn |-> 0, lease |-> 0, lookup |-> 0, rlq |-> FALSE], [ex |-> TRUE, rvn |-> 3, lease |-> 1, lookup |-> 3, rlq |-> FALSE]>>)
        /\
        obsL = ([c1 |-> <<0, 0, 0>>, c2 |-> <<0, 1, 0>>])
        /\
        req = (<<[lease |-> 2, kind |-> "acqNew", actor |-> "a1", h |-> 0, cond |-> 0, st |-> 1, state |-> "applied", out |-> "ok"], [lease |-> 1, kind |-> "hb", actor |-> "a1", h |-> 1, cond |-> 1, st |-> 1, state |-> "applied", out |-> "none"], [lease |-> 1, kind |-> "acqExp", actor |-> "a3", h |-> 0, cond |-> 2, st |-> 3, state |-> "applied", out |-> "ok"]>>)
    )
----

_init ==
    /\ now = _TETrace[1].now
    /\ rbWait = _TETrace[1].rbWait
    /\ obsL = _TETrace[1].obsL
    /\ obsT = _TETrace[1].obsT
    /\ next = _TETrace[1].next
    /\ hd = _TETrace[1].hd
    /\ busy = _TETrace[1].busy
    /\ rec = _TETrace[1].rec
    /\ req = _TETrace[1].req
----

_next ==
    /\ \E i,j \in DOMAIN _TETrace:
        /\ \/ /\ j = i + 1
              /\ i = TLCGet("level")
        /\ now  = _TETrace[i].now
        /\ now' = _TETrace[j].now
        /\ rbWait  = _TETrace[i].rbWait
        /\ rbWait' = _TETrace[j].rbWait
        /\ obsL  = _TETrace[i].obsL
        /\ obsL' = _TETrace[j].obsL
        /\ obsT  = _TETrace[i].obsT
        /\ obsT' = _TETrace[j].obsT
        /\ next  = _TETrace[i].next
        /\ next' = _TETrace[j].next
        /\ hd  = _TETrace[i].hd
        /\ hd' = _TETrace[j].hd
        /\ busy  = _TETrace[i].busy
        /\ busy' = _TETrace[j].busy
        /\ rec  = _TETrace[i].rec
        /\ rec' = _TETrace[j].rec
        /\ req  = _TETrace[i].req
        /\ req' = _TETrace[j].req

\* Uncomment the ASSUME below to write the states of the error trace
\* to the given file in Json format. Note that you can pass any tuple
\* to `JsonSerialize`. For example, a sub-sequence of _TETrace.
    \* ASSUME
    \*     LET J == INSTANCE Json
    \*         IN J!JsonSerialize("MCLockProtocol_TTrace_1796599395.json", _TETrace)

=============================================================================

 Note that you can extract this module `MCLockProtocol_TEExpression`
  to a dedicated file to reuse `expression` (the module in the 
  dedicated `MCLockProtocol_TEExpression.tla` file takes precedence 
  over the module `MCLockProtocol_TEExpression` below).

---- MODULE MCLockProtocol_TEExpression ----
EXTENDS Sequences, TLCExt, MCLockProtocol, Toolbox, Naturals, TLC

expression == 
    [
        \* To hide variables of the `MCLockProtocol` spec from the error trace,
        \* remove the variables below.  The trace will be written in the order
        \* of the fields of this record.
        now |-> now
        ,rbWait |-> rbWait
        ,obsL |-> obsL
        ,obsT |-> obsT
        ,next |-> next
        ,hd |-> hd
        ,busy |-> busy
        ,rec |-> rec
        ,req |-> req
        
        \* Put additional constant-, state-, and action-level expressions here:
        \* ,_stateNumber |-> _TEPosition
        \* ,_nowUnchanged |-> now = now'
        
        \* Format the `now` variable as Json value.
        \* ,_nowJson |->
        \*     LET J == INSTANCE Json
        \*     IN J!ToJson(now)
        
        \* Lastly, you may build expressions over arbitrary sets of states by
        \* leveraging the _TETrace operator.  For example, this is how to
        \* count the number of times a spec variable changed up to the current
        \* state in the trace.
        \* ,_nowModCount |->
        \*     LET F[s \in DOMAIN _TETrace] ==
        \*         IF s = 1 THEN 0
        \*         ELSE IF _TETrace[s].now # _TETrace[s-1].now
        \*             THEN 1 + F[s-1] ELSE F[s-1]
        \*     IN F[_TEPosition - 1]
    ]

=============================================================================



Parsing and semantic processing can take forever if the trace below is long.
 In this case, it is advised to uncomment the module below to deserialize the
 trace from a generated binary file.

\*
\*---- MODULE MCLockProtocol_TETrace ----
\*EXTENDS IOUtils, MCLockProtocol, TLC
\*
\*trace == IODeserialize("MCLockProtocol_TTrace_1796599395.bin", TRUE)
\*
\*=============================================================================
\*

---- MODULE MCLockProtocol_TETrace ----
EXTENDS MCLockProtocol, TLC

trace == 
    <<
    ([next |-> 1,rec |-> [ex |-> FALSE, rvn |-> 0, lease |-> 0, rel |-> FALSE],rbWait |-> [a1 |-> 0, a3 |-> 0],now |-> 0,obsT |-> [c1 |-> <<-1, -1, -1>>, c2 |-> <<-1, -1, -1>>],busy |-> [a1 |-> 0, a3 |-> 0],hd |-> <<[ex |-> FALSE, rvn |-> 0, lease |-> 0, lookup |-> 0, rlq |-> FALSE], [ex |-> FALSE, rvn |-> 0, lease |-> 0, lookup |-> 0, rlq |-> FALSE], [ex |-> FALSE, rvn |-> 0, lease |-> 0, lookup |-> 0, rlq |-> FALSE]>>,obsL |-> [c1 |-> <<0, 0, 0>>, c2 |-> <<0, 0, 0>>],req |-> <<[lease |-> 0, kind |-> "none", actor |-> "a1", h |-> 0, cond |-> 0, st |-> 0, state |-> "none", out |-> "none"], [lease |-> 0, kind |-> "none", actor |-> "a1", h |-> 0, cond |-> 0, st |-> 0, state |-> "none", out |-> "none"], [lease |-> 0, kind |-> "none", actor |-> "a1", h |-> 0, cond |-> 0, st |-> 0, state |-> "none", out |-> "none"]>>]),
    ([next |-> 1,rec |-> [ex |-> FALSE, rvn |-> 0, lease |-> 0, rel |-> FALSE],rbWait |-> [a1 |-> 0, a3 |-> 0],now |-> 1,obsT |-> [c1 |-> <<-1, -1, -1>>, c2 |-> <<-1, -1, -1>>],busy |-> [a1 |-> 0, a3 |-> 0],hd |-> <<[ex |-> FALSE, rvn |-> 0, lease |-> 0, lookup |-> 0, rlq |-> FALSE], [ex |-> FALSE, rvn |-> 0, lease |-> 0, lookup |-> 0, rlq |-> FALSE], [ex |-> FALSE, rvn |-> 0, lease |-> 0, lookup |-> 0, rlq |-> FALSE]>>,obsL |-> [c1 |-> <<0, 0, 0>>, c2 |-> <<0, 0, 0>>],req |-> <<[lease |-> 0, kind |-> "none", actor |-> "a1", h |-> 0, cond |-> 0, st |-> 0, state |-> "none", out |-> "none"], [lease |-> 0, kind |-> "none", actor |-> "a1", h |-> 0, cond |-> 0, st |-> 0, state |-> "none", out |-> "none"], [lease |-> 0, kind |-> "none", actor |-> "a1", h |-> 0, cond |-> 0, st |-> 0, state |-> "none", out |-> "none"]>>]),
    ([next |-> 2,rec |-> [ex |-> FALSE, rvn |-> 0, lease |-> 0, rel |-> FALSE],rbWait |-> [a1 |-> 0, a3 |-> 0],now |-> 1,obsT |-> [c1 |-> <<-1, -1, -1>>, c2 |-> <<-1, -1, -1>>],busy |-> [a1 |-> 1, a3 |-> 0],hd |-> <<[ex |-> FALSE, rvn |-> 0, lease |-> 0, lookup |-> 0, rlq |-> FALSE], [ex |-> FALSE, rvn |-> 0, lease |-> 0, lookup |-> 0, rlq |-> FALSE], [ex |-> FALSE, rvn |-> 0, lease |-> 0, lookup |-> 0, rlq |-> FALSE]>>,obsL |-> [c1 |-> <<0, 0, 0>>, c2 |-> <<0, 0, 0>>],req |-> <<[lease |-> 2, kind |-> "acqNew", actor |-> "a1", h |-> 0, cond |-> 0, st |-> 1, state |-> "pending", out |-> "none"], [lease |-> 0, kind |-> "none", actor |-> "a1", h |-> 0, cond |-> 0, st |-> 0, state |-> "none", out |-> "none"], [lease |-> 0, kind |-> "none", actor |-> "a1", h |-> 0, cond |-> 0, st |-> 0, state |-> "none", out |-> "none"]>>]),
    ([next |-> 2,rec |-> [ex |-> TRUE, rvn |-> 1, lease |-> 2, rel |-> FALSE],rbWait |-> [a1 |-> 0, a3 |-> 0],now |-> 1,obsT |-> [c1 |-> <<-1, -1, -1>>, c2 |-> <<-1, -1, -1>>],busy |-> [a1 |-> 1, a3 |-> 0],hd |-> <<[ex |-> FALSE, rvn |-> 0, lease |-> 0, lookup |-> 0, rlq |-> FALSE], [ex |-> FALSE, rvn |-> 0, lease |-> 0, lookup |-> 0, rlq |-> FALSE], [ex |-> FALSE, rvn |-> 0, lease |-> 0, lookup |-> 0, rlq |-> FALSE]>>,obsL |-> [c1 |-> <<0, 0, 0>>, c2 |-> <<0, 0, 0>>],req |-> <<[lease |-> 2, kind |-> "acqNew", actor |-> "a1", h |-> 0, cond |-> 0, st |-> 1, state |-> "applied", out |-> "none"], [lease |-> 0, kind |-> "none", actor |-> "a1", h |-> 0, cond |-> 0, st |-> 0, state |-> "none", out |-> "none"], [lease |-> 0, kind |-> "none", actor |-> "a1", h |-> 0, cond |-> 0, st |-> 0, state |-> "none", out |-> "none"]>>]),
    ([next |-> 2,rec |-> [ex |-> TRUE, rvn |-> 1, lease |-> 2, rel |-> FALSE],rbWait |-> [a1 |-> 0, a3 |-> 0],now |-> 1,obsT |-> [c1 |-> <<-1, -1, -1>>, c2 |-> <<-1, -1, -1>>],busy |-> [a1 |-> 0, a3 |-> 0],hd |-> <<[ex |-> TRUE, rvn |-> 1, lease |-> 2, lookup |-> 1, rlq |-> FALSE], [ex |-> FALSE, rvn |-> 0, lease |-> 0, lookup |-> 0, rlq |-> FALSE], [ex |-> FALSE, rvn |-> 0, lease |-> 0, lookup |-> 0, rlq |-> FALSE]>>,obsL |-> [c1 |-> <<0, 0, 0>>, c2 |-> <<0, 0, 0>>],req |-> <<[lease |-> 2, kind |-> "acqNew", actor |-> "a1", h |-> 0, cond |-> 0, st |-> 1, state |-> "applied", out |-> "ok"], [lease |-> 0, kind |-> "none", actor |-> "a1", h |-> 0, cond |-> 0, st |-> 0, state |-> "none", out |-> "none"], [lease |-> 0, kind |-> "none", actor |-> "a1", h |-> 0, cond |-> 0, st |-> 0, state |-> "none", out |-> "none"]>>]),
    ([next |-> 3,rec |-> [ex |-> TRUE, rvn |-> 1, lease |-> 2, rel |-> FALSE],rbWait |-> [a1 |-> 0, a3 |-> 0],now |-> 1,obsT |-> [c1 |-> <<-1, -1, -1>>, c2 |-> <<-1, -1, -1>>],busy |-> [a1 |-> 2, a3 |-> 0],hd |-> <<[ex |-> TRUE, rvn |-> 1, lease |-> 2, lookup |-> 1, rlq |-> FALSE], [ex |-> FALSE, rvn |-> 0, lease |-> 0, lookup |-> 0, rlq |-> FALSE], [ex |-> FALSE, rvn |-> 0, lease |-> 0, lookup |-> 0, rlq |-> FALSE]>>,obsL |-> [c1 |-> <<0, 0, 0>>, c2 |-> <<0, 0, 0>>],req |-> <<[lease |-> 2, kind |-> "acqNew", actor |-> "a1", h |-> 0, cond |-> 0, st |-> 1, state |-> "applied", out |-> "ok"], [lease |-> 1, kind |-> "hb", actor |-> "a1", h |-> 1, cond |-> 1, st |-> 1, state |-> "pending", out |-> "none"], [lease |-> 0, kind |-> "none", actor |-> "a1", h |-> 0, cond |-> 0, st |-> 0, state |-> "none", out |-> "none"]>>]),
    ([next |-> 3,rec |-> [ex |-> TRUE, rvn |-> 2, lease |-> 1, rel |-> FALSE],rbWait |-> [a1 |-> 0, a3 |-> 0],now |-> 1,obsT |-> [c1 |-> <<-1, -1, -1>>, c2 |-> <<-1, -1, -1>>],busy |-> [a1 |-> 2, a3 |-> 0],hd |-> <<[ex |-> TRUE, rvn |-> 1, lease |-> 2, lookup |-> 1, rlq |-> FALSE], [ex |-> FALSE, rvn |-> 0, lease |-> 0, lookup |-> 0, rlq |-> FALSE], [ex |-> FALSE, rvn |-> 0, lease |-> 0, lookup |-> 0, rlq |-> FALSE]>>,obsL |-> [c1 |-> <<0, 0, 0>>, c2 |-> <<0, 0, 0>>],req |-> <<[lease |-> 2, kind |-> "acqNew", actor |-> "a1", h |-> 0, cond |-> 0, st |-> 1, state |-> "applied", out |-> "ok"], [lease |-> 1, kind |-> "hb", actor |-> "a1", h |-> 1, cond |-> 1, st |-> 1, state |-> "applied", out |-> "none"], [lease |-> 0, kind |-> "none", actor |-> "a1", h |-> 0, cond |-> 0, st |-> 0, state |-> "none", out |-> "none"]>>]),
    ([next |-> 3,rec |-> [ex |-> TRUE, rvn |-> 2, lease |-> 1, rel |-> FALSE],rbWait |-> [a1 |-> 0, a3 |-> 0],now |-> 1,obsT |-> [c1 |-> <<-1, -1, -1>>, c2 |-> <<-1, 1, -1>>],busy |-> [a1 |-> 2, a3 |-> 0],hd |-> <<[ex |-> TRUE, rvn |-> 1, lease |-> 2, lookup |-> 1, rlq |-> FALSE], [ex |-> FALSE, rvn |-> 0, lease |-> 0, lookup |-> 0, rlq |-> FALSE], [ex |-> FALSE, rvn |-> 0, lease |-> 0, lookup |-> 0, rlq |-> FALSE]>>,obsL |-> [c1 |-> <<0, 0, 0>>, c2 |-> <<0, 1, 0>>],req |-> <<[lease |-> 2, kind |-> "acqNew", actor |-> "a1", h |-> 0, cond |-> 0, st |-> 1, state |-> "applied", out |-> "ok"], [lease |-> 1, kind |-> "hb", actor |-> "a1", h |-> 1, cond |-> 1, st |-> 1, state |-> "applied", out |-> "none"], [lease |-> 0, kind |-> "none", actor |-> "a1", h |-> 0, cond |-> 0, st |-> 0, state |-> "none", out |-> "none"]>>]),
    ([next |-> 3,rec |-> [ex |-> TRUE, rvn |-> 2, lease |-> 1, rel |-> FALSE],rbWait |-> [a1 |-> 0, a3 |-> 0],now |-> 2,obsT |-> [c1 |-> <<-1, -1, -1>>, c2 |-> <<-1, 1, -1>>],busy |-> [a1 |-> 2, a3 |-> 0],hd |-> <<[ex |-> TRUE, rvn |-> 1, lease |-> 2, lookup |-> 1, rlq |-> FALSE], [ex |-> FALSE, rvn |-> 0, lease |-> 0, lookup |-> 0, rlq |-> FALSE], [ex |-> FALSE, rvn |-> 0, lease |-> 0, lookup |-> 0, rlq |-> FALSE]>>,obsL |-> [c1 |-> <<0, 0, 0>>, c2 |-> <<0, 1, 0>>],req |-> <<[lease |-> 2, kind |-> "acqNew", actor |-> "a1", h |-> 0, cond |-> 0, st |-> 1, state |-> "applied", out |-> "ok"], [lease |-> 1, kind |-> "hb", actor |-> "a1", h |-> 1, cond |-> 1, st |-> 1, state |-> "applied", out |-> "none"], [lease |-> 0, kind |-> "none", actor |-> "a1", h |-> 0, cond |-> 0, st |-> 0, state |-> "none", out |-> "none"]>>]),
    ([next |-> 3,rec |-> [ex |-> TRUE, rvn |-> 2, lease |-> 1, rel |-> FALSE],rbWait |-> [a1 |-> 0, a3 |-> 0],now |-> 3,obsT |-> [c1 |-> <<-1, -1, -1>>, c2 |-> <<-1, 1, -1>>],busy |-> [a1 |-> 2, a3 |-> 0],hd |-> <<[ex |-> TRUE, rvn |-> 1, lease |-> 2, lookup |-> 1, rlq |-> FALSE], [ex |-> FALSE, rvn |-> 0, lease |-> 0, lookup |-> 0, rlq |-> FALSE], [ex |-> FALSE, rvn |-> 0, lease |-> 0, lookup |-> 0, rlq |-> FALSE]>>,obsL |-> [c1 |-> <<0, 0, 0>>, c2 |-> <<0, 1, 0>>],req |-> <<[lease |-> 2, kind |-> "acqNew", actor |-> "a1", h |-> 0, cond |-> 0, st |-> 1, state |-> "applied", out |-> "ok"], [lease |-> 1, kind |-> "hb", actor |-> "a1", h |-> 1, cond |-> 1, st |-> 1, state |-> "applied", out |-> "none"], [lease |-> 0, kind |-> "none", actor |-> "a1", h |-> 0, cond |-> 0, st |-> 0, state |-> "none", out |-> "none"]>>]),
    ([next |-> 4,rec |-> [ex |-> TRUE, rvn |-> 2, lease |-> 1, rel |-> FALSE],rbWait |-> [a1 |-> 0, a3 |-> 0],now |-> 3,obsT |-> [c1 |-> <<-1, -1, -1>>, c2 |-> <<-1, 1, -1>>],busy |-> [a1 |-> 2, a3 |-> 3],hd |-> <<[ex |-> TRUE, rvn |-> 1, lease |-> 2, lookup |-> 1, rlq |-> FALSE], [ex |-> FALSE, rvn |-> 0, lease |-> 0, lookup |-> 0, rlq |-> FALSE], [ex |-> FALSE, rvn |-> 0, lease |-> 0, lookup |-> 0, rlq |-> FALSE]>>,obsL |-> [c1 |-> <<0, 0, 0>>, c2 |-> <<0, 1, 0>>],req |-> <<[lease |-> 2, kind |-> "acqNew", actor |-> "a1", h |-> 0, cond |-> 0, st |-> 1, state |-> "applied", out |-> "ok"], [lease |-> 1, kind |-> "hb", actor |-> "a1", h |-> 1, cond |-> 1, st |-> 1, state |-> "applied", out |-> "none"], [lease |-> 1, kind |-> "acqExp", actor |-> "a3", h |-> 0, cond |-> 2, st |-> 3, state |-> "pending", out |-> "none"]>>]),
    ([next |-> 4,rec |-> [ex |-> TRUE, rvn |-> 3, lease |-> 1, rel |-> FALSE],rbWait |-> [a1 |-> 0, a3 |-> 0],now |-> 3,obsT |-> [c1 |-> <<-1, -1, -1>>, c2 |-> <<-1, 1, -1>>],busy |-> [a1 |-> 2, a3 |-> 3],hd |-> <<[ex |-> TRUE, rvn |-> 1, lease |-> 2, lookup |-> 1, rlq |-> FALSE], [ex |-> FALSE, rvn |-> 0, lease |-> 0, lookup |-> 0, rlq |-> FALSE], [ex |-> FALSE, rvn |-> 0, lease |-> 0, lookup |-> 0, rlq |-> FALSE]>>,obsL |-> [c1 |-> <<0, 0, 0>>, c2 |-> <<0, 1, 0>>],req |-> <<[lease |-> 2, kind |-> "acqNew", actor |-> "a1", h |-> 0, cond |-> 0, st |-> 1, state |-> "applied", out |-> "ok"], [lease |-> 1, kind |-> "hb", actor |-> "a1", h |-> 1, cond |-> 1, st |-> 1, state |-> "applied", out |-> "none"], [lease |-> 1, kind |-> "acqExp", actor |-> "a3", h |-> 0, cond |-> 2, st |-> 3, state |-> "applied", out |-> "none"]>>]),
    ([next |-> 4,rec |-> [ex |-> TRUE, rvn |-> 3, lease |-> 1, rel |-> FALSE],rbWait |-> [a1 |-> 0, a3 |-> 0],now |-> 3,obsT |-> [c1 |-> <<-1, -1, -1>>, c2 |-> <<-1, 1, -1>>],busy |-> [a1 |-> 2, a3 |-> 0],hd |-> <<[ex |-> TRUE, rvn |-> 1, lease |-> 2, lookup |-> 1, rlq |-> FALSE], [ex |-> FALSE, rvn |-> 0, lease |-> 0, lookup |-> 0, rlq |-> FALSE], [ex |-> TRUE, rvn |-> 3, lease |-> 1, lookup |-> 3, rlq |-> FALSE]>>,obsL |-> [c1 |-> <<0, 0, 0>>, c2 |-> <<0, 1, 0>>],req |-> <<[lease |-> 2, kind |-> "acqNew", actor |-> "a1", h |-> 0, cond |-> 0, st |-> 1, state |-> "applied", out |-> "ok"], [lease |-> 1, kind |-> "hb", actor |-> "a1", h |-> 1, cond |-> 1, st |-> 1, state |-> "applied", out |-> "none"], [lease |-> 1, kind |-> "acqExp", actor |-> "a3", h |-> 0, cond |-> 2, st |-> 3, state |-> "applied", out |-> "ok"]>>])
    >>
----


=============================================================================

---- CONFIG MCLockProtocol_TTrace_1796599395 ----
CONSTANTS
    Actors = { "a1" , "a3" }
    Clients = { "c1" , "c2" }
    ClientOf <- MCClientOf
    Leases = { 1 , 2 }
    MaxId = 3
    MaxTime = 3
    HeartbeatShrink = FALSE

INVARIANT
    _inv

CHECK_DEADLOCK
    \* CHECK_DEADLOCK off because of PROPERTY or INVARIANT above.
    FALSE

INIT
    _init

NEXT
    _next

CONSTANT
    _TETrace <- _trace

ALIAS
    _expression
=============================================================================
\* Generated on Sun Dec 06 23:23:43 UTC 2026
Unify pairs of terms.

## Input
Line 1: Q. Next Q lines, each `T1 = T2`. A term is a variable (a name starting with an
uppercase letter), a constant (a lowercase name or a non-negative integer), or a
compound `f(T, ...)` with a lowercase functor and one or more arguments. Spaces only
separate tokens and never appear inside a term.

## Rules
Find the most general unifier of T1 and T2. A variable cannot be bound to a term that
contains it (the occurs check), so `X = f(X)` fails. Constants unify only with
themselves; compounds unify when their functors and argument counts are equal and
their arguments unify pairwise.

## Output
One line per pair: `FAIL`, or `YES` followed by every variable that appears in the pair,
sorted by name, as `V=t` with t fully substituted. A variable left unbound by the
unifier is written as the alphabetically smallest variable it was unified with
(possibly itself).

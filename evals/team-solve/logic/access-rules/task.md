Decide access requests against a set of permission rules.

## Input
Line 1: M. Next M lines are rules, one of:
- `member U R` — user U has role R.
- `inherit R1 R2` — role R1 has every rule of role R2 (and of whatever R2 inherits).
- `allow S A P` / `deny S A P` — subject S may / may not do action A on paths matching P.
  S is `user:U` or `role:R`. A is an action word or `*` (any action).
  P is an exact path such as `/a/b`, or a wildcard `/a/*`, which matches every path
  strictly below `/a` (not `/a` itself). `/*` matches every path.
Then a line with Q, and Q lines `U A PATH`: may user U do action A on PATH?
Every PATH has at least one segment; segments are lowercase words.

## Rules
A user's rules are their own `user:` rules plus the rules of every role they reach:
their `member` roles and everything those roles inherit, transitively. Inheritance
may form cycles.

Of the user's rules that match the request (action equal or `*`, path matching), the
most specific decides. Compare, in order, and higher wins:
1. the number of fixed segments in the pattern (`/a/b` and `/a/b/*` have 2, `/*` has 0);
2. an exact pattern over a wildcard;
3. an exact action over `*`;
4. a `user:` rule over a `role:` rule.
If the most specific rules still tie, `deny` wins. With no matching rule, the answer is DENY.

## Output
ALLOW or DENY for each request, one per line.

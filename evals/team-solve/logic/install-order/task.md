Work out the order to install packages in.

## Input
Line 1: M. Next M lines, one of:
- `dep A B` — A requires B: installing A installs B, and B goes in before A.
- `opt A B` — A can use B: B is NOT installed because of A, but when B is being
  installed anyway, B goes in before A.
- `conflict A B` — A and B cannot both be installed.
Then a line with Q, and Q lines each listing the packages a user asks for.

## Rules
The install set of a request is the requested packages plus everything they require,
transitively. Ordering constraints come from every `dep` and every `opt` whose two
packages are both in the install set.
1. If two packages in the install set conflict, print `CONFLICT X Y` for the
   conflicting pair with X < Y that comes first in lexicographic order (compare X,
   then Y). This check comes first.
2. Otherwise, if the constraints are cyclic, print `CYCLE` followed by every package
   that lies on a cycle (a package that must come before itself), sorted, space-separated.
   A package that requires itself lies on a cycle.
3. Otherwise print the lexicographically smallest install order, space-separated: at
   each step, the smallest package name whose constraints are met.

## Output
One line per request.

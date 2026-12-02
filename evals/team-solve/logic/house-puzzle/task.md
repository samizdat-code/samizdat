Solve a logic-grid puzzle.

## Input
Line 1: N K — N houses in a row numbered 1..N from the left, and K attributes.
Next K lines: an attribute name followed by its N values. Each value of each
attribute belongs to exactly one house.
Then a line with C, and C clue lines, where `a=v` names the house whose attribute a is v:
- `same a=v b=w`   — the same house.
- `diff a=v b=w`   — different houses.
- `left a=v b=w`   — a=v is immediately to the left of b=w.
- `next a=v b=w`   — the two houses are adjacent.
- `before a=v b=w` — a=v is somewhere to the left of b=w.
- `at a=v i`       — a=v is house i.

## Output
`NONE` if no assignment satisfies every clue; `MANY c` with the count c if more than
one does; otherwise N lines, house 1 first: the house number, then `a=v` for every
attribute in input order, space-separated.

1 <= N <= 5, 1 <= K <= 5.

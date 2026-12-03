Answer questions about a family tree.

## Input
Line 1: M. Next M lines of facts:
- `parent P C` — P is a parent of C. A person has at most two parents.
- `male X`, `female X` — X's sex. Everyone with a sex fact has exactly one.
- `married A B` — A and B are married to each other.
Then a line with Q, and Q lines `REL X`.

## Relations
For person X, Y is X's:
- `grandparent`: a parent of a parent of X.
- `sibling`: someone other than X who shares at least one parent with X.
- `full-sibling`: a sibling with exactly the same two parents as X (both X and Y
  have two known parents).
- `half-sibling`: a sibling who is not a full sibling.
- `uncle`: a male sibling of a parent of X, or the male spouse of a sibling of a
  parent of X — but never a parent of X.
- `aunt`: the same, female.
- `cousin`: a child of a sibling of a parent of X who is neither X nor a sibling of X.
- `in-law`: a sibling of X's spouse, a spouse of X's sibling, or a spouse of a
  sibling of X's spouse — but never X or X's spouse.
- `ancestor`: a parent of X, or an ancestor of a parent of X.

## Output
For each question, the names of every such Y, sorted and space-separated, or `-`.

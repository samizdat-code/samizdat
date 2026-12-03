#!/usr/bin/env python3
"""Build the logic corpus: problems whose difficulty is the RULES, not the algorithm.

Each statement is a small rule system (inheritance, precedence, ordering,
constraints, kinship, unification) where a program fails by misreading one rule
rather than by being slow. It is the corpus the prolog tool is measured on: a
model that writes the rules down and queries them should misread fewer of them.

Same discipline as build_hard.py: every problem has a reference and an
independent brute force, cross-checked on random small inputs before anything is
written, and the public samples leave the traps out.

Written fresh for samizdat. Usage: python3 evals/team-solve/build_logic.py [out]
"""
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import build_hard as bh  # noqa: E402  (run, write, build)

HERE = os.path.dirname(os.path.abspath(__file__))
bh.PROBLEMS.clear()
problem = bh.problem

# 1 ---------------------------------------------------------------------------
problem("access-rules", """\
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
""", r'''
import sys
from collections import defaultdict
def main():
    it = iter(sys.stdin.read().split("\n"))
    m = int(next(it))
    member = defaultdict(set); inherit = defaultdict(set); rules = defaultdict(list)
    for _ in range(m):
        w = next(it).split()
        if w[0] == "member": member[w[1]].add(w[2])
        elif w[0] == "inherit": inherit[w[1]].add(w[2])
        else:
            kind, subj, act, pat = w
            wild = pat.endswith("/*")
            fixed = [s for s in (pat[:-2] if wild else pat).split("/") if s]
            rules[subj].append((kind, act, tuple(fixed), wild))
    reach = {}
    def roles_of(u):
        if u in reach: return reach[u]
        seen = set(); stack = list(member[u])
        while stack:
            r = stack.pop()
            if r in seen: continue
            seen.add(r); stack.extend(inherit[r])
        reach[u] = seen; return seen
    q = int(next(it)); out = []
    for _ in range(q):
        u, a, path = next(it).split()
        segs = tuple(s for s in path.split("/") if s)
        best = None; verdict = "DENY"
        subjects = [("user:" + u, 1)] + [("role:" + r, 0) for r in roles_of(u)]
        for subj, direct in subjects:
            for kind, act, fixed, wild in rules[subj]:
                if act != "*" and act != a: continue
                if wild:
                    if not (len(segs) > len(fixed) and segs[:len(fixed)] == fixed): continue
                elif segs != fixed: continue
                key = (len(fixed), 0 if wild else 1, 0 if act == "*" else 1, direct)
                if best is None or key > best:
                    best = key; verdict = "DENY" if kind == "deny" else "ALLOW"
                elif key == best and kind == "deny":
                    verdict = "DENY"
        out.append(verdict)
    print("\n".join(out))
main()
''', r'''
import sys
lines = sys.stdin.read().split("\n")
m = int(lines[0]); rl = [l.split() for l in lines[1:1+m]]
q = int(lines[1+m]); qs = [l.split() for l in lines[2+m:2+m+q]]
def matches(pat, path):
    p = path.split("/")[1:]
    if pat.endswith("/*"):
        base = pat[:-2].split("/")[1:] if pat != "/*" else []
        return len(p) > len(base) and p[:len(base)] == base
    return pat.split("/")[1:] == p
for u, a, path in qs:
    roles = {r[2] for r in rl if r[0] == "member" and r[1] == u}
    changed = True
    while changed:
        changed = False
        for r in rl:
            if r[0] == "inherit" and r[1] in roles and r[2] not in roles:
                roles.add(r[2]); changed = True
    cands = []
    for r in rl:
        if r[0] not in ("allow", "deny"): continue
        s = r[1]
        if not (s == "user:" + u or (s.startswith("role:") and s[5:] in roles)): continue
        if r[2] not in ("*", a) or not matches(r[3], path): continue
        pat = r[3]
        fixed = len([x for x in (pat[:-2] if pat.endswith("/*") else pat).split("/") if x])
        cands.append(((fixed, not pat.endswith("/*"), r[2] != "*", s.startswith("user:")), r[0]))
    if not cands: print("DENY"); continue
    top = max(k for k, _ in cands)
    kinds = {kd for k, kd in cands if k == top}
    print("DENY" if "deny" in kinds else "ALLOW")
''', [
"""6
member ann staff
inherit staff guest
allow role:guest read /docs/*
allow role:staff write /docs/*
deny user:ann write /docs/secret
allow role:staff read /admin
4
ann read /docs/a
ann write /docs/a
ann write /docs/secret
ann read /admin
""",
"""2
member bob dev
allow role:dev * /src/*
3
bob write /src/x/y
bob read /src
carl read /src/x
"""],
lambda r: _access_case(r, 4, 3, 12, 8),
lambda r: _access_case(r, 60, 120, 900, 900))


def _access_case(r, nroles, nusers, nrules, nq):
    roles = [f"r{i}" for i in range(nroles)]
    users = [f"u{i}" for i in range(nusers)]
    segs = ["a", "b", "c"]
    def path(lo=1):
        return "/" + "/".join(r.choice(segs) for _ in range(r.randint(lo, 3)))
    lines = []
    for _ in range(nrules):
        k = r.random()
        if k < 0.2: lines.append(f"member {r.choice(users)} {r.choice(roles)}")
        elif k < 0.35: lines.append(f"inherit {r.choice(roles)} {r.choice(roles)}")
        else:
            subj = f"user:{r.choice(users)}" if r.random() < 0.3 else f"role:{r.choice(roles)}"
            act = r.choice(["read", "write", "*"])
            x = r.random()
            pat = "/*" if x < 0.1 else (path() + "/*" if x < 0.55 else path())
            lines.append(f"{'deny' if r.random() < 0.3 else 'allow'} {subj} {act} {pat}")
    qs = [f"{r.choice(users)} {r.choice(['read', 'write'])} {path()}" for _ in range(nq)]
    return f"{len(lines)}\n" + "\n".join(lines) + f"\n{len(qs)}\n" + "\n".join(qs) + "\n"


# 2 ---------------------------------------------------------------------------
problem("install-order", """\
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
""", r'''
import sys, heapq
from collections import defaultdict
def main():
    it = iter(sys.stdin.read().split("\n"))
    m = int(next(it))
    dep = defaultdict(set); opt = defaultdict(set); conf = set()
    for _ in range(m):
        k, a, b = next(it).split()
        if k == "dep": dep[a].add(b)
        elif k == "opt": opt[a].add(b)
        else: conf.add((min(a, b), max(a, b)))
    q = int(next(it)); out = []
    for _ in range(q):
        req = next(it).split()
        s = set(); st = list(req)
        while st:
            x = st.pop()
            if x in s: continue
            s.add(x); st.extend(dep[x])
        bad = sorted(p for p in conf if p[0] in s and p[1] in s)
        if bad: out.append(f"CONFLICT {bad[0][0]} {bad[0][1]}"); continue
        before = defaultdict(set)  # x -> things that must come before x
        for a in s:
            for b in dep[a] | opt[a]:
                if b in s: before[a].add(b)
        after = defaultdict(set)
        for a in s:
            for b in before[a]: after[b].add(a)
        indeg = {x: len(before[x]) for x in s}
        h = [x for x in s if indeg[x] == 0]; heapq.heapify(h); order = []
        while h:
            x = heapq.heappop(h); order.append(x)
            for y in after[x]:
                indeg[y] -= 1
                if indeg[y] == 0: heapq.heappush(h, y)
        if len(order) == len(s):
            out.append(" ".join(order)); continue
        # Tarjan over the constraint graph: a node on a cycle is in an SCC of
        # size > 1, or has an edge to itself
        idx = {}; low = {}; on = set(); stk = []; cyc = set(); n = [0]
        sys.setrecursionlimit(10000)
        def sc(v):
            idx[v] = low[v] = n[0]; n[0] += 1; stk.append(v); on.add(v)
            for w in before[v]:
                if w not in idx: sc(w); low[v] = min(low[v], low[w])
                elif w in on: low[v] = min(low[v], idx[w])
            if low[v] == idx[v]:
                comp = []
                while True:
                    w = stk.pop(); on.discard(w); comp.append(w)
                    if w == v: break
                if len(comp) > 1 or v in before[v]: cyc.update(comp)
        for v in sorted(s):
            if v not in idx: sc(v)
        out.append("CYCLE " + " ".join(sorted(cyc)))
    print("\n".join(out))
main()
''', r'''
import sys, itertools
lines = sys.stdin.read().split("\n")
m = int(lines[0]); rs = [l.split() for l in lines[1:1+m]]
q = int(lines[1+m])
for line in lines[2+m:2+m+q]:
    s = set(line.split())
    while True:
        more = {b for k, a, b in rs if k == "dep" and a in s} - s
        if not more: break
        s |= more
    confs = sorted(tuple(sorted((a, b))) for k, a, b in rs if k == "conflict" and a in s and b in s)
    if confs: print("CONFLICT", *confs[0]); continue
    edges = {(b, a) for k, a, b in rs if k in ("dep", "opt") and a in s and b in s}
    reach = {(x, y) for x, y in edges}
    changed = True
    while changed:
        changed = False
        for (x, y) in list(reach):
            for (y2, z) in edges:
                if y2 == y and (x, z) not in reach: reach.add((x, z)); changed = True
    cyc = sorted(x for x in s if (x, x) in reach)
    if cyc: print("CYCLE", *cyc); continue
    for perm in itertools.permutations(sorted(s)):
        pos = {x: i for i, x in enumerate(perm)}
        if all(pos[a] < pos[b] for a, b in edges):
            print(*perm); break
''', [
"""4
dep app lib
dep lib core
opt app log
dep tool log
3
app
app tool
lib
""",
"""2
dep a b
conflict a c
2
a c
b c
"""],
lambda r: _install_case(r, 6, 9, 6),
lambda r: _install_case(r, 400, 500, 400, big=True))


def _install_case(r, n, m, q, big=False):
    names = sorted({"".join(r.choice("abcdefgh") for _ in range(3 if big else 1)) for _ in range(n)})
    lines = []
    for _ in range(m):
        k = r.random()
        a, b = r.choice(names), r.choice(names)
        if k < 0.6:
            # mostly acyclic: point downward in the name order, with the odd
            # back edge so cycles happen
            if a < b or r.random() < 0.12: lines.append(f"dep {a} {b}")
            else: lines.append(f"dep {b} {a}")
        elif k < 0.85: lines.append(f"opt {a} {b}")
        elif r.random() < (0.01 if big else 0.3): lines.append(f"conflict {a} {b}")
    qs = [" ".join(r.sample(names, r.randint(1, min(3, len(names))))) for _ in range(q)]
    return f"{len(lines)}\n" + "\n".join(lines) + f"\n{len(qs)}\n" + "\n".join(qs) + "\n"


# 3 ---------------------------------------------------------------------------
problem("house-puzzle", """\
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
""", r'''
import sys, itertools
def main():
    it = iter(sys.stdin.read().split("\n"))
    n, k = map(int, next(it).split())
    attrs = []; vals = {}
    for _ in range(k):
        w = next(it).split(); attrs.append(w[0]); vals[w[0]] = w[1:]
    c = int(next(it)); clues = []
    for _ in range(c):
        w = next(it).split()
        a = tuple(w[1].split("="))
        b = int(w[2]) if w[0] == "at" else tuple(w[2].split("="))
        clues.append((w[0], a, b))
    order = sorted(range(k), key=lambda i: -sum(1 for t, a, b in clues
                   if a[0] == attrs[i] or (isinstance(b, tuple) and b[0] == attrs[i])))
    pos = {}  # attr -> {value: house}
    def ok(t, a, b):
        if a[0] not in pos: return True
        pa = pos[a[0]][a[1]]
        if t == "at": return pa == b - 1
        if b[0] not in pos: return True
        pb = pos[b[0]][b[1]]
        return {"same": pa == pb, "diff": pa != pb, "left": pa + 1 == pb,
                "next": abs(pa - pb) == 1, "before": pa < pb}[t]
    sols = []; count = [0]
    def go(i):
        if i == k:
            count[0] += 1
            if count[0] == 1: sols.append({a: dict(p) for a, p in pos.items()})
            return
        at = attrs[order[i]]
        rel = [cl for cl in clues if cl[1][0] == at or (isinstance(cl[2], tuple) and cl[2][0] == at)]
        for perm in itertools.permutations(range(n)):
            pos[at] = dict(zip(vals[at], perm))
            if all(ok(*cl) for cl in rel): go(i + 1)
            del pos[at]
    go(0)
    if count[0] == 0: print("NONE")
    elif count[0] > 1: print("MANY", count[0])
    else:
        s = sols[0]
        for h in range(n):
            print(h + 1, *[f"{a}={v}" for a in attrs for v, p in s[a].items() if p == h])
main()
''', r'''
import sys, itertools
lines = sys.stdin.read().split("\n")
n, k = map(int, lines[0].split())
attrs = [lines[1+i].split() for i in range(k)]
c = int(lines[1+k]); clues = [l.split() for l in lines[2+k:2+k+c]]
sols = []
for perms in itertools.product(*[list(itertools.permutations(a[1:])) for a in attrs]):
    # perms[i][h] is attribute i's value in house h
    where = {}
    for i, a in enumerate(attrs):
        for h, v in enumerate(perms[i]): where[f"{a[0]}={v}"] = h + 1
    good = True
    for cl in clues:
        x = where[cl[1]]
        if cl[0] == "at": good = x == int(cl[2])
        else:
            y = where[cl[2]]
            good = {"same": x == y, "diff": x != y, "left": x + 1 == y,
                    "next": abs(x - y) == 1, "before": x < y}[cl[0]]
        if not good: break
    if good: sols.append(perms)
if not sols: print("NONE")
elif len(sols) > 1: print("MANY", len(sols))
else:
    for h in range(n):
        print(h + 1, *[f"{a[0]}={sols[0][i][h]}" for i, a in enumerate(attrs)])
''', [
"""3 2
color red green blue
pet cat dog fish
4
at color=red 1
left color=green color=blue
same pet=dog color=blue
next pet=cat pet=dog
""",
"""2 1
color red blue
1
next color=red color=blue
"""],
lambda r: _puzzle_case(r, r.randint(2, 4), r.randint(1, 3)),
lambda r: _puzzle_case(r, 5, 5, unique=True))

NAMES = {"color": "red green blue white ivory", "pet": "cat dog fish bird horse",
         "drink": "tea milk water juice coffee", "job": "baker smith cook tailor miner",
         "food": "bread cheese apple plum nut"}


def _count(n, attrs, vals, clues, cap):
    """Assignments satisfying `clues`, counting no further than `cap`."""
    import itertools
    pos = {}
    parsed = []
    for c in clues:
        w = c.split()
        parsed.append((w[0], tuple(w[1].split("=")),
                       int(w[2]) - 1 if w[0] == "at" else tuple(w[2].split("="))))
    def ok(t, a, b):
        if a[0] not in pos: return True
        pa = pos[a[0]][a[1]]
        if t == "at": return pa == b
        if b[0] not in pos: return True
        pb = pos[b[0]][b[1]]
        return {"same": pa == pb, "diff": pa != pb, "left": pa + 1 == pb,
                "next": abs(pa - pb) == 1, "before": pa < pb}[t]
    found = [0]
    def go(i):
        if found[0] >= cap: return
        if i == len(attrs): found[0] += 1; return
        a = attrs[i]
        for perm in itertools.permutations(range(n)):
            pos[a] = dict(zip(vals[a], perm))
            if all(ok(*c) for c in parsed): go(i + 1)
            del pos[a]
    go(0)
    return found[0]


def _puzzle_case(r, n, k, unique=False):
    attrs = list(NAMES)[:k]
    vals = {a: NAMES[a].split()[:n] for a in attrs}
    sol = {a: r.sample(vals[a], n) for a in attrs}  # sol[a][h]
    house = {(a, v): h for a in attrs for h, v in enumerate(sol[a])}
    def clue():
        a, b = r.choice(attrs), r.choice(attrs)
        va, vb = r.choice(vals[a]), r.choice(vals[b])
        ha, hb = house[(a, va)], house[(b, vb)]
        t = r.choice(["same", "diff", "left", "next", "before", "at"])
        if t == "at": return f"at {a}={va} {ha + 1}"
        holds = {"same": ha == hb, "diff": ha != hb, "left": ha + 1 == hb,
                 "next": abs(ha - hb) == 1, "before": ha < hb}[t]
        if (a, va) == (b, vb) or not holds: return None
        return f"{t} {a}={va} {b}={vb}"
    # Most cases are grown clue by clue until exactly one assignment is left,
    # as a real puzzle is; the rest stop short (MANY) or break (NONE).
    mode = "unique" if unique else r.choice(["unique", "unique", "unique", "many", "none"])
    clues = []
    if mode == "unique":
        while _count(n, attrs, vals, clues, 2) > 1:
            c = clue()
            if c: clues.append(c)
    else:
        while len(clues) < r.randint(1, n * k):
            c = clue()
            if c: clues.append(c)
    if mode == "none":
        # one clue the solution breaks, so NONE happens
        a = r.choice(attrs); v = r.choice(vals[a])
        clues.append(f"at {a}={v} {(house[(a, v)] + 1) % n + 1}" if n > 1 else f"at {a}={v} 1")
    head = f"{n} {k}\n" + "".join(f"{a} {' '.join(vals[a])}\n" for a in attrs)
    return head + f"{len(clues)}\n" + "\n".join(clues) + "\n"


# 4 ---------------------------------------------------------------------------
problem("kinship", """\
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
""", r'''
import sys
from collections import defaultdict
def main():
    it = iter(sys.stdin.read().split("\n"))
    m = int(next(it))
    par = defaultdict(set); kids = defaultdict(set); sex = {}; sp = defaultdict(set)
    for _ in range(m):
        w = next(it).split()
        if w[0] == "parent": par[w[2]].add(w[1]); kids[w[1]].add(w[2])
        elif w[0] in ("male", "female"): sex[w[1]] = w[0]
        else: sp[w[1]].add(w[2]); sp[w[2]].add(w[1])
    def sib(x): return {y for p in par[x] for y in kids[p]} - {x}
    def full(x): return {y for y in sib(x) if len(par[x]) == 2 and par[y] == par[x]}
    def uncles(x, s):
        out = set()
        for p in par[x]:
            for z in sib(p):
                out.add(z); out |= sp[z]
        return {y for y in out if sex.get(y) == s} - par[x]
    def ancestors(x):
        out = set(); st = list(par[x])
        while st:
            y = st.pop()
            if y in out: continue
            out.add(y); st.extend(par[y])
        return out
    rel = {
        "grandparent": lambda x: {g for p in par[x] for g in par[p]},
        "sibling": sib, "full-sibling": full,
        "half-sibling": lambda x: sib(x) - full(x),
        "uncle": lambda x: uncles(x, "male"), "aunt": lambda x: uncles(x, "female"),
        "cousin": lambda x: {c for p in par[x] for z in sib(p) for c in kids[z]} - sib(x) - {x},
        "in-law": lambda x: ({y for s in sp[x] for y in sib(s)} | {y for z in sib(x) for y in sp[z]}
                             | {y for s in sp[x] for z in sib(s) for y in sp[z]}) - {x} - sp[x],
        "ancestor": ancestors,
    }
    q = int(next(it)); out = []
    for _ in range(q):
        r, x = next(it).split()
        ys = sorted(rel[r](x))
        out.append(" ".join(ys) if ys else "-")
    print("\n".join(out))
main()
''', r'''
import sys
lines = sys.stdin.read().split("\n")
m = int(lines[0]); fs = [l.split() for l in lines[1:1+m]]
q = int(lines[1+m])
people = sorted({w for f in fs for w in f[1:]})
P = {(f[1], f[2]) for f in fs if f[0] == "parent"}
M = {f[1] for f in fs if f[0] == "male"}; F = {f[1] for f in fs if f[0] == "female"}
W = {(f[1], f[2]) for f in fs if f[0] == "married"} | {(f[2], f[1]) for f in fs if f[0] == "married"}
def parents(x): return {p for p in people if (p, x) in P}
def isp(p, c): return (p, c) in P
def sib(x, y): return x != y and any(isp(p, x) and isp(p, y) for p in people)
def full(x, y): return sib(x, y) and len(parents(x)) == 2 and parents(x) == parents(y)
def anc(x, y, seen=()):
    return isp(y, x) or any(isp(p, x) and p not in seen and anc(p, y, seen + (p,)) for p in people)
def unc(x, y, sx):
    if y not in sx or isp(y, x): return False
    return any(isp(p, x) and (sib(p, y) or any(sib(p, z) and (z, y) in W for z in people)) for p in people)
def cousin(x, y):
    return y != x and not sib(x, y) and any(isp(p, x) and sib(p, z) and isp(z, y) for p in people for z in people)
def inlaw(x, y):
    if y == x or (x, y) in W: return False
    return (any((x, s) in W and sib(s, y) for s in people) or any(sib(x, z) and (z, y) in W for z in people)
            or any((x, s) in W and sib(s, z) and (z, y) in W for s in people for z in people))
R = {"grandparent": lambda x, y: any(isp(p, x) and isp(y, p) for p in people),
     "sibling": sib, "full-sibling": full,
     "half-sibling": lambda x, y: sib(x, y) and not full(x, y),
     "uncle": lambda x, y: unc(x, y, M), "aunt": lambda x, y: unc(x, y, F),
     "cousin": cousin, "in-law": inlaw, "ancestor": anc}
for line in lines[2+m:2+m+q]:
    r, x = line.split()
    ys = [y for y in people if R[r](x, y)]
    print(" ".join(ys) if ys else "-")
''', [
"""9
parent ann bob
parent ann cat
parent bob dan
parent eve dan
male bob
female ann
female cat
married cat fred
male fred
4
sibling bob
uncle dan
aunt dan
grandparent dan
"""],
lambda r: _kin_case(r, 9, 8),
lambda r: _kin_case(r, 90, 300))

KIN = ["grandparent", "sibling", "full-sibling", "half-sibling", "uncle", "aunt",
       "cousin", "in-law", "ancestor"]


def _kin_case(r, n, q):
    # generations, each child drawing one or two parents from the generation above
    gens = [[f"p{i}" for i in range(max(2, n // 4))]]
    k = len(gens[0])
    while k < n:
        g = []
        for _ in range(min(n - k, max(2, n // 4))):
            g.append(f"p{k}"); k += 1
        gens.append(g)
    lines = []
    allp = [p for g in gens for p in g]
    for p in allp:
        if r.random() < 0.9: lines.append(f"{r.choice(['male', 'female'])} {p}")
    for up, down in zip(gens, gens[1:]):
        for c in down:
            for p in r.sample(up, r.choice([1, 2, 2, 2])):
                lines.append(f"parent {p} {c}")
    for g in gens:
        for _ in range(len(g) // 3):
            a, b = r.sample(g, 2)
            lines.append(f"married {a} {b}")
    qs = [f"{r.choice(KIN)} {r.choice(allp)}" for _ in range(q)]
    return f"{len(lines)}\n" + "\n".join(lines) + f"\n{len(qs)}\n" + "\n".join(qs) + "\n"


# 5 ---------------------------------------------------------------------------
problem("unify", """\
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
""", r'''
import sys
sys.setrecursionlimit(100000)
def parse(s, i=0):
    j = i
    while j < len(s) and (s[j].isalnum() or s[j] == "_"): j += 1
    name = s[i:j]
    if j < len(s) and s[j] == "(":
        args = []; j += 1
        while True:
            t, j = parse(s, j); args.append(t)
            if s[j] == ",": j += 1; continue
            j += 1; break
        return (name, tuple(args)), j
    return (name if name[0].isupper() else ("c", name)), j
def main():
    lines = sys.stdin.read().split("\n")
    out = []
    for line in lines[1:1+int(lines[0])]:
        l, r = line.split(" = ")
        a, _ = parse(l); b, _ = parse(r)
        vs = set()
        def coll(t):
            if isinstance(t, str): vs.add(t)
            elif t[0] != "c": [coll(x) for x in t[1]]
        coll(a); coll(b)
        bind = {}
        def walk(t):
            while isinstance(t, str) and t in bind: t = bind[t]
            return t
        def occurs(v, t):
            t = walk(t)
            if isinstance(t, str): return t == v
            return t[0] != "c" and any(occurs(v, x) for x in t[1])
        def uni(x, y):
            x, y = walk(x), walk(y)
            if x == y: return True
            if isinstance(x, str) or isinstance(y, str):
                if not isinstance(x, str): x, y = y, x
                if isinstance(y, str):
                    lo, hi = sorted((x, y)); bind[hi] = lo; return True
                if occurs(x, y): return False
                bind[x] = y; return True
            if x[0] == "c" or y[0] == "c": return x == y
            if x[0] != y[0] or len(x[1]) != len(y[1]): return False
            return all(uni(p, q) for p, q in zip(x[1], y[1]))
        def show(t):
            t = walk(t)
            if isinstance(t, str): return t
            if t[0] == "c": return t[1]
            return t[0] + "(" + ",".join(show(x) for x in t[1]) + ")"
        # a pair with no variables answers a bare YES, no trailing space
        out.append(" ".join(["YES"] + [f"{v}={show(v)}" for v in sorted(vs)]) if uni(a, b) else "FAIL")
    print("\n".join(out))
main()
''', r'''
import sys, re
sys.setrecursionlimit(100000)
def toks(s): return re.findall(r"[A-Za-z0-9_]+|[(),]", s)
def parse(ts, i):
    name = ts[i]; i += 1
    if i < len(ts) and ts[i] == "(":
        args = []; i += 1
        while True:
            t, i = parse(ts, i); args.append(t)
            if ts[i] == ",": i += 1; continue
            return ("f", name, args), i + 1
    return (("v", name) if name[0].isupper() else ("k", name)), i
def vars_of(t, acc):
    if t[0] == "v": acc.add(t[1])
    elif t[0] == "f": [vars_of(x, acc) for x in t[2]]
    return acc
def subst(t, v, u):
    if t[0] == "v": return u if t[1] == v else t
    if t[0] == "f": return ("f", t[1], [subst(x, v, u) for x in t[2]])
    return t
def mgu(eqs):
    # Martelli-Montanari: rewrite the equation set to solved form
    sol = {}
    while eqs:
        s, t = eqs.pop()
        if s == t: continue
        if s[0] != "v" and t[0] == "v": s, t = t, s
        if s[0] == "v":
            if t[0] == "v" and t[1] < s[1]: s, t = t, s
            if s[1] in vars_of(t, set()): return None
            eqs = [(subst(a, s[1], t), subst(b, s[1], t)) for a, b in eqs]
            sol = {k: subst(x, s[1], t) for k, x in sol.items()}
            if t[0] == "v":
                # orient var-var bindings toward the smaller name
                lo, hi = sorted((s[1], t[1]))
                sol[hi] = ("v", lo)
                sol = {k: subst(x, hi, ("v", lo)) for k, x in sol.items()}
                eqs = [(subst(a, hi, ("v", lo)), subst(b, hi, ("v", lo))) for a, b in eqs]
            else:
                sol[s[1]] = t
            continue
        if s[0] == "k" or t[0] == "k" or s[1] != t[1] or len(s[2]) != len(t[2]): return None
        eqs.extend(zip(s[2], t[2]))
    return sol
def show(t):
    return t[1] if t[0] != "f" else t[1] + "(" + ",".join(show(x) for x in t[2]) + ")"
lines = sys.stdin.read().split("\n")
for line in lines[1:1+int(lines[0])]:
    l, r = line.split(" = ")
    a, _ = parse(toks(l), 0); b, _ = parse(toks(r), 0)
    vs = sorted(vars_of(a, set()) | vars_of(b, set()))
    sol = mgu([(a, b)])
    if sol is None: print("FAIL"); continue
    def full(t):
        for _ in range(len(vs) + 2):
            for k, x in sol.items(): t = subst(t, k, x)
        return t
    print(" ".join(["YES"] + [f"{v}={show(full(('v', v)))}" for v in vs]))
''', [
"""3
f(X,b) = f(a,Y)
g(X) = g(h(Y))
p(X) = q(X)
"""],
lambda r: _unify_case(r, 6, 3),
lambda r: _unify_case(r, 300, 6))


def _unify_case(r, q, depth):
    vs = ["X", "Y", "Z", "W"]
    def term(d):
        x = r.random()
        if d == 0 or x < 0.3: return r.choice(vs)
        if x < 0.45: return r.choice(["a", "b", "0", "1"])
        f = r.choice(["f", "g", "h"])
        n = {"f": 2, "g": 1, "h": r.choice([1, 2])}[f]
        return f + "(" + ",".join(term(d - 1) for _ in range(n)) + ")"
    lines = []
    for _ in range(q):
        a = term(depth)
        b = a if r.random() < 0.15 else term(depth)
        lines.append(f"{a} = {b}")
    return f"{len(lines)}\n" + "\n".join(lines) + "\n"


if __name__ == "__main__":
    bh.build(sys.argv[1] if len(sys.argv) > 1 else os.path.join(HERE, "logic"))

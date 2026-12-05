#!/usr/bin/env python3
"""Build the graph corpus: tasks whose hard part is a graph, for the relatum arm.

Each is a reachability, shortest-path or components question with a rule a
quick reading gets wrong (a node that is hit but does not pass it on, a closed
start, a link added twice). relatum computes the plain graph answer in eval,
so the treatment arm can check a program against it on inputs it makes up;
the control has the same library on the classpath and is not told. Same
discipline as build_hard.py: a reference and an independently written brute
force, cross-checked on random small inputs before anything is written;
public samples leave the traps out.

Usage: python3 evals/team-solve/build_graph.py [out]
"""
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import build_hard as bh  # noqa: E402  (run, write, build)

HERE = os.path.dirname(os.path.abspath(__file__))
bh.PROBLEMS.clear()
problem = bh.problem


def names(n):
    return [f"m{i}" for i in range(n)]


# 1 ---------------------------------------------------------------------------
problem("blast-radius", """\
Work out which modules a change reaches through their imports.

## Input
Line 1: M. Next M lines `A B`: module A imports module B. Names are words of
letters and digits. A module may import itself, and the same line may repeat.
Then a line with K, then one line with the K SEALED modules separated by
spaces (an empty line when K is 0).
Then a line with Q, and Q lines each naming one module X that changes.

## Rules
When X changes, a module is AFFECTED when it imports X, or when it imports an
affected module that is not sealed. A sealed module can be affected; it just
does not pass the change on to the modules that import it. Whether X itself is
sealed makes no difference to the modules that import X. X itself is never
counted as affected, even when the imports lead back to it.

A name that appears in no import line is a module that imports nothing and
that nothing imports.

## Output
For each query, one line: the number of affected modules, then the first three
of their names in ASCII order (fewer when there are fewer), separated by
single spaces.
""", r'''
import sys
from collections import defaultdict, deque
def main():
    lines = sys.stdin.read().split("\n")
    m = int(lines[0]); p = 1
    importers = defaultdict(set)
    for _ in range(m):
        a, b = lines[p].split(); p += 1
        importers[b].add(a)
    k = int(lines[p]); p += 1
    sealed = set(lines[p].split()) if k else set(); p += 1
    q = int(lines[p]); p += 1
    out = []
    for _ in range(q):
        x = lines[p].strip(); p += 1
        seen = {x}; hit = []; dq = deque([x])
        while dq:
            u = dq.popleft()
            for w in importers[u]:
                if w not in seen:
                    seen.add(w); hit.append(w)
                    if w not in sealed:
                        dq.append(w)
        hit.sort()
        out.append(" ".join([str(len(hit))] + hit[:3]))
    print("\n".join(out))
main()
''', r'''
import sys
def main():
    lines = sys.stdin.read().split("\n")
    m = int(lines[0])
    edges = [tuple(lines[1 + i].split()) for i in range(m)]
    k = int(lines[1 + m])
    sealed = set(lines[2 + m].split()) if k else set()
    q = int(lines[3 + m])
    for i in range(q):
        x = lines[4 + m + i].strip()
        aff = set()
        changed = True
        while changed:
            changed = False
            for a, b in edges:
                if a == x or a in aff:
                    continue
                if b == x or (b in aff and b not in sealed):
                    aff.add(a); changed = True
        s = sorted(aff)
        print(" ".join([str(len(s))] + s[:3]))
main()
''', ["""\
5
app core
app ui
ui core
cli app
core util
1
ui
3
core
util
cli
"""],
lambda r: _blast_case(r, r.randint(1, 9), r.randint(0, 16), r.randint(1, 6)),
lambda r: _blast_case(r, 20000, 120000, 60))


def _blast_case(r, n, m, q):
    ns = names(n)
    edges = [f"{r.choice(ns)} {r.choice(ns)}" for _ in range(m)]
    sealed = sorted(set(r.sample(ns, r.randint(0, max(0, n // 3)))))
    qs = [r.choice(ns + ["ghost"]) if r.random() < 0.95 else "ghost" for _ in range(q)]
    return (f"{m}\n" + "".join(e + "\n" for e in edges) + f"{len(sealed)}\n"
            + " ".join(sealed) + f"\n{q}\n" + "".join(x + "\n" for x in qs))


# 2 ---------------------------------------------------------------------------
problem("detour", """\
Find the cheapest route through a road network with some junctions closed.

## Input
Line 1: N M. Junctions are numbered 1..N. Next M lines `u v w`: a one-way road
from u to v costing w (1 <= w <= 10^9). Roads may repeat and may loop back to
the same junction.
Then a line with Q, and Q lines `s t k c1 ... ck`: travel from s to t while
the k junctions c1..ck are closed (k may be 0; a junction may be listed twice).

## Rules
A route may not pass through a closed junction, and that includes starting or
ending at one: if s or t is closed the answer is -1, even when s equals t.
Otherwise a trip from a junction to itself costs 0. If t cannot be reached,
the answer is -1.

## Output
For each query, the cheapest total cost, one per line.
""", r'''
import sys, heapq
def main():
    d = sys.stdin.buffer.read().split(); p = 0
    n, m = int(d[0]), int(d[1]); p = 2
    g = [[] for _ in range(n + 1)]
    for _ in range(m):
        u, v, w = int(d[p]), int(d[p+1]), int(d[p+2]); p += 3
        g[u].append((v, w))
    q = int(d[p]); p += 1
    out = []
    for _ in range(q):
        s, t, k = int(d[p]), int(d[p+1]), int(d[p+2]); p += 3
        closed = set(int(x) for x in d[p:p+k]); p += k
        if s in closed or t in closed:
            out.append("-1"); continue
        dist = {s: 0}; h = [(0, s)]; ans = -1
        while h:
            c, u = heapq.heappop(h)
            if c > dist[u]: continue
            if u == t: ans = c; break
            for v, w in g[u]:
                if v in closed: continue
                nc = c + w
                if nc < dist.get(v, 1 << 62):
                    dist[v] = nc; heapq.heappush(h, (nc, v))
        out.append(str(ans))
    print("\n".join(out))
main()
''', r'''
import sys
def main():
    d = sys.stdin.read().split()
    n, m = int(d[0]), int(d[1])
    es = [(int(d[2+3*i]), int(d[3+3*i]), int(d[4+3*i])) for i in range(m)]
    p = 2 + 3 * m
    q = int(d[p]); p += 1
    INF = float("inf")
    for _ in range(q):
        s, t, k = int(d[p]), int(d[p+1]), int(d[p+2]); p += 3
        closed = set(int(x) for x in d[p:p+k]); p += k
        if s in closed or t in closed:
            print(-1); continue
        dist = [INF] * (n + 1); dist[s] = 0
        for _ in range(n):
            for u, v, w in es:
                if u in closed or v in closed: continue
                if dist[u] + w < dist[v]: dist[v] = dist[u] + w
        print(-1 if dist[t] == INF else dist[t])
main()
''', ["""\
4 5
1 2 4
2 4 1
1 3 1
3 4 7
3 2 1
3
1 4 0
1 4 1 3
4 1 0
"""],
lambda r: _detour_case(r, r.randint(1, 7), r.randint(0, 14), r.randint(1, 8), 20),
lambda r: _detour_case(r, 3000, 15000, 150, 10 ** 9))


def _detour_case(r, n, m, q, wmax):
    es = [f"{r.randint(1, n)} {r.randint(1, n)} {r.randint(1, wmax)}" for _ in range(m)]
    qs = []
    for _ in range(q):
        k = r.choice([0, 0, 1, 2, 3]) if n > 1 else r.choice([0, 1])
        cs = [r.randint(1, n) for _ in range(k)]
        s = r.randint(1, n); t = s if r.random() < 0.1 else r.randint(1, n)
        qs.append(" ".join(map(str, [s, t, k] + cs)))
    return f"{n} {m}\n" + "".join(e + "\n" for e in es) + f"{q}\n" + "".join(x + "\n" for x in qs)


# 3 ---------------------------------------------------------------------------
problem("split", """\
Track how a friendship network falls apart and joins up as links come and go.

## Input
Line 1: N, people numbered 1..N. Line 2: Q. Next Q lines, one of:
- `+ u v`: a link between u and v is made. Links are two-way. The same pair
  may be linked more than once, and each link counts separately; u may equal v.
- `- u v`: one existing link between u and v is broken (there is always one).
- `?`: report on the network as it stands.

## Rules
Two people are in the same GROUP when a chain of links joins them. A person
with no links is a group of one.

## Output
For each `?`, one line: the number of groups, then the size of the largest.
""", r'''
import sys
from collections import Counter
def main():
    d = sys.stdin.read().split("\n")
    n = int(d[0]); q = int(d[1])
    links = Counter(); out = []
    for i in range(q):
        f = d[2 + i].split()
        if f[0] == "?":
            par = list(range(n + 1)); size = [1] * (n + 1)
            def find(x):
                while par[x] != x:
                    par[x] = par[par[x]]; x = par[x]
                return x
            comps = n
            for (u, v), c in links.items():
                if c <= 0: continue
                a, b = find(u), find(v)
                if a != b:
                    if size[a] < size[b]: a, b = b, a
                    par[b] = a; size[a] += size[b]; comps -= 1
            big = max(size[find(x)] for x in range(1, n + 1))
            out.append(f"{comps} {big}")
        else:
            u, v = sorted((int(f[1]), int(f[2])))
            links[(u, v)] += 1 if f[0] == "+" else -1
    print("\n".join(out))
main()
''', r'''
import sys
def main():
    d = sys.stdin.read().split("\n")
    n = int(d[0]); q = int(d[1])
    links = []
    for i in range(q):
        f = d[2 + i].split()
        if f[0] == "+":
            links.append((int(f[1]), int(f[2])))
        elif f[0] == "-":
            u, v = int(f[1]), int(f[2])
            for j, (a, b) in enumerate(links):
                if (a, b) in ((u, v), (v, u)):
                    links.pop(j); break
        else:
            adj = {x: [] for x in range(1, n + 1)}
            for a, b in links:
                adj[a].append(b); adj[b].append(a)
            seen = set(); sizes = []
            for x in range(1, n + 1):
                if x in seen: continue
                stack = [x]; seen.add(x); c = 0
                while stack:
                    y = stack.pop(); c += 1
                    for z in adj[y]:
                        if z not in seen:
                            seen.add(z); stack.append(z)
                sizes.append(c)
            print(len(sizes), max(sizes))
main()
''', ["""\
5
6
+ 1 2
+ 2 3
?
- 1 2
+ 4 5
?
"""],
lambda r: _split_case(r, r.randint(1, 7), r.randint(1, 25)),
lambda r: _split_case(r, 3000, 30000, qfrac=0.01))


def _split_case(r, n, q, qfrac=0.25):
    links = []; ops = []
    for _ in range(q):
        x = r.random()
        if x < qfrac:
            ops.append("?")
        elif links and x < qfrac + 0.3:
            u, v = links.pop(r.randrange(len(links)))
            ops.append(f"- {v} {u}" if r.random() < 0.5 else f"- {u} {v}")
        else:
            u = r.randint(1, n); v = u if r.random() < 0.05 else r.randint(1, n)
            if links and r.random() < 0.15:
                u, v = r.choice(links)
            links.append((u, v)); ops.append(f"+ {u} {v}")
    if "?" not in ops:
        ops.append("?")
    return f"{n}\n{len(ops)}\n" + "".join(o + "\n" for o in ops)


# 4 ---------------------------------------------------------------------------
problem("within", """\
Count how far a message spreads in a follower network in a few hops.

## Input
Line 1: N M, accounts numbered 1..N. Next M lines `u v`: v sees what u posts
(one-way). Lines may repeat and u may equal v.
Then a line with Q, and Q lines `x k` (0 <= k <= N).

## Rules
A post by x reaches x itself at hop 0, and every account that sees a post
reached at hop h is reached at hop h + 1 unless it was reached earlier.

## Output
For each query, one line with two numbers: how many accounts (x included) are
reached within k hops, and the largest hop at which any account is reached at
all when hops are unlimited (0 when only x is reached).
""", r'''
import sys
from collections import deque
def main():
    d = sys.stdin.buffer.read().split()
    n, m = int(d[0]), int(d[1])
    g = [[] for _ in range(n + 1)]
    for i in range(m):
        g[int(d[2+2*i])].append(int(d[3+2*i]))
    p = 2 + 2 * m
    q = int(d[p]); p += 1
    out = []
    for _ in range(q):
        x, k = int(d[p]), int(d[p+1]); p += 2
        dist = {x: 0}; dq = deque([x]); within = 0; far = 0
        while dq:
            u = dq.popleft(); h = dist[u]
            if h <= k: within += 1
            if h > far: far = h
            for v in g[u]:
                if v not in dist:
                    dist[v] = h + 1; dq.append(v)
        out.append(f"{within} {far}")
    print("\n".join(out))
main()
''', r'''
import sys
def main():
    d = sys.stdin.read().split()
    n, m = int(d[0]), int(d[1])
    es = [(int(d[2+2*i]), int(d[3+2*i])) for i in range(m)]
    p = 2 + 2 * m
    q = int(d[p]); p += 1
    for _ in range(q):
        x, k = int(d[p]), int(d[p+1]); p += 2
        layers = [{x}]; seen = {x}
        while True:
            nxt = {v for u, v in es if u in layers[-1]} - seen
            if not nxt: break
            seen |= nxt; layers.append(nxt)
        within = sum(len(l) for l in layers[:k+1])
        print(within, len(layers) - 1)
main()
''', ["""\
5 5
1 2
2 3
3 1
3 4
5 1
3
1 1
1 5
4 2
"""],
lambda r: _within_case(r, r.randint(1, 8), r.randint(0, 16), r.randint(1, 6)),
lambda r: _within_case(r, 20000, 80000, 80))


def _within_case(r, n, m, q):
    es = [f"{r.randint(1, n)} {r.randint(1, n)}" for _ in range(m)]
    qs = [f"{r.randint(1, n)} {r.choice([0, 1, 2, r.randint(0, n)])}" for _ in range(q)]
    return f"{n} {m}\n" + "".join(e + "\n" for e in es) + f"{q}\n" + "".join(x + "\n" for x in qs)


if __name__ == "__main__":
    bh.build(sys.argv[1] if len(sys.argv) > 1 else os.path.join(HERE, "graph"))

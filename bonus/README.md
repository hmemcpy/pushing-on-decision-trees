# One more thing

[Back to the main example](../README.md) · [Scala source](BonusSchemes.scala) · [Haskell port](../haskell/README.md)

## One more rule

Given the five Slack notification paths from [Starting with paths](../Paths.md), we want to track how many rules are missing under each node and insert a sixth rule without touching the unaffected half of the tree. The examples below use [SlackPaths](SlackPaths.scala), not the ordered table from the main article.

### Materializing the forks

`WriterT[Vector, ...]` enumerates every path, but reusing subtrees requires explicit children at each fork. Interpreting a question into a one-level `Branch` pairs each finite answer with a leaf holding that answer; `program.foldMap(branch[Question])` then substitutes each leaf with the rest of the policy:

```scala
type Fork[R] = Branch[Question, R]
type Decision = Option[Boolean]
type Model = Free[Fork, Decision]

val partial: Model = tabulate(program)
assert(pathsToLeaves(partial) == program.traces)
```

[`branch`](../src/Decisions.scala) uses the same `Finite` interpreter as path enumeration. A `Branch` stores the question and a `Vector[(X, R)]` of labeled children with a `Functor` over `R`. `tabulate` wraps `foldMap` in `Free.defer`, and because `Fork` is a `Functor`, we can peel off one layer with `resume`:

```scala
type L[R] = Either[Decision, Fork[R]]
val first: L[Model] = partial.resume.swap
```

(`swap` moves the leaf decision to `Left`, matching our `Layer` convention.)

### Caching summaries in `Cofree`

Counting questions, covered leaves, and holes is a single fold:

```scala
case class Stats(questions: Int, covered: Int, missing: Int)

val statistics = Algebra[L, Stats] {
  case Left(Some(_)) => Stats(0, 1, 0)
  case Left(None)    => Stats(0, 0, 1)
  case Right(b) =>
    val xs = b.edges.map(_._2)
    Stats(1 + xs.map(_.questions).sum, xs.map(_.covered).sum, xs.map(_.missing).sum)
}
```

A plain `cata` returns `Stats(6, 5, 2)` at the root and discards the intermediate summaries computed for every subtree. Pairing each node's summary with its folded layer `L` (including leaves, so missing rules get `Stats(0, 0, 1)`) gives `Cofree[L, Stats]`:

```scala
type Annotated = Cofree[L, Stats]

val cached = annotate[L, Model, Stats](partial)(statistics)
assert(cached.head == Stats(6, 5, 2))
val children: L[Annotated] = cached.tail.value
```

![Each node caches its Stats. Muted has six questions, five covered leaves and two holes. Its No child keeps the summary for DnD.](../docs/figures/annotations.svg)

[`annotate`](../src/Schemes.scala) folds bottom-up, computing each parent's `head` from its children's heads and storing the children in `Eval.now`. Using the same algebra as an `Embed`, we can also assemble and update the annotated tree incrementally:

```scala
given statsEmbed: Embed[L, Annotated] = cachedEmbed(statistics)

val original = compose[Question, Boolean, Annotated](paths).toOption.get
val after = insert(original, overridePath).toOption.get
// Stats(6, 5, 2) becomes Stats(7, 6, 2)
```

[`insert`](../src/Decisions.scala) marks only the edge matching the next step of the path, and [`Edit`](../src/Schemes.scala) drives a `hyloM` that descends only marked edges and rebuilds parents only if a child changed. Inserting `overridePath` recomputes five annotations while sharing the DnD-off subtree by reference; inserting the same path again returns the original root untouched.

## Comparing recursion schemes on pruning

[The Titanic classifier](../src/Titanic.scala) trains a tree from labeled passengers by picking the highest information-gain question at each node, then prunes branches back into majority predictions.

Each node caches its training errors (`risk`), leaf count, per-removed-leaf pruning cost (`alpha`), and the minimum `alpha` anywhere in its subtree (`minAlpha`). Any subtree with `minAlpha` above the current threshold can be reused unchanged.

Run `scala-cli run . -- --bonus` from the repository root. The four schemes in [BonusSchemes.scala](BonusSchemes.scala) use the `Eval`-trampolined `cata` and `hylo` from [Schemes.scala](../src/Schemes.scala).

### Paramorphism (`para`)

A *paramorphism* folds bottom-up while giving the algebra both each child's original subtree and its folded result (`F[(T, R)]` as the layer):

```scala
// cata    F[A]      => A
// para    F[(T, A)] => A
```

[`bottomUp`](BonusSchemes.scala) uses both halves of the pair:

```scala
// Calculate this node's cost from the original children.
val cost = forkCost(b.edges.map(_._2._1.head))

// If a child changed and I'm keeping the split, rebuild with the new children.
val kids = b.map((old, pass) => pass.change.getOrElse(old))
```

Using the original children's costs keeps the pruning pass simultaneous - recalculating a parent's cost from already-pruned children would cascade collapses in a single pass.

The drawback shows up on a no-op threshold (`-1`, below the minimum cost of `0`): `para` visits all **140** nodes before returning the unchanged root, even though the root's `minAlpha` already rules out pruning in O(1).

### Apomorphism (`apo`) and Elgot algebras (`elgot`)

To skip untouched subtrees top-down, an *apomorphism* lets a parent return either a finished subtree (`Left`) or a seed to keep unfolding (`Right`) for each edge:

```scala
// apo
S => F[Either[T, S]]
```

```scala
val byEdge =
  if skip(tree) then tree
  else apo[L, Annotated, Annotated](tree) { t =>
    grow(t).map(_.map(child => if skip(child) then Left(child) else Right(child)))
  }
```

Here `grow` either replaces the node with a leaf or exposes its existing layer. The root has no parent, so it still needs an explicit `if skip(tree)` guard.

Moving `Either` outside `F` gives an *Elgot coalgebra* (`S => Either[A, F[S]]`), letting each node decide for itself whether to return immediately before producing a layer:

```scala
// Elgot
S => Either[A, F[S]]
```

```scala
val byNode = elgot[L, Annotated, Annotated](tree) { t =>
  if skip(t) then Left(t) else Right(grow(t))
}(costEmbed.algebra)
```

In [BonusSchemes.scala](BonusSchemes.scala), `elgot` is a 3-line `hylo` over `Either[A, F[R]]` (folding `Left` with `identity` and `Right` with the algebra). The [Haskell port](../haskell/src/Decisions.hs) uses `elgot` from `recursion-schemes` directly.

For Titanic pruning, `elgot` is ideal because `minAlpha` tells us upfront whether a subtree has work to do. Slack insertion is different: you may walk all the way to a leaf before discovering a duplicate path, and still want the original root back unchanged - which is what the bottom-up `Option[T]` in [`Edit`](../src/Schemes.scala) provides.

The checks compare `para`, `apo`, and `elgot` against `pruneAt` on a no-op and all nine pruning passes, checking shape, labels, predictions, costs, and reference identity (`eq`) on skipped subtrees.

### Zygomorphism (`zygo`)

Our Slack policy has six question nodes, but walking each of the five covered paths once answers `1 + 3 + 3 + 4 + 5 = 16` questions. Since each question node adds 1 to the length of every covered path below it - and `statistics` already counts those covered paths - we can compute that total in one pass without enumerating paths:

```scala
zygo[L, Model, Stats, Int](tree)(statistics) {
  case Left(_) => 0
  case Right(b) => b.edges.map { case (_, (stats, depth)) =>
    stats.covered + depth
  }.sum
}
```

A *zygomorphism* runs an auxiliary fold alongside the main fold via a single `cata` over `(B, A)`: the auxiliary algebra sees only `B`, the main algebra sees `(B, A)`, and unlike `para` we don't retain the original child subtrees.

## Backtracking search

When a question can have zero, one, or many valid answers, the same `unfoldProgram` loop handles backtracking search with `Question ~> LazyList`. See [From coloring a map to solving Sudoku](Sudoku.md) (checked under `--bonus`).

## Things to try

* Update `totalQuestions`'s main algebra to include `stats.missing` as well - the sum across all seven leaf depths should jump to `24`. Which two paths added `8`?
* Instrument `grow` in `compare`. On the first pruning pass, how many calls do `apo` and `elgot` avoid compared to `bottomUp`? Count calls to `skip` separately.
* Define two summary algebras both returning `Int`, and wrap the annotation in an `opaque type` scoped to a class owning the algebra so trees from one can't be edited with the other.
* Look at `TestEquality` in [the Haskell insertion code](../haskell/src/Decisions.hs). Scala relies on closed question enums and canonical schema selectors having stable equality; what evidence would an open question family need?

## Further reading

* [Matryoshka's catalog of schemes](https://github.com/precog/matryoshka) and [Droste](https://github.com/higherkindness/droste).
* Hinze, Wu and Gibbons, [Unifying Structured Recursion Schemes](https://www.cs.ox.ac.uk/publications/publication8034-abstract.html) and [Conjugate Hylomorphisms](https://www.cs.ox.ac.uk/people/nicolas.wu/papers/Hylomorphisms.pdf).
* Edward Kmett, [Elgot (Co)Algebras](https://ekmett.github.io/reader/2008/elgot-coalgebras/index.html).
* Visser and Löh, [Generic Storage in Haskell, §4.5](https://www.andres-loeh.de/GenericStorage/wgp10-genstorage.pdf#page=7), for sharing annotated subtrees.

## Running the other examples

```sh
scala-cli run . -- --bonus          # Akinator, Titanic, bonus schemes, and Sudoku
scala-cli run . -- --bonus --tables # also print Titanic's pruned decision table
scala-cli run . -- --play           # play Akinator with y, n, or ?
```

[Akinator](../src/Akinator.scala) selects questions by [information gain](../src/Information.scala).

The Titanic classifier uses a [seven-column extract](../titanic-features.csv) of [Zainab's dataset](https://github.com/zainab-ali/titanic/blob/master/src/main/resources/original.csv) (her [README](https://github.com/zainab-ali/titanic#the-dataset) credits Vanderbilt; see the [upstream project license](../TITANIC-LICENSE.txt)). Names and post-event fields are omitted, family counts are combined, and cabin presence is a boolean. The split is fixed at 785 training, 262 validation, and 262 test rows; among ten pruned candidates, selection picks the highest validation accuracy and breaks ties in favor of fewer leaves:

| Model | Leaves | Validation | Test |
|---|---:|---:|---:|
| Greedy | 89 | 200/262 | 206/262 |
| Selected | 10 | 200/262 | 208/262 |

The two trees disagree on 20 test passengers (pruning fixes 11 mistakes and introduces 9). Caveats: this is a single split, 263 missing ages map to `Adult`, 2 missing ports map to `Southampton`, 12 leaves have zero training rows (inheriting parent majority while still counting toward the size penalty), and greedy splitting misses interactions where neither feature is informative alone.

`--bonus --tables` exports the 10-leaf tree as a Decisions4s single-hit table that matches the tree across all 324 possible passenger profiles.

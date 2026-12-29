# One more thing

[Back to the main example](../README.md) · [Scala source](BonusSchemes.scala) · [Haskell port](../haskell/README.md)

## One more rule

Take the five notification paths from the walkthrough. How many rules are missing under `dnd`? If I add the sixth rule, can I update that answer without going anywhere near the other half of the tree?

### Keep the forks

The `WriterT` interpreter gave us every path. To reuse a subtree I'd like to get my hands on its children. Let's interpret a question into a little tree with one labelled edge per possible answer. Each edge leads to a leaf holding that answer.

```scala
type Fork[R] = Branch[Fact, R]
type Decision = Option[Boolean]
type Model = Free[Fork, Decision]

val partial: Model = policy.decide(branch[Fact])
assert(pathsToLeaves(partial) == policy.traces)
```

[`branch`](../src/Decisions.scala) uses the same `Finite` answers we used for enumeration. A `Branch` keeps the question and a `Vector[(X, R)]` of labelled children together. It knows how to `map` over the children. And what does `interpret` do with this little tree? It calls `flatMap(next)`, replacing each leaf with the rest of the policy. There's our leaf substitution from Act IV.

If we've already got the deferred program, `tabulate(program)` does the same thing by interpreting it with `branch`. Either way we can now inspect a single layer.

```scala
type L[R] = Either[Decision, Fork[R]]
val first: L[Model] = partial.resume.swap
```

Cats puts the result on the right, hence the `swap`. We can call `resume` here because we have a `Functor[Fork]`.

### Keep the answers, too

Here's a fold I'd like to do just once.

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

I get `Stats(6, 5, 2)`. What happened to the answer for `dnd`? I had to calculate it to get the answer for `muted`, and then I threw it away!

Let's keep the summary **and** the layer I just folded. The layer is the whole `Either`, so even a missing rule gets a summary. That's `Cofree[L, Stats]`.

```scala
type Annotated = Cofree[L, Stats]

val cached = annotate[L, Model, Stats](partial)(statistics)
assert(cached.head == Stats(6, 5, 2))
val children: L[Annotated] = cached.tail.value
```

![Each node caches its Stats. Muted has six questions, five covered leaves and two holes. Its No child keeps the summary for DnD.](../docs/figures/annotations.svg)

Remember the two piles? There's the one finished rule on the left and all four remaining rules on the right. Both holes are under `dnd`.

[`annotate`](../src/Schemes.scala) folds the finite tree bottom up. It reads each child's `head` to compute the parent summary and stores the children themselves in `Eval.now`. We already did the work. We can even assemble the annotated tree directly, one rule at a time, using the very same algebra.

```scala
given statsEmbed: Embed[L, Annotated] = cachedEmbed(statistics)

val original = compose[Fact, Boolean, Annotated](paths).toOption.get
val after = insert(original, overridePath).toOption.get
// Stats(6, 5, 2) becomes Stats(7, 6, 2)
```

[insert](../src/Decisions.scala) marks just the edge matching the next step of the path. [Edit](../src/Schemes.scala) lets a `hyloM` carry that work down and report changes on the way back up. The embedding recomputes five annotations, including the new leaves. The DnD-off subtree is still the very same object. Insert the rule again and we get the original root back.

## Can an existing recursion scheme do that?

Let's try a slightly different edit. [The classifier](../src/Titanic.scala) grows a tree from labelled passengers, then replaces some of its branches with predictions. This time the seed contains the passengers and the questions we haven't asked yet. At each fork we choose a question by information gain and split the passengers by their answers.

Instead of counting holes, we count training errors (`risk`) and leaves. How many extra errors would I make per leaf removed if I replaced this whole subtree with a single prediction? That's `alpha`. Each node caches the smallest such value anywhere in its subtree, including itself (`minAlpha`). If the threshold we're testing is lower, we can keep that whole subtree.

Run `scala-cli run . -- --bonus` from the repository root. The four schemes in [BonusSchemes.scala](BonusSchemes.scala) use the [finite-tree versions of `cata` and `hylo`](../src/Schemes.scala). These traverse every edge with `Eval` for stack safety.

## If we need the old child, why not just keep it?

Suppose we've already pruned the children of a node. For each child, we want either its pruned replacement or - if nothing changed - the original subtree. Which means our algebra needs access to both.

```scala
// cata    F[A]      => A
// para    F[(T, A)] => A
```

That's a *paramorphism*. To build one, use `F[(T, R)]` as the layer: project the tree, duplicate each child, keep one copy intact, and recurse into the other. In [`bottomUp`](BonusSchemes.scala), we lean on both halves of that pair for two very different reasons:

```scala
// Calculate this node's cost from the original children.
val cost = forkCost(b.edges.map(_._2._1.head))

// If a child changed and I'm keeping the split, rebuild with the new children.
val kids = b.map((old, pass) => pass.change.getOrElse(old))
```

Sticking to the old costs matters. If we recalculated a parent's cost from the *pruned* children, collapsing a child could cascade into collapsing its parent too - turning what should be a single simultaneous pass into a chain reaction.

Now test `bottomUp` with a threshold of `-1`. The smallest pruning cost in our training tree is zero, so nothing can possibly be pruned. How many nodes do we need to visit to figure that out?

Our `para` visited **140** - every single node in the tree. Sure, it handed back the original root without rebuilding a thing, except we could have made that call in O(1) just by glancing at `minAlpha` on the root!

## Who gets to say we're done?

Look at that cached `minAlpha` on each node during Titanic pruning. The moment it exceeds our threshold, that entire subtree is dead weight - we want to hand it straight back, annotations and all, without descending a single level.

An *apomorphism* lets a parent make that short-circuit decision for each of its children. Given a seed, produce a layer where every edge holds either a finished tree (`Left`) or another seed to keep unfolding (`Right`):

```scala
// apo
S => F[Either[T, S]]
```

Here both `S` and `T` happen to be `Annotated`, though the `Left`/`Right` tag still carries all the meaning - stop here versus keep going:

```scala
val byEdge =
  if skip(tree) then tree
  else apo[L, Annotated, Annotated](tree) { t =>
    grow(t).map(_.map(child => if skip(child) then Left(child) else Right(child)))
  }
```

`grow` either swaps the node for a leaf or exposes its existing layer. Notice that awkward `if skip(tree) then tree` guard right at the top: the root has no parent to make the edge decision for it, so we have to check it separately.

Now push the `Either` one step outward - outside the `F`. Suddenly the current node itself gets to decide whether to return immediately before even building a layer:

```scala
// Elgot
S => Either[A, F[S]]
```

```scala
val byNode = elgot[L, Annotated, Annotated](tree) { t =>
  if skip(t) then Left(t) else Right(grow(t))
}(costEmbed.algebra)
```

Turning that into a `hylo` takes three lines: use `Either[A, F[R]]` as the layer functor, fold `Left` with `identity`, and fold `Right` with our ordinary `F[A] => A` algebra. That's literally the entire [Elgot implementation](BonusSchemes.scala). (The [Haskell version](../haskell/src/Decisions.hs) pulls `elgot` straight out of `recursion-schemes`.)

For Titanic pruning, `elgot` is clean and direct - the cached `minAlpha` tells us upfront whether there's any work left in a subtree. Slack insertion is trickier: you might walk all the way down to a leaf before discovering you're re-inserting an identical path, and you *still* want the original root back untouched. That bottom-up `Option[T]` signal is what [`Edit`](../src/Schemes.scala) buys us.

The checks run all three alternatives against `pruneAt` on a no-op and across all nine pruning passes, verifying tree shape, questions, edge labels, predictions, costs, and reference equality (`eq`) on every skipped subtree.

## How many questions did we ask?

There's a sneaky ambiguity in that question. Our Slack policy has six question nodes in total. If we walk each of the five covered paths once, how many answers do we end up supplying?

We could enumerate all the paths and sum their lengths. Or notice something cleaner: every question node adds 1 to the length of *every* covered path passing through it. And conveniently, our `statistics` algebra already counts how many covered paths sit beneath each node!

```scala
zygo[L, Model, Stats, Int](tree)(statistics) {
  case Left(_) => 0
  case Right(b) => b.edges.map { case (_, (stats, depth)) =>
    stats.covered + depth
  }.sum
}
```

That gives us `16` (`1 + 3 + 3 + 4 + 5`). Holes contribute zero. (This weights every covered path equally; for real expected latency you'd weight each path by how often traffic actually hits it.)

That's a *zygomorphism*: a main fold that gets to read the results of an auxiliary fold at every step. In [BonusSchemes.scala](BonusSchemes.scala), it's just a single `cata` whose carrier is `(B, A)` - the auxiliary algebra sees only the `B`s, the main algebra sees both, and unlike `para` we don't have to keep the original child subtree around.

## What if we try every answer?

So far, given a question, somebody has always been kind enough to supply the answer. What happens if all we know is that it could be a 2 or a 7? [From colouring a map to solving Sudoku](Sudoku.md) puts Akinator's loop to work on a search problem. The checks run with the same `--bonus` flag.

## A few things to try

* `totalQuestions`'s auxiliary fold already counts holes. Update the main algebra to include `stats.missing` as well - the sum across all seven leaf depths should jump to `24`. Which two paths added `8`?
* Instrument `grow` inside `compare`. On the first real pruning pass, how many calls do `apo` and `elgot` avoid compared to `bottomUp`? Count calls to `skip` separately too.
* Write two different summary algebras that both return `Int`. How could you stop a tree built with one from being edited with the other? Try wrapping the annotation in an `opaque type` scoped to a class that owns the algebra.
* Check out `TestEquality` in [the Haskell insertion code](../haskell/src/Decisions.hs). Our Scala code relies on closed question enums and canonical schema selectors having sensible equality. What evidence would you ask the compiler for if the question family were open?

## Further reading

* [Matryoshka's catalog of schemes](https://github.com/precog/matryoshka) and [Droste](https://github.com/higherkindness/droste).
* Hinze, Wu and Gibbons, [Unifying Structured Recursion Schemes](https://www.cs.ox.ac.uk/publications/publication8034-abstract.html) and [Conjugate Hylomorphisms](https://www.cs.ox.ac.uk/people/nicolas.wu/papers/Hylomorphisms.pdf).
* Edward Kmett, [Elgot (Co)Algebras](https://ekmett.github.io/reader/2008/elgot-coalgebras/index.html).
* Visser and Löh, [Generic Storage in Haskell, §4.5](https://www.andres-loeh.de/GenericStorage/wgp10-genstorage.pdf#page=7), for sharing annotated subtrees.

## Running the other examples

```sh
scala-cli run . -- --bonus          # guessing game checks, classifier, edits and Sudoku
scala-cli run . -- --bonus --tables # also print the classifier's decision table
scala-cli run . -- --play           # play the guessing game with y, n or ?
```

[The guessing game](../src/Akinator.scala) chooses a question using [information gain](../src/Information.scala). The [map colouring and Sudoku walkthrough](Sudoku.md) explores what happens when we can try several answers.

I used a [seven-column extract](../titanic-features.csv) of [Zainab's data](https://github.com/zainab-ali/titanic/blob/master/src/main/resources/original.csv) (her [README](https://github.com/zainab-ali/titanic#the-dataset) credits Vanderbilt). The extract drops names and post-event columns, combines family counts, and records whether a cabin was listed. See the [upstream project license](../TITANIC-LICENSE.txt). The dataset is fixed at 785 training, 262 validation, and 262 test rows. Out of ten pruned candidates, we picked the one with the highest validation accuracy, breaking ties in favor of fewer leaves.

| Model | Leaves | Validation | Test |
|---|---:|---:|---:|
| Greedy | 89 | 200/262 | 206/262 |
| Selected | 10 | 200/262 | 208/262 |

Two extra correct predictions don't sound like much on paper. Under the hood, though, the two trees actually disagreed on 20 passengers - pruning fixed 11 mistakes and introduced nine. Even on the validation tie alone, I'd take the 10-leaf tree over the 89-leaf one.

Keep in mind this is a single split with some real modeling choices baked in. The parser maps 263 missing ages to `Adult` and two missing ports to `Southampton`. Twelve leaves end up with zero training rows, inheriting their parent's majority label while still counting toward the size penalty. And greedy splitting always misses feature interactions where neither feature looks useful on its own.

The ten paths of the selected classifier become the ten rows printed by `--bonus --tables`. The export agrees with the tree on all 324 possible passenger profiles.

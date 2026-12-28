# One more thing

[Back to the main example](../README.md) · [Scala source](BonusSchemes.scala) · [Haskell port](../haskell/README.md)

Wait - why did we invent `Edit` in the main walkthrough? Isn't there already a recursion scheme for reusing untouched subtrees?

As it turns out, there are several. The real question isn't whether you *can* reuse a subtree, it's *when* you find out you can. Let's try three classic schemes on the exact same Titanic pruning pass and see where each one shines (and where it hits a wall). Then we'll circle back to Slack for one more problem that needs two folds working together.

Run `scala-cli run . -- --bonus` from the repository root. All four schemes in [BonusSchemes.scala](BonusSchemes.scala) are built out of the exact same `cata` and `hylo` we already have.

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

# One more thing

[Back to the main example](../README.md) · [Scala source](Refactorings.scala) · [Haskell port](../haskell/README.md)

Why bother with `Edit`? Isn't there a recursion scheme that lets me reuse a subtree?

As it turns out, several. The interesting question is *when* I find out I can reuse it. Let's try three of them on exactly the same pruning pass. Then we'll go back to Slack for a slightly different problem involving two folds.

Run `scala-cli run . -- --bonus` from the repository root. All four functions in [the Scala file](Refactorings.scala) use the same `cata` and `hylo` as the main examples.

## If I need the old child, why not just keep it?

Suppose I've already pruned the children. For each child I'd like either its replacement or, if nothing changed, the original subtree. I need access to both.

```scala
// cata    F[A]      => A
// para    F[(T, A)] => A
```

That's a *paramorphism*. To derive it, take `F[(T, R)]` as the layer. Project the tree and duplicate each child. Keep one reference and recurse into the other. In [`bottomUp`](Refactorings.scala) I make two quite different uses of the pair.

```scala
// Calculate this node's cost from the original children.
val cost = forkCost(b.edges.map(_._2._1.head))

// If a child changed and I'm keeping the split, rebuild with the new children.
val kids = b.map((old, pass) => pass.change.getOrElse(old))
```

Using the old costs matters. Otherwise I might collapse a child, recalculate its parent's cost and collapse that too, all in what was supposed to be a simultaneous pruning pass.

Now try a threshold of −1. The smallest cost in our training tree is zero. How many nodes do I have to visit to decide to leave the whole thing alone?

My `para` visited **140**, every single one of them. It handed me back the original root and didn't have to rebuild a thing. I could have told you that by looking at the number on the root!

## Who gets to say we're done?

Consider one pass of Titanic pruning. The cached minimum tells me that some subtree is entirely uninteresting. I'd like to hand it back, annotations and all.

An *apomorphism* lets the parent make that decision for each child. Given a seed, produce a layer, putting either a finished tree or another seed at each edge.

```scala
// apo
S => F[Either[T, S]]
```

For this particular edit both `S` and `T` happen to be `Annotated`. Losing the distinction between `Left` and `Right` would still be rather unfortunate.

```scala
val byEdge =
  if skip(tree) then tree
  else apo[L, Annotated, Annotated](tree) { t =>
    grow(t).map(_.map(child => if skip(child) then Left(child) else Right(child)))
  }
```

Here `grow` either supplies a replacement leaf or exposes the old layer. Notice the separate check for the root. It doesn't have a parent to make the decision for it.

Move the `Either` outside the `F`. Now the current node gets to decide whether to return a result immediately, before producing a layer.

```scala
// Elgot
S => Either[A, F[S]]
```

```scala
val byNode = elgot[L, Annotated, Annotated](tree) { t =>
  if skip(t) then Left(t) else Right(grow(t))
}(costEmbed.algebra)
```

The ordinary algebra has type `F[A] => A`. To turn this into a `hylo`, use `Either[A, F[R]]` as the layer. Fold the left case with `identity` and the right case with the algebra. That's the entire [Elgot implementation](Refactorings.scala). The [Haskell version](../haskell/src/Decisions.hs) uses the one in `recursion-schemes` directly.

I rather like the Elgot version for pruning. I already know from the cache whether there's work to do. With Slack I may have to get all the way to the bottom of a path before I discover that I've inserted it before. I still want the original root back. That's the bit the `Option[T]` coming back up through [`Edit`](../src/Schemes.scala) buys me.

The checks compare all three alternatives with the main implementation on a no-op and all nine pruning passes. They check the shape, questions, labels, predictions, costs and reference identity of skipped subtrees.

## How many questions did I ask?

There's a less obvious ambiguity in that question. The policy contains five question nodes. If I follow each of the four covered paths once, how many answers will I have supplied?

I could enumerate the paths and add up their lengths. Or I could observe that a question adds one to the length of every covered path below it. Conveniently, `statistics` already tells me how many of those there are.

```scala
zygo[L, Model, Stats, Int](tree)(statistics) {
  case Left(_) => 0
  case Right(b) => b.edges.map { case (_, (stats, depth)) =>
    stats.covered + depth
  }.sum
}
```

I get 11, i.e. 1 + 3 + 3 + 4. A hole contributes zero. This calculation weights every covered path equally. For expected latency I'd probably want the frequencies with which people take those paths.

A *zygomorphism* lets the main algebra use the results of an auxiliary fold. In [the implementation](Refactorings.scala) the carrier of a single `cata` is `(B, A)`. The auxiliary algebra sees only the `B`s. The main one sees both. Unlike `para` I can now throw away the original child.

## A few things to try

* The auxiliary fold in `totalQuestions` already counts the holes. Change the main algebra to include `stats.missing` in the sum. The sum of all six leaf depths should be 18. Which two paths added seven?
* Instrument `grow` in `compare`. On the first real pruning pass, how many calls do `apo` and `elgot` save compared with the bottom-up version? Count calls to `skip` separately.
* Define two summary algebras returning `Int`. Can you prevent a value produced by one from being edited with the other? Try putting an opaque type inside a class that owns the algebra.
* Look at `TestEquality` in [the Haskell insertion code](../haskell/src/Decisions.hs). The Scala example relies on the closed question enums having sensible equality. What evidence should you ask for if you open up the family?

## Further reading

* [Matryoshka's catalogue of schemes](https://github.com/precog/matryoshka) and [Droste](https://github.com/higherkindness/droste).
* Hinze, Wu and Gibbons, [Unifying Structured Recursion Schemes](https://www.cs.ox.ac.uk/publications/publication8034-abstract.html) and [Conjugate Hylomorphisms](https://www.cs.ox.ac.uk/people/nicolas.wu/papers/Hylomorphisms.pdf).
* Edward Kmett, [Elgot (Co)Algebras](https://ekmett.github.io/reader/2008/elgot-coalgebras/index.html).
* Visser and Löh, [Generic Storage in Haskell, §4.5](https://www.andres-loeh.de/GenericStorage/wgp10-genstorage.pdf#page=7), for sharing annotated subtrees.

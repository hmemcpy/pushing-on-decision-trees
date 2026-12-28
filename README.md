# Pushing on decision trees

Some time ago I tried to model Slack's notification flowchart in Scala. Given a message, my notification preferences, whether I've muted the channel, etc., should I get a notification?

My intuition was that I should be able to *unfold* a tree from some configuration, then *fold* the tree into an answer. Which, incidentally, is a fairly roundabout way of writing an `if` statement.

Except I also wanted to ask a slightly different question. **Under what circumstances have I forgotten to make a decision?**

I'm assuming you're comfortable with Scala 3 and Cats and have seen these two talks. Consider them required viewing.

* Rob Norris, [Pure Functional Database Programming with Fixpoint Types](https://www.youtube.com/watch?v=rBmx9NsNSXM)
* Zainab Ali, [Exploring Decision Trees with Matryoshka](https://www.youtube.com/watch?v=TrPlVnoLxTI)

The snippets below share the imports of the linked files. Run the examples from the root with [Scala CLI](https://scala-cli.virtuslab.org/).

```sh
scala-cli run .                 # check all three examples
scala-cli run . -- --play       # y, n or ?
scala-cli run . -- --deep       # also exercise a tree 10,000 levels deep
scala-cli run . -- --bonus      # four more recursion schemes
```

[Slack](#should-i-get-a-notification) · [Akinator](#is-your-character-a-musician) · [Back to Slack](#one-more-path) · [Titanic](#will-it-float) · [Bonus chapter](bonus/README.md)

## Should I get a notification?

Here's the diagram that got me started. I came across it in [*Reducing Slack’s memory footprint*](https://slack.engineering/reducing-slacks-memory-footprint/) on the Slack Engineering blog.

[![Slack’s flowchart for deciding whether to notify a user about a message, including muted channels, thread subscriptions, Do Not Disturb and notification preferences](https://d34u8crftukxnk.cloudfront.net/slackpress/prod/sites/7/0_PV_09olld6K1l8jQ.png)](https://d34u8crftukxnk.cloudfront.net/slackpress/prod/sites/7/0_PV_09olld6K1l8jQ.png)

Notice what happens if you override Do Not Disturb. You end up back on the same path as somebody who didn't have it turned on in the first place. So, strictly speaking, I've already got myself a graph.

I'll take a few of those decisions and write them down as paths. I'll leave out thread subscriptions, for instance, so in [my little policy](src/Slack.scala) muting a channel is enough to suppress a notification. A dash means the setting doesn't matter on that path.

| Muted | DnD | Override | Channel preference | Mentioned | Outcome |
|---|---|---|---|---|---|
| Yes | – | – | – | – | SuppressMuted |
| No | Yes | No | – | – | SuppressDnD |
| No | No | – | Everything | – | SendEverything |
| No | No | – | Mentions | Yes | SendMention |

I'm in Do Not Disturb. I haven't muted the channel. You've overridden DnD. Do I get the message?

Beats me. I haven't written that path yet.

A missing decision is a perfectly good leaf. So my result is `Option[Outcome]`. The distinction between `None` and `Some(SuppressDnD)` is pretty much the reason this repository exists.

Let's take just the second row. I have three questions, all of which happen to have Boolean answers. I got as far as the third row before running out of Booleans.

```scala
enum Question[A]:
  case Muted       extends Question[Boolean]
  case InDnD       extends Question[Boolean]
  case DnDOverride extends Question[Boolean]
  case Channel     extends Question[Preference]
  case Mention     extends Question[Boolean]
```

A step pairs a question and an answer of the appropriate type. Once I've made the pair I can forget what the type was. And since neither the pairing nor the path knows anything about Slack, let's push on those types a little.

```scala
final case class Step[Q[_], X](question: Q[X], answer: X)
final case class Path[Q[_], A](steps: Vector[Step[Q, ?]], result: A)
```

Now replace the one answer in a step with *all* the possible answers, each accompanied by whatever we're going to do next. That's [`Branch[Q, R]`](src/Decisions.scala). It hides an `X` and keeps a `Q[X]` and a `Vector[(X, R)]` together. The smart constructor checks the table against the declared answer space.

One layer of the tree is either a result or one of those branches.

```scala
type View[Q[_], A, R] = Either[A, Branch[Q, R]]
type L[R] = View[Question, Option[Outcome], R]
```

What do I have to supply to build the next layer? Whatever's left of the path. There's a small wrinkle. I can run out of steps because I've successfully matched the entire path, or because you gave me a different answer half way through it.

```scala
type Cursor = Option[List[Step[Question, ?]]]

def follow(path: Path[Question, Outcome]): Coalgebra[L, Cursor] =
  Coalgebra {
    case None => Left(None)
    case Some(Nil) => Left(Some(path.result))
    case Some(head :: tail) =>
      Right(choices(head.question)(a => Option.when(a == head.answer)(tail)))
  }
```

`choices` tabulates the function over the answers. For `Muted`, the yes branch gets `None` and the no branch gets the remaining two questions. There's no recursion here.

### Build it, tear it down, fuse the two

```scala
val seed: Cursor = Some(dndPath.steps.toList)
val grow = follow(dndPath)
val one = ana[L, Cursor, Model](seed)(grow)

val ctx = Context(dnd = true)
val decide = decideWith(ctx)
val result = cata(one)(decide)        // Some(SuppressDnD)
val counts = cata(one)(statistics)   // Stats(3, 1, 3)
```

Same tree, two algebras. One selects the result corresponding to the answer in my context. The other adds up questions, covered leaves and holes. If I'm going to throw the tree away immediately I can do this instead.

```scala
assert(hylo(seed)(grow)(decide) == result)
assert(hylo(seed)(grow)(statistics) == counts)
```

Look at the types we've been supplying, ignoring the wrappers for a moment.

```scala
// grow    : S => F[S]
// decide  : F[A] => A
// hylo    : S => A
```

In [Droste](https://github.com/higherkindness/droste), `Embed[F, T]` supplies the algebra that puts a layer together and `Project[F, T]` supplies the coalgebra that takes it apart. Substitute either of those into `hylo` and we get our [`ana` and `cata`](src/Schemes.scala).

There's a catch. Try setting `muted = true`. You know the answer to the second row after one question. How much of that row did the fused version visit?

All of it. In strict Scala the child results are already there by the time my algebra gets to pick one. I've saved myself an intermediate tree. I'd also quite like to save myself the work.

## Is your character a musician?

Some time later I was trying to explain to my son how [Akinator](https://akinator.com/) works. You think of a character and the genie asks you questions until, somewhat annoyingly, it guesses who you're thinking of.

I wrote a [little guessing game](src/Akinator.scala) with six characters. I have no idea what the actual genie does. Mine asks the question with the highest expected information gain, updates the probabilities using Bayes' rule and removes the question. An unknown answer simply removes it. Once the best candidate reaches 95% or I run out of questions, I make a guess.

Hang on. I've written this before. I have some state, a question, and a way of obtaining the next state given an answer. This time the person supplying the answer is sitting next to me.

The obvious thing to try is to introduce an effect.

```scala
// step  : S => M[F[S]]
// join  : F[A] => M[A]
// hyloM : S => M[A]
```

In fact, we've been using `hyloM` all along. The [implementation](src/Schemes.scala) lifts both pure functions into `Eval` for stack safety. But try putting `IO` there and asking the questions in the step. Traversing a layer of three children sequences all three games. My son is going to be here a while.

What if I ask *one* question and leave it to the interpreter to supply the answer?

```scala
type Program[R] = Free[Question, R]

def step(game: Game): Program[Either[Game, Guess]] =
  if game.best.confidence >= 0.95 then Free.pure(Right(game.best))
  else Information.best(game.remaining)(game.informationGain) match
    case None => Free.pure(Right(game.best))
    case Some((attr, _)) =>
      Free.liftF[Question, Answer](Question.Observe(attr))
        .map(a => Left(game.update(attr, a)))
```

If you squint at that signature, the recursive part of the layer has exactly one position when we continue, and none when we're done. Cats has a perfectly good name for this loop.

```scala
val program = Free.defer[Question, Guess](Monad[Program].tailRecM(initial)(step))
val play = program.foldMap(console)
```

Try answering yes three times. Musician, male, metal. James Hetfield, with 98.97% confidence. With six hand-picked candidates I too can do impressive things with statistics.

### Where did my tree go?

I'd still like to inspect the game. How many ways are there to end up with a guess? What was rather useful about the Slack questions was that I could enumerate the answers. I didn't need that ability to *play*.

```scala
trait AnswerSpace[Q[_]]:
  def values[X](question: Q[X]): Vector[X]

type Tree[Q[_], A] = Free[[R] =>> Branch[Q, R], A]
```

Here's the bit I particularly like. I can turn a `Q[X]` into a `Branch[Q, X]`. What do I put against each possible answer? The answer itself! The rest of the program already knows what to do with it.

```scala
def tabulate[Q[_]: AnswerSpace, A](script: Free[Q, A]): Tree[Q, A] =
  type B[R] = Branch[Q, R]
  Free.defer[B, A](
    script.mapK(new (Q ~> B):
      def apply[X](q: Q[X]): B[X] = choices(q)(identity)
    )
  )
```

This is also the representation I used for `Model` in Slack, with `Option[Outcome]` at the leaves. `resume.swap` gives us a `View`. `Free.pure` and `Free.roll` put it back together.

Inspecting the first question exposes three answers and performs zero updates. Folding the whole thing visits 349 nodes. The [checks](src/Akinator.scala) recover 233 paths and replay every one against the original program, checking each question and the final guess. Replaying can redo the work. Nothing here memoizes it.

Two qualifications. Finite answers don't guarantee a finite game. Removing a question on every turn does. And if a question returns an `Int` but its table only allows 0 and 1, `foldMap` will happily accept 2. The [tree evaluator](src/Decisions.scala) reports `InvalidAnswer` in that case.

## One more path

Back to Slack. I've added the four paths in the table and I'd like to know how much of the policy I've covered. I could fold the tree with `statistics` every time I edit it. Or I could keep the result of the fold at every node.

```scala
def annotateLayer[F[_]: Functor, M](
    alg: Algebra[F, M]
): Algebra[F, Cofree[F, M]] =
  Algebra(layer => Cofree(alg(layer.map(_.head)), Eval.now(layer)))
```

Which gives me an `Embed` for free (well, cofree). I can build the annotated policy directly. [`compose`](src/Decisions.scala) starts with a single uncovered leaf and folds over the paths with `insert`.

```scala
val plain  = compose[Question, Outcome, Model](paths)
val cached = compose[Question, Outcome, Cached](paths)
```

Let's add the missing override path for someone who wants every message. I'd like to keep the entire DnD-off subtree, complete with its annotations. And if I accidentally add the same path twice, I'd like the second insertion to hand me back the very same root.

I spent some time looking for a recursion scheme that would let me do this. Then I looked at the type of the edit.

```scala
enum Edit[F[_], T, R]:
  case Keep()
  case Replace(layer: F[T])
  case Descend(children: F[(T, Option[R])])
```

**What if the thing I'm unfolding is the edit?**

`Keep` and `Replace` have no recursive positions. In `Descend` I keep the old child next to an optional bit of work. The [`Traverse` instance](src/Schemes.scala) visits each edge and recurses only on the `Some`s. This time that's precisely what I want `hyloM` to do.

On the way down, `R` is the old child and the remaining steps. A conflicting outcome fails the edit in `EitherT[Eval, Error, *]`. On the way up, `R` is an `Option[T]`. Now the two `Option`s are telling me two different things.

| Child result | What happened |
|---|---|
| `None` | I didn't visit the child. |
| `Some(None)` | I visited it and nothing changed. |
| `Some(Some(t))` | Use the new subtree `t`. |

Only the last case requires me to rebuild the parent. The embedding computes its new annotation from the children's heads. Here's where the types land in [`edit`](src/Schemes.scala).

```scala
type Check[A] = EitherT[Eval, E, A]
type Seed     = (T, S)
type Layer[R] = Edit[F, T, R]

// step: CoalgebraM[Check, Layer, Seed]
// join: Algebra[Layer, Option[T]]
val result = scheme.hyloM(join.lift[Check], step).apply((root, initial))
result.value.value.map(_.getOrElse(root))
```

| Policy | Covered leaves | Holes | Uncovered contexts out of 32 | New annotations for the edit |
|---|---:|---:|---:|---:|
| Four paths | 4 | 2 | 6 | – |
| Add override for Everything | 5 | 2 | 4 | 5 |
| Add it again | 5 | 2 | 4 | 0 |

Why are there still two holes? I've replaced one hole with a question. I supplied an answer for Everything. I'm still missing Mentions.

These are ordered paths. Insertion order can vary, but two paths that share a prefix must agree on the next question. And a path that asks whether the channel is muted twice and requires different answers is structurally possible and unreachable in a fixed context. That's why [the checks](src/Slack.scala) also compare all 32 contexts against a separate specification.

## Will it float?

At this point I had two examples which I'd been developing together. I wanted to try a third one. Would Zainab's [Titanic example](https://github.com/zainab-ali/titanic) fit?

This time I don't know the paths. I have a bunch of passengers and I know who survived. The seed is a set of labelled rows, the remaining features and a fallback prediction. Pick a feature, partition the rows by answer and remove that feature. A pure group, or a group with no useful split, becomes a leaf.

The [information gain](src/Information.scala) function from the guessing game works unchanged. In one case the joint distribution is over characters and possible answers, weighted by the current posterior. In the other it's over survival labels and observed answers, obtained by counting rows.

Here's [training](src/Titanic.scala), in its entirety once we've supplied the coalgebra.

```scala
def train[T](rows: Vector[Example], features: Vector[Question[?]] = questions)
    (using Embed[L, T]): T =
  require(rows.nonEmpty)
  ana[L, Training, T](Training(rows, features, counts(rows).majority))(strategy)
```

Pick `Model` for `T` and I get a classifier. Pick `Cofree[L, Cost]` and I get a classifier annotated with the costs needed for pruning. Expanding the definition of `ana` gives the fused version.

```scala
val twoPass = annotate[L, Model, Cost](train[Model](training))(summarize)
val fused   = train[Annotated](training)
```

The tests compare every node. The two trees could easily agree on the total number of mistakes and disagree on who survived.

For each candidate split I can calculate the extra training errors I'd make by replacing the whole subtree with a majority prediction, divided by the number of leaves I'd remove. I cache the smallest such value under each node. On each pass I prune all the weakest links using the old costs, then recompute costs at the affected ancestors.

Which leaves me with three possibilities. The subtree contains no candidate, the current node is a candidate, or I have to go looking for candidates in its children.

`Keep`, `Replace`, `Descend`.

The same edit that added a question to Slack just removed one from a classifier.

### Did the smaller tree do any good?

I used a [seven-column extract](titanic-features.csv) of [Zainab's data](https://github.com/zainab-ali/titanic/blob/master/src/main/resources/original.csv). Her [README](https://github.com/zainab-ali/titanic#the-dataset) credits Vanderbilt. The extract omits names and post-event fields, combines family counts and records cabin presence. See the [upstream project licence](TITANIC-LICENSE.txt). The split is fixed at 785 training, 262 validation and 262 test rows. Of ten candidates I picked the one with the most correct validation predictions, breaking ties in favour of fewer leaves.

| Model | Leaves | Validation | Test |
|---|---:|---:|---:|
| Greedy | 89 | 200/262 | 206/262 |
| Selected | 10 | 200/262 | 208/262 |

Two more correct predictions sounds rather uninteresting. The two trees actually disagreed on 20 passengers. Pruning fixed 11 mistakes and introduced nine. I'd take the smaller tree on the validation tie alone.

This is one split with some fairly consequential modelling choices. The parser assigns 263 missing ages to Adult and two missing ports to Southampton. Twelve leaves have no training rows. They inherit a prediction and count towards the size penalty. A greedy search also misses interactions when neither feature is useful individually.

I started out wanting to supply the bits of a decision specific to Slack and get somebody else to do the recursion. I hadn't expected to be able to supply the bits specific to *changing* the decision as well.

---

**Still here?** [The bonus chapter](bonus/README.md) takes the same examples apart with `para`, `zygo`, `apo` and Elgot. There's also a [Haskell version](haskell/README.md) if you'd like to see which bits disappear when the language is lazy.

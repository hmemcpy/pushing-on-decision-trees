# Starting with paths

This companion to [Pushing on decision trees](README.md) takes the opposite direction. We supply five disjoint paths, then export a `Single` table. The main article starts with six overlapping `First` rules and derives the paths. The two examples model different slices of the chart.

Nearly ten years ago I came across a blog post from Slack engineering called [*Reducing Slack's memory footprint*](https://slack.engineering/reducing-slacks-memory-footprint/). It contained the famous flowchart showing how Slack decides whether to send the user a notification or not.

[![Slack’s flowchart for deciding whether to notify a user about a message, including muted channels, thread subscriptions, Do Not Disturb and notification preferences](https://d34u8crftukxnk.cloudfront.net/slackpress/prod/sites/7/0_PV_09olld6K1l8jQ.png)](https://d34u8crftukxnk.cloudfront.net/slackpress/prod/sites/7/0_PV_09olld6K1l8jQ.png)

At the time, Scala and recursion schemes were all the rage, and I thought this particular problem could be solved by `unfold`ing a tree from a "seed" (Slack's state/config) and then `fold`ing it into a decision - send or suppress the notification.

Having seen a bunch of talks on recursion schemes, I felt this problem models particularly well as a decision tree, allowing unfolding (ana) and folding (cata) at the same time (hylo). But I never got around to seeing it through.

Nearly a decade since, nobody writes code anymore and Scala is on life support. But recently I stumbled upon the Slack flowchart again, and like a bad breakup without proper closure, I realized it was time to time travel to 2017 and finish what I'd started.

A few disclaimers: I used AI (GPT Astra 6.3 with Gemini Neon checking the work) to model my ideas into the output below. This went through several iterations and I ended up simplifying a lot from the initial version. I had it draft the initial README and rewrote 90% of it myself.

## Before we start

This post assumes familiarity with Scala 3, type lambdas, GADTs, functors/monads and the Cats library, and these two talks:

* Rob Norris, [Pure Functional Database Programming with Fixpoint Types](https://www.youtube.com/watch?v=rBmx9NsNSXM)
* Zainab Ali, [Exploring Decision Trees with Matryoshka](https://www.youtube.com/watch?v=TrPlVnoLxTI)

Rob's talk was likely the introduction of Free/Cofree, Fixpoint types and recursive data structures to many developers. His idea of "pushing types" to see an abstraction fall out is fully embraced here. Zainab's talk on modeling a feature extraction problem using decision trees directly maps to the implementation, and introduced many to recursion schemes for the first time.

## Act I. Should I get a notification?

Omitting threads and device-specific rules, we'll model five paths through the remaining slice. Each path ends in a single yes/no decision:

| Muted | DnD | Override | Channel preference | Direct message | Mentioned | Notify? |
|---|---|---|---|---|---|---|
| No | No | – | Mentions | Yes | – | Yes |
| No | No | – | Mentions | No | Yes | Yes |
| No | No | – | Everything | – | – | Yes |
| Yes | – | – | – | – | – | No |
| No | Yes | No | – | – | – | No |

The facts known when a message arrives fit into a case class:

```scala
enum Preference:
  case Everything, Mentions

case class Facts(
    preference: Preference = Preference.Everything,
    muted: Boolean = false,
    dnd: Boolean = false,
    overrideDnD: Boolean = false,
    directMessage: Boolean = false,
    mention: Boolean = false
)
```

### Questions

To represent checks independently of a concrete `Facts` value, we model each question as a **GADT** (generalized algebraic data type) parameterized by its answer type. Most questions return a `Boolean`, while channel preference returns a `Preference`:

```scala
enum Question[A]:
  case Muted         extends Question[Boolean]
  case InDnD         extends Question[Boolean]
  case OverrideDnD   extends Question[Boolean]
  case Channel       extends Question[Preference]
  case DirectMessage extends Question[Boolean]
  case Mention       extends Question[Boolean]
```

Because `Question[A]` is a GADT, pattern matching on it refines `A` in each branch. That lets us write a typed lookup against `Facts` - `read(Question.Muted, facts)` returns a `Boolean`, while `read(Question.Channel, facts)` returns a `Preference`:

```scala
def read[A](q: Question[A], facts: Facts): A = q match
  case Question.Muted         => facts.muted
  case Question.InDnD         => facts.dnd
  case Question.OverrideDnD   => facts.overrideDnD
  case Question.Channel       => facts.preference
  case Question.DirectMessage => facts.directMessage
  case Question.Mention       => facts.mention
```

### Trees and evaluation

Every node in the flowchart either reaches a final decision or asks a `Question[X]` and branches to the next subtree based on the answer.

![Follow No from Muted, Yes from In DnD and No from Override to Suppress.](docs/figures/path.svg)

Representing the outgoing edges as a function `X => Tree` handles both `Boolean` and `Preference` branches without fixing the branching factor:

```scala
enum Tree:
  case Leaf(send: Boolean)
  case Node[X](question: Question[X], next: X => Tree)

def decide(tree: Tree, facts: Facts): Boolean = tree match
  case Tree.Leaf(send)    => send
  case Tree.Node(q, next) => decide(next(read(q, facts)), facts)
```

Because `read(q, facts)` returns the exact `X` that `q` asks for, it feeds straight into `next`.

### Higher-kinded data

Notice the duplication: `Question` has the exact same six cases as `Facts` has fields, and `read` just maps each case back to its field. Can't we combine the two?

Drop the enum and `read`, and a question is just a function `Facts => A` that projects one field:

```scala
type Question[A] = Facts => A

val channel: Question[Preference] = _.preference
val muted: Question[Boolean]      = _.muted
```

We'll soon need the same record shape for more than plain values - a record of the questions themselves, finite answer domains, `IO` lookups, and decision-table predicates. Parameterizing `Facts` over a type constructor `F[_]` gives us **higher-kinded data (HKD)**, with `Id[A] = A` serving the concrete values:

```scala
import cats.Id

case class Facts[F[_]](
    preference: F[Preference],
    muted: F[Boolean],
    dnd: F[Boolean],
    overrideDnD: F[Boolean],
    directMessage: F[Boolean],
    mention: F[Boolean]
)
```

Now `Facts[Id]` is our concrete snapshot and `Facts[Question]` holds the six questions in the same shape. To project a field from *any* `Facts[F]`, `Question[A]` generalizes from `Facts => A` to a function polymorphic in `F[_]`:

```scala
trait Question[A]:
  def apply[F[_]](facts: Facts[F]): F[A]

val channel: Question[Preference] = new Question[Preference]:
  def apply[F[_]](facts: Facts[F]) = facts.preference

val muted: Question[Boolean] = new Question[Boolean]:
  def apply[F[_]](facts: Facts[F]) = facts.muted
```

### Natural transformations and generalizing the tree

Look back at `decide`:

```scala
def decide(tree: Tree, facts: Facts[Id]): Boolean = tree match
  case Tree.Leaf(send)    => send
  case Tree.Node(q, next) => decide(next(q(facts)), facts)
```

`decide` never inspects `Facts` directly - all it needs is a `read` function that answers any `Question[X]` with an `X`. A plain `Question[?] => Any` won't work because `X` changes at every node and has to match `next: X => Tree`. We need a polymorphic function that maps `Question[A] => Id[A]` for every `A` (and for `Facts[F]`, maps `Question[A] => F[A]`).

Generalizing that shape to any two type constructors `F[_]` and `G[_]` - a polymorphic function `F[A] => G[A]` for every `A`, without touching `A` - gives us a **natural transformation** (`FunctionK`, written `F ~> G` in Cats):

```scala
trait ~>[F[_], G[_]]:
  def apply[A](fa: F[A]): G[A]
```

Fixing a `Facts[F]` produces a `Question ~> F`:

```scala
import cats.~>

def reader[F[_]](facts: Facts[F]): Question ~> F =
  new (Question ~> F):
    def apply[A](q: Question[A]): F[A] = q(facts)
```

Assuming `q: Facts[Question]` holds the six field selectors (we'll derive this automatically with Decisions4s later):

```scala
val facts = Facts[Id](Preference.Mentions, false, true, false, false, false)
val answer: Question ~> Id = reader(facts)

assert(q.preference(facts) == facts.preference)
assert(q.preference(q)     == q.preference)
assert(answer(q.muted)     == facts.muted)
```

Now nothing in `Tree` or `decide` depends on `Facts`, `Question`, or `Boolean` - `Node` only requires that the question's answer type matches `next`'s input. Abstracting over both the question family `Q[_]` and the leaf type `A`:

```scala
enum Tree[Q[_], A]:
  case Leaf(value: A)
  case Node[Q[_], A, X](question: Q[X], next: X => Tree[Q, A])
      extends Tree[Q, A]

type Notifications = Tree[Question, Boolean]

def decide[Q[_], A](tree: Tree[Q, A])(answer: Q ~> Id): A = tree match
  case Tree.Leaf(a)       => a
  case Tree.Node(q, next) => decide(next(answer(q)))(answer)
```

Note the two roles in `Node`: `X` is local to that question (`Boolean` or `Preference`), while `A` is the final result of the tree.

## Act II. Unfolding rules into a tree

Rather than wiring `Tree.Node`s by hand (which is just nested `if`s with extra syntax), we want to unfold the tree directly from the five rows in our table.

### Typed paths and rules

Each step along a path pairs a `Question[A]` with an answer of the same type `A`, so mismatched pairs like `q.preference(true)` fail to compile:

```scala
case class Step[A](question: Question[A], answer: A)

extension [A](question: Question[A])
  def apply(answer: A): Step[A] = Step(question, answer)
```

Compare the two expressions: `q.muted(false)` constructs a `Step[Boolean]` specifying an edge, while `answer(q.muted)` reads the `Boolean` for a message.

A `Rule` is a list of heterogeneous steps (`List[Step[?]]`) paired with an outcome. Factoring out shared prefixes gives us the five rules:

```scala
case class Rule(steps: List[Step[?]], result: Boolean)

val Send = true
val Suppress = false

import Preference.*

val unmuted: List[Step[?]] = List(q.muted(false))
val inDnD        = unmuted :+ q.dnd(true)
val preference   = unmuted :+ q.dnd(false)
val mentionsOnly = preference :+ q.preference(Mentions)
val everything   = q.preference(Everything)

val dndPath = Rule(inDnD :+ q.overrideDnD(false), Suppress)

val paths = List(
  Rule(List(q.muted(true)), Suppress),
  dndPath,
  Rule(preference :+ everything, Send),
  Rule(mentionsOnly :+ q.directMessage(true), Send),
  Rule(mentionsOnly ++ List(q.directMessage(false), q.mention(true)), Send)
)
```

### Factoring out recursion (`TreeF` and `Fix`)

All five rules start with `q.muted`. Partitioning them by `q.muted`'s answer and stripping the first step leaves one finished rule on `true` (`Suppress`) and four remaining suffixes on `false`, all starting with `q.dnd`.

![The first step of the unfold (ana). Splitting the five rules at Muted leaves one finished rule on Yes and four suffixes starting with DnD on No.](docs/figures/split.svg)

**The seed is the list of remaining rules.** The `Facts` only enter later when folding the tree.

<details>
<summary>What if two rules disagree about the next question?</summary>

Two rules that share a prefix must agree on the next question - otherwise they don't describe paths through the same ordered tree. Comparing every pair of rules at their first point of divergence checks this up front: they must take different answers to the same question, neither may terminate early at a branch, and identical paths must agree on the outcome.

In the runnable code, `Policy.checked` deduplicates rules, checks all pairs, and rejects repeated questions on the same path.

</details>

Splitting the root pile for `q.muted` has type `Boolean => Seed`:

```scala
type Seed = List[Rule]

def afterMuted(answer: Boolean): Seed =
  paths.collect {
    case Rule(head :: rest, result) if head == q.muted(answer) =>
      Rule(rest, result)
  }

assert(afterMuted(false).size == 4)
```

We can't put `afterMuted` into `Tree.Node` because `next` expects `X => Tree[Q, A]`, not `X => Seed`. Following Rob Norris's [`Prof` -> `ProfF` step](https://github.com/tpolecat/cofree/blob/afe11f23ab5d11b94c180347b47ddfd3c59b6c85/tut/slides.html#L243-L255), we abstract over the recursive position `R` in `next`:

```scala
// next: X => Tree[Q, A]
// next: X => R

enum TreeF[Q[_], A, R]:
  case Leaf(value: A)
  case Node[Q[_], A, R, X](question: Q[X], next: X => R)
      extends TreeF[Q, A, R]
```

Notice one consequence of our five rules at `overrideDnD`: `false` matches `dndPath` (`Some(false)`), while `true` leaves an empty pile - no rule covers that case (`None`).

![No override leads to a finished rule, Some(false). An override leaves an empty pile, None.](docs/figures/fork.svg)

Because `TreeF` is polymorphic in `A`, we use `Option[Boolean]` to distinguish an explicit suppression (`Some(false)`) from an uncovered branch (`None`):

```scala
type Decision = Option[Boolean]
type NotificationF[R] = TreeF[Question, Decision, R]

val first: NotificationF[Seed] = TreeF.Node(q.muted, afterMuted)
```

Scala forbids cyclic type aliases (`type Notifications = NotificationF[Notifications]`), so we tie the recursive knot with `Fix`:

```scala
case class Fix[F[_]](unfix: F[Fix[F]])

type Notifications = Fix[NotificationF]
```

### Unfold (`ana`)

Generalizing `afterMuted` to any remaining pile gives a coalgebra `Seed => NotificationF[Seed]`:

```scala
import TreeF.*
import higherkindness.droste.{Algebra, Coalgebra, scheme}

// The rules have been checked. All paths here agree on the next question, if any.
val grow = Coalgebra[NotificationF, Seed] { remaining =>
  remaining match
    case Nil => Leaf(None)
    case Rule(Nil, result) :: _ => Leaf(Some(result))
    case Rule(first :: _, _) :: _ =>
      val groups = remaining.groupMap(_.steps.head)(r => r.copy(steps = r.steps.tail))
      val q = first.question
      Node(q, answer => groups.getOrElse(Step(q, answer), Nil))
}
```

Because `Step` is used as a map key, selectors must have stable equality and hash codes (using the single canonical selectors from `q`). `Nil` produces an uncovered leaf (`Leaf(None)`), while `Rule(Nil, result) :: _` produces a matched rule (`Leaf(Some(result))`).

To let [Droste](https://github.com/higherkindness/droste) drive the recursion, `TreeF[Q, A, *]` needs a `Functor` over `R`:

```scala
given [Q[_], A]: cats.Functor[[R] =>> TreeF[Q, A, R]] with
  def map[R, B](t: TreeF[Q, A, R])(f: R => B): TreeF[Q, A, B] = t match
    case Leaf(a)       => Leaf(a)
    case Node(q, next) => Node(q, next.andThen(f))
```

Using Droste's `Fix` and `scheme.ana`:

```scala
import higherkindness.droste.data.Fix

val build: Seed => Fix[NotificationF] = scheme.ana(grow)
val fixed = build(paths)
```

Because `map` composes `next.andThen`, `build(paths)` only splits the root pile upfront; deeper splits happen only when a continuation is called.

### Fold (`cata`)

With recursion factored out, folding `Fix[NotificationF]` into a `Decision` only needs a single-layer algebra. By the time the algebra runs, `map` has already composed the fold onto `next`:

| Stage | Type of `next` at `muted` |
|---|---|
| Split rules (`grow`) | `Boolean => Seed` |
| Unfold (`ana`) | `Boolean => Fix[NotificationF]` |
| Fold (`cata`) | `Boolean => Decision` |

```scala
def select(read: Question ~> Id) = Algebra[NotificationF, Decision] {
  case Leaf(a)       => a
  case Node(q, next) => next(read(q))
}
```

Running it on a DnD-on snapshot where `mention = true`:

```scala
val facts = Facts[Id](Mentions, muted = false, dnd = true,
  overrideDnD = false, directMessage = false, mention = true)

val read = reader(facts)
val fold: Fix[NotificationF] => Decision = scheme.cata(select(read))
fold(fixed)  // Some(false)
```

With DnD on and no override, evaluation stops at `overrideDnD` and never touches `preference` or `mention`.

![Fold (cata) with DnD on. Only the purple path is evaluated. Muted is false, DnD is true and override is false. The whole preference subtree is skipped.](docs/figures/trace.svg)

<details>
<summary>Path with DnD off</summary>

![Fold (cata) with DnD off. The path goes through Mentions, skips the DM shortcut, and reaches Mentioned. Yes sends a notification.](docs/figures/mention.svg)

With `dnd = false` and `mention = true`, evaluation reaches `mention` and returns `Some(true)`. Flipping `mention` to `false` returns `None`.

</details>

<details>
<summary>Interactive explorer</summary>

Open <a href="docs/index.html">docs/index.html</a> in a browser (on GitHub, use **Download raw file** and open it locally). **Replay** resets to the first question, **Next** steps one edge at a time, or click any node to jump directly to its path.

</details>

### Fusion (`hylo`)

In `fold(build(paths))`, every layer wrapped in `Fix` by `ana` is immediately unwrapped by `cata`. Fusing them with `scheme.hylo` skips the intermediate tree altogether:

```scala
val run: Seed => Decision = scheme.hylo(select(read), grow)

assert(run(paths) == fold(build(paths)))
```

There's the `hylo`. Took me long enough :)

![Unfold the rules into Fix with ana and fold with cata, or fuse the two with hylo. Both suppress the DnD notification.](docs/figures/fusion.svg)

Both `cata` and `hylo` only evaluate the questions along the taken path because `TreeF`'s `Functor` composes functions lazily (`next.andThen`). Note that `ana` doesn't memoize sub-splits: following the same branch twice splits that sub-pile twice.

## Act III. Tracing, enumeration, and decision tables

`Some(false)` tells us the outcome, not which checks led to it.

### Tracing with `Writer`

Instead of modifying the tree or the coalgebra, we wrap `read` in an interpreter that logs each `(question, answer)` step in `Writer`:

```scala
import cats.data.Writer

type Trace[A] = Writer[List[Step[?]], A]

def explain(read: Question ~> Id): Question ~> Trace =
  new (Question ~> Trace):
    def apply[A](q: Question[A]): Trace[A] =
      val answer = read(q)
      Writer(List[Step[?]](q(answer)), answer)
```

`select` expects `Question ~> Id`, so `Node` can't pass a `Trace[X]` directly to `next`. Generalizing `select` from `Id` to any `Monad[F]` takes two lines:

```scala
import cats.Monad

def interpret[F[_]: Monad](ask: Question ~> F) = Algebra[NotificationF, F[Decision]] {
  case Leaf(a)       => Monad[F].pure(a)
  case Node(q, next) => Monad[F].flatMap(ask(q))(next)
}
```

When `F = Id`, `interpret` reduces directly to `select`. And because `interpret` is still an `Algebra[NotificationF, F[Decision]]`, it still fuses with `grow` via `hylo`:

```scala
def decide[F[_]: Monad](ask: Question ~> F): F[Decision] =
  scheme.hylo(interpret(ask), grow).apply(paths)

assert(decide(read) == Some(false))
val (steps, decision) = decide(explain(read)).run
assert(steps == List(q.muted(false), q.dnd(true), q.overrideDnD(false)))
assert(decision == Some(false))
```

![The same DnD path interpreted with Id returns Suppress. Writer also keeps the three steps that produced it.](docs/figures/explain.svg)

For any covered path, the traced steps reconstruct the original rule:

```scala
assert(decision.map(b => Rule(steps, b)) == Some(dndPath))
```

The same `decide` works for effectful lookups: passing `reader(lookups)` for a `Facts[IO]` produces an `IO[Decision]` where a muted channel never executes the `dnd` or `preference` lookups.

### Enumerating all paths (`WriterT[Vector, ...]`)

To inspect every branch (including uncovered holes), we need the finite set of possible answers for each question:

```scala
case class Finite[A](values: Vector[A])

val booleans = Finite(Vector(true, false))
val preferences = Finite(Preference.values.toVector)

val domain = reader(Facts[Finite](preferences, booleans, booleans, booleans, booleans, booleans))

val answers = new (Question ~> Vector):
  def apply[A](q: Question[A]): Vector[A] = domain(q).values

decide(answers)
// Vector(Some(false), None, Some(false), Some(true), Some(true), Some(true), None)
```

`Vector` gives all seven leaf outcomes without their paths. Generalizing `explain` from `Writer` (`WriterT[Id, Log, *]`) to `WriterT[F, Log, *]` gives both:

```scala
import cats.Functor
import cats.data.WriterT
import cats.syntax.functor.*

type Log = List[Step[?]]
type Traced[F[_]] = [A] =>> WriterT[F, Log, A]

def explain[F[_]: Functor](ask: Question ~> F): Question ~> Traced[F] =
  new (Question ~> Traced[F]):
    def apply[A](q: Question[A]): Traced[F][A] =
      WriterT(ask(q).map(a => (List[Step[?]](q(a)), a)))
```

With `F = Id`, this is the single-path trace. With `F = Vector`, we recover every path through the tree:

```scala
val leaves = decide(explain(answers)).run
val covered = leaves.collect { case (steps, Some(b)) => Rule(steps, b) }

assert(leaves.size == 7)
assert(covered.toSet == paths.toSet)
```

![All seven traces, including both dashed No rule leaves. The DnD override covers eight possible inputs and an unmentioned non-DM accounts for two.](docs/figures/leaves.svg)

The five rules produce seven leaves - five covered and two holes. The `overrideDnD = true` hole covers 8 of the 64 possible `Facts` snapshots (`preference` × `directMessage` × `mention`), and the unmentioned non-DM hole covers 2 (`overrideDnD`), leaving 10 of 64 inputs uncovered.

Adding a sixth rule for `overrideDnD = true` when `preference = Everything` covers 4 of those 8 snapshots and pushes the hole down to `preference = Mentions`:

```scala
val overridePath = Rule(inDnD :+ q.overrideDnD(true) :+ everything, Send)
val revised = paths :+ overridePath
```

![The sixth rule replaces the override hole with a Preference question. Everything now sends, while Mentions still has no rule.](docs/figures/override.svg)

### Exporting to Decisions4s

Each dash (`–`) in the opening table is a wildcard predicate on one column. That gives us four interpretations of the exact same `Facts[F[_]]` record:

```scala
Facts[Id]         // a snapshot
Facts[Question]   // a selector for each field
Facts[Finite]     // the possible answers
Facts[UnaryTest]  // one row's input tests
```

[Decisions4s](https://business4s.org/decisions4s/docs/) models decision table inputs the exact same way, and its `derives HKD` derivation eliminates the manual selector boilerplate from Act I. Wrapping each derived selector once in `Schema` gives canonical equality and readable field names:

```scala
val schema = new Schema[Facts]
export schema.{Question, questions as q, reader, fields}

given (Question ~> Finite) =
  reader(HKD.gatherGivens[Facts, Finite])
```

`HKD.gatherGivens` populates `Facts[Finite]` from `Finite[Boolean]` and a derived `Finite[Preference]`. `fields` is the inverse of `reader`: given any `Question ~> F`, it fills a `Facts[F]`:

```scala
assert(fields(reader(facts)) == facts)
```

For each covered path, `fields` builds a `Facts[UnaryTest]` row - matching `it.equalsTo` for questions on the path and `it.catchAll` for omitted columns (equivalent to writing `any.copy(muted = it.isFalse, dnd = it.isTrue, overrideDnD = it.isFalse)` by hand):

```scala
val any = HKD[Facts].pure[UnaryTest]([A] => () => it.catchAll[A])
val dndRow = any.copy(muted = it.isFalse, dnd = it.isTrue, overrideDnD = it.isFalse)
```

Because distinct paths from the same tree diverge at some question, no input can match two rows, satisfying `HitPolicy.Single` (`Right(None)` for holes, `Right(Some(false))` for explicit suppression):

```scala
val table = decisionTable(covered)
table.evaluateSingle(facts).output.map(_.map(_.decision))  // Right(Some(false))
```

Verified across all 64 inputs. Unlike a flat table, the tree also encodes evaluation order, short-circuiting, and exact traces.

## Act IV. Tagless final to `Free`

Look at the signature of `decide`:

```scala
def decide[F[_]: Monad](ask: Question ~> F): F[Decision]
```

This is a **tagless final** encoding of the policy: any caller can interpret it into any `Monad[F]` by supplying `Question ~> F`.

### `flatMap` as a catamorphism

To see the corresponding *initial* encoding, look back at `Fix[TreeF]`:

```scala
type Tree[Q[_], A] = Fix[[R] =>> TreeF[Q, A, R]]

def leaf[Q[_], A](a: A): Tree[Q, A] = Fix(Leaf(a))
def node[Q[_], A, X](q: Q[X], next: X => Tree[Q, A]): Tree[Q, A] =
  Fix(Node(q, next))

def ask[Q[_], X](q: Q[X]): Tree[Q, X] = node(q, x => leaf(x))
```

In `Node(q, next)`, `next` has type `X => Tree[Q, A]` - the exact argument type of `flatMap` on `Tree[Q, X]`. Substituting each leaf `a` with `f(a)` while leaving `Node`s intact is a catamorphism:

![Binding the continuation to ask(q.muted) replaces the true leaf with Suppress and the false leaf with the next question, In DnD.](docs/figures/bind.svg)

```scala
extension [Q[_], A](tree: Tree[Q, A])
  def flatMap[B](f: A => Tree[Q, B]): Tree[Q, B] =
    val replace = Algebra[[R] =>> TreeF[Q, A, R], Tree[Q, B]] {
      case Leaf(a)       => f(a)
      case Node(q, next) => node(q, next)
    }
    scheme.cata(replace).apply(tree)

val rebuilt = ask(q.muted).flatMap(answer => build(afterMuted(answer)))
```

Substituting `ask(q)` into `flatMap` recovers `node(q, next)`:

```scala
ask(q).flatMap(next)
// node(q, x => leaf(x).flatMap(next))
// node(q, x => next(x))
```

Every tree is either a `leaf` or a lifted question followed by `flatMap`, with no `Functor` required on `Q`. That's the **free monad** (the same construction Rúnar Bjarnason derives from the Interpreter pattern in [*The Interpreter Pattern Revisited*](https://www.youtube.com/watch?v=hmX2s3pe_qk)).

### Reifying with `Free.liftK`

Cats provides `Free[Question, A]` (`Free.pure` for `leaf`, `Free.liftF` for `ask`). Passing `Free.liftK[Question]` into `decide` turns the tagless final encoding back into an initial `Free` program:

```scala
import cats.free.Free

type Program[A] = Free[Question, A]
val later: Question ~> Program = Free.liftK[Question]

val program: Program[Decision] = decide(later)
```

Expanding `interpret(later)` shows why:

```scala
// Leaf(a)       => Free.pure(a)
// Node(q, next) => Free.liftF(q).flatMap(next)
```

Comparing `decide` with `program.foldMap`:

```scala
def decide [F[_]: Monad](ask: Question ~> F): F[Decision]
def foldMap[F[_]: Monad](ask: Question ~> F): F[Decision]
```

They have the same signature and produce identical results across `Id`, `Writer`, and `WriterT[Vector, ...]`:

```scala
assert(program.foldMap(read) == decide(read))
assert(program.foldMap(explain(read)).run == (steps, decision))
assert(program.foldMap(explain(answers)).run == leaves)
```

![Interpret the rules directly with the reader, or defer the questions with Free.liftK and supply the reader to foldMap later. Both reach Suppress.](docs/figures/defer.svg)

### Unfolding directly into `Free`

If we build `Free[Question, Decision]` directly, we can drop `TreeF`, `Fix`, `interpret`, and `decide`. One step of splitting the rules returns `Right(decision)` when finished or lifts a question to produce `Left(nextSeed)`:

```scala
def step(remaining: Seed): Program[Either[Seed, Decision]] =
  remaining match
    case Nil => Free.pure(Right(None))
    case Rule(Nil, result) :: _ => Free.pure(Right(Some(result)))
    case Rule(first :: _, _) :: _ =>
      val groups = remaining.groupMap(_.steps.head)(r => r.copy(steps = r.steps.tail))
      val q = first.question
      Free.liftF(q).map(answer => Left(groups.getOrElse(Step(q, answer), Nil)))
```

`Seed => Program[Either[Seed, Decision]]` is the exact step function for `Monad.tailRecM`:

```scala
val notifications: Program[Decision] =
  Free.defer(Monad[Program].tailRecM(paths)(step))

assert(notifications.foldMap(read) == Some(false))
assert(notifications.foldMap(explain(answers)).run == leaves)
```

`Free.defer` delays even the root split until interpretation. Unlike the direct `cata`/`hylo` over `TreeF`, `Free.foldMap` trampolines via `tailRecM` and stays stack-safe for arbitrary depths.

In short: `hylo(select(read), grow)` gives a single-pass answer with no intermediate tree; unfolding directly into `Free` via `tailRecM` keeps a reusable program that we can interpret with `Id`, `IO`, `Writer`, or `WriterT` via `foldMap`.

## Epilogue. `Fix`, `Free`, and `Cofree`

Given a functor `F` describing a fork, the standard inductive definition of `Free` is the fixpoint of `Either[A, F[R]]`:

```scala
type FreeTree[F[_], A] = Fix[[R] =>> Either[A, F[R]]]
```

Our `Question` wasn't a functor - `Node(q, next)` paired `Q[X]` with `X => R`, supplying the covariant position to compose functions over without needing `Functor[Q]`.

Changing the sum (`Either[A, F[R]]`) to a product (`(A, F[R])`) gives `Cofree`, pairing an annotation `A` with every layer:

```scala
import cats.Eval

// Free     Either[A, F[R]]
// Cofree   (A, F[R])

case class Cofree[F[_], A](head: A, tail: Eval[F[Cofree[F, A]]])
```

Mathematically, `Free` takes the least fixed point and `Cofree` the greatest (potentially infinite, hence `Eval`). To annotate a finite decision tree with per-node summaries, however, we still need leaves - so the functor we annotate is the full `Either[Decision, Fork[R]]`, putting a summary alongside both forks and leaves.

[The bonus chapter](bonus/README.md) builds this annotated tree to track missing rules per subtree and apply incremental edits while sharing untouched branches.

## Running it

The runnable code generalizes `Step` and `Path` over `Q[_]` and `A`:

```scala
case class Step[Q[_], X](question: Q[X], answer: X)
case class Path[Q[_], A](steps: List[Step[Q, ?]], result: A)
type Rule = Path[Question, Boolean]

val checked = Policy.checked(paths)  // Either[Error, Free[Question, Option[Boolean]]]
checked.map(_.foldMap(read))        // Right(Some(false))
```

From the repository root with [Scala CLI](https://scala-cli.virtuslab.org/):

```sh
scala-cli run .                 # the Slack checks
scala-cli run . -- --tables     # render both tables, including the five disjoint rows
scala-cli run . -- --deep       # also exercise the finite tree machinery at depth 10,000
```

Code layout:
* [bonus/SlackPaths.scala](bonus/SlackPaths.scala) - the five rules, checks, and table export
* [src/Policy.scala](src/Policy.scala) - pairwise validation and `step` unfold
* [src/Decisions.scala](src/Decisions.scala) - `unfoldProgram` (shared with [Akinator](src/Akinator.scala) and [Sudoku](bonus/Sudoku.md)), tracing, tabulation, and path insertion
* [src/Schema.scala](src/Schema.scala), [src/Schemes.scala](src/Schemes.scala), [src/Tables.scala](src/Tables.scala) - HKD selectors, `Cofree` annotations / `Edit`, and Decisions4s export

`--deep` exercises `unfoldProgram` and the trampolined finite-branch schemes in the bonus chapter (the direct `cata`/`hylo` snippets in Acts II–III use the JVM call stack for strict monads like `Id`).

The [interactive explorer](docs/index.html) works offline. Regenerate the figures and embedded SVGs from the Scala traces with `scala-cli run . -- --traces | node docs/render.mjs`.

See [One more thing](bonus/README.md) for annotated trees, incremental edits, `para`/`apo`/`elgot`/`zygo`, Akinator, Titanic, and Sudoku, or [the Haskell port](haskell/README.md) for explicit finite branches alongside the earlier expression and tagless-final variants.

# Pushing on decision trees

Nearly ten years ago I ran into a diagram showing everything Slack has to check before deciding whether to send me a notification. I remember staring at it and thinking - well, this looks an awful lot like a decision tree!

Which, having watched Zainab Ali's talk on decision trees, got me thinking. Given some initial state or configuration, we should be able to *unfold* it into a tree (`ana`). And given a message and my notification settings, we should be able to *fold* that tree into an answer (`cata`).

If all I want to know is whether I'll get a notification, I should be able to *fuse* the unfold and the fold (`hylo`) and skip the intermediate tree altogether.

There, I've saved you the trouble of reading the rest of this README :)

And then I promptly forgot about it. Well, almost. The one bit I hadn't figured out was what on earth to use as the seed. I could write a bunch of nested `if`s, but then I'd have made all the decisions myself. What did I need the tree for?

## Before we start

I'm assuming you're reasonably comfortable with Scala 3 and Cats, and have seen these two excellent talks.

* Rob Norris, [Pure Functional Database Programming with Fixpoint Types](https://www.youtube.com/watch?v=rBmx9NsNSXM)
* Zainab Ali, [Exploring Decision Trees with Matryoshka](https://www.youtube.com/watch?v=TrPlVnoLxTI)

From Zainab I'm borrowing the idea of unfolding a tree and folding it back up. From Rob, the method of getting there. Start with something embarrassingly specific, abstract over the thing that changes and occasionally stop and look at the types. You might recognize one of them.

We'll be redefining types as we go.

## Act I. Should I get a notification?

Here's the diagram that started it all. I originally spotted it, of all places, in an article called [*Reducing Slack's memory footprint*](https://slack.engineering/reducing-slacks-memory-footprint/).

[![Slack’s flowchart for deciding whether to notify a user about a message, including muted channels, thread subscriptions, Do Not Disturb and notification preferences](https://d34u8crftukxnk.cloudfront.net/slackpress/prod/sites/7/0_PV_09olld6K1l8jQ.png)](https://d34u8crftukxnk.cloudfront.net/slackpress/prod/sites/7/0_PV_09olld6K1l8jQ.png)

I'm going to cheat a little and leave out threads, devices and a whole bunch of other things. Let's pick five paths through what's left. Each one ends in a single decision.

| Muted | DnD | Override | Channel preference | Direct message | Mentioned | Notify? |
|---|---|---|---|---|---|---|
| No | No | – | Mentions | Yes | – | Yes |
| No | No | – | Mentions | No | Yes | Yes |
| No | No | – | Everything | – | – | Yes |
| Yes | – | – | – | – | – | No |
| No | Yes | No | – | – | – | No |

Here's what I know about the world at the time the message arrives.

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

Take the last row. The channel isn't muted, I'm in Do Not Disturb and nobody's overridden it. Leave me alone.

![Follow No from Muted, Yes from In DnD and No from Override to Suppress.](docs/figures/path.svg)

How would I write down just that one rule?

### Follow the arrows

Each diamond in the picture has a bunch of arrows coming out of it. To describe a step along a path I need the diamond and the arrow I took.

In other words, `InDnD(true)` is one step. The last `No` in the picture answers the override question. The decision to suppress the notification comes *after* it.

```scala
enum Step:
  case Muted(value: Boolean)
  case InDnD(value: Boolean)
  case OverrideDnD(value: Boolean)
  case Channel(value: Preference)
  case DirectMessage(value: Boolean)
  case Mention(value: Boolean)

import Step.*

case class Rule(steps: Vector[Step], result: Boolean)

val dndPath = Rule(
  Vector(Muted(false), InDnD(true), OverrideDnD(false)),
  false
)
```

That last `false` is doing a very different job from the one immediately preceding it. Let's give it a name. And while we're at it, four of the five rows start with `Muted(false)`. I'd like to write that bit once.

```scala
val Send = true
val Suppress = false
val Root = Vector.empty[Step]

extension (prefix: Vector[Step])
  def ~(step: Step) = prefix :+ step
  def ~>(result: Boolean) = Rule(prefix, result)

val unmuted = Root ~ Muted(false)
val inDnD = unmuted ~ InDnD(true)

val mutedPath = Root ~ Muted(true) ~> Suppress
val dndPath   = inDnD ~ OverrideDnD(false) ~> Suppress
```

So far so good. Now try putting these two rules in the same tree.

### What's the type of `Muted`?

Both rules start at the same diamond. I'd like to ask *once* whether the channel is muted, then follow the appropriate arrow. I have a `Muted(true)` and a `Muted(false)`. Where's the question?

Well, `Muted.apply` is a perfectly good function from `Boolean` to `Step`. What I need is something I can give to the person who has the facts and get a `Boolean` **back**. And for `Channel` I'd better get a `Preference`.

```scala
enum Question[A]:
  case Muted         extends Question[Boolean]
  case InDnD         extends Question[Boolean]
  case OverrideDnD   extends Question[Boolean]
  case Channel       extends Question[Preference]
  case DirectMessage extends Question[Boolean]
  case Mention       extends Question[Boolean]

case class Step[A](question: Question[A], answer: A)

def read[A](q: Question[A], facts: Facts): A = q match
  case Question.Muted         => facts.muted
  case Question.InDnD         => facts.dnd
  case Question.OverrideDnD   => facts.overrideDnD
  case Question.Channel       => facts.preference
  case Question.DirectMessage => facts.directMessage
  case Question.Mention       => facts.mention
```

There's our GADT. `Step(Question.Channel, true)` won't compile. Great!

It also appears I've just written `Facts` three times.

### Haven't we met?

Suppose I put the questions in a record. I'd have a `muted: Question[Boolean]` where I used to have a `muted: Boolean`, a `preference: Question[Preference]` where I used to have a `preference: Preference`... You can probably tell where this is going.

```scala
case class Facts[F[_]](
    preference: F[Preference],
    muted: F[Boolean],
    dnd: F[Boolean],
    overrideDnD: F[Boolean],
    directMessage: F[Boolean],
    mention: F[Boolean]
)
```

Abstract over the thing that changes. Stick `Id` in that hole and we have the facts we started with. Stick `Question` in there and we have all the questions. This is *higher-kinded data* (HKD).

Hang on. All `Question.Muted` ever did in `read` was select the `muted` field. What if the question *was* the selector?

```scala
trait Question[A]:
  def extract[F[_]](facts: Facts[F]): F[A]

val muted = new Question[Boolean]:
  def extract[F[_]](facts: Facts[F]) = facts.muted

def reader[F[_]](facts: Facts[F]): Question ~> F =
  new (Question ~> F):
    def apply[A](q: Question[A]): F[A] = q.extract(facts)
```

Fix the record and the type of `read` falls right out. For any `A`, give me a `Question[A]` and I'll give you an `F[A]`. That's a natural transformation. We'll get rid of the remaining boilerplate in a bit. For now assume we've made one selector per field and called the resulting `Facts[Question]` record `q`.

### Five rules

Let's make `q.muted(false)` a path of length one. Now we can stick any two paths together. Grouping doesn't matter and sticking `Root` at either end changes nothing. That sounds suspiciously like a monoid. In fact it's just the one we already have for `Vector`.

```scala
import cats.Monoid
import cats.syntax.semigroup.*

type Prefix = Vector[Step[?]]
case class Rule(steps: Prefix, result: Boolean)

val Root: Prefix = Monoid[Prefix].empty

extension [A](question: Question[A])
  def apply(answer: A): Prefix = Vector(Step(question, answer))

extension (prefix: Prefix)
  def ~(suffix: Prefix): Prefix = prefix |+| suffix
  def ~(rule: Rule): Rule = rule.copy(steps = prefix ~ rule.steps)
  def ~>(result: Boolean): Rule = Rule(prefix, result)
```

Read `~` as “and then”. The `~>` on the right supplies the outcome. If you've used [scodec's `~>`](https://github.com/scodec/scodec/blob/v2.3.3/shared/src/main/scala/scodec/Codec.scala#L169-L177), the result comes from the right there too. Here we keep all the steps on the left. In a *type* like `Question ~> Id` it's still Cats' natural transformation.

```scala
import Preference.*

val unmuted      = Root ~ q.muted(false)
val inDnD        = unmuted ~ q.dnd(true)
val preference   = unmuted ~ q.dnd(false)
val mentionsOnly = preference ~ q.preference(Mentions)

val sendEverything = q.preference(Everything) ~> Send

val paths = Vector(
  Root         ~ q.muted(true) ~> Suppress,
  inDnD        ~ q.overrideDnD(false) ~> Suppress,
  preference   ~ sendEverything,
  mentionsOnly ~ q.directMessage(true) ~> Send,
  mentionsOnly ~ q.directMessage(false) ~ q.mention(true) ~> Send
)
```

Why the second `~`? I've already given `sendEverything` an answer. I'd like to reuse that rule anywhere I happen to arrive at the channel preferences. Prepending a path to a finished rule leaves its answer alone. That's a *left monoid action*. We'll get some mileage out of it shortly.

## Act II. Where's the tree?

Let's go back to our two rules. I'm looking at the `muted` diamond. If the answer is `true`, I'm done. If it's `false`, I have another question. What do I put at a node?

```scala
enum Tree:
  case Leaf(send: Boolean)
  case Node[X](question: Question[X], next: X => Tree)
```

The arrows are a function! I don't even have to know how many there are. Give me the answer to *this* question and I'll tell you where to go next.

There's a small problem. Follow `muted(false)`, `dnd(true)`, `overrideDnD(true)` in our five rules. Should I get a notification?

I have absolutely no idea. I haven't written that rule yet. Returning `false` would be making a decision on my behalf. I'd like a leaf to hold an `Option[Boolean]`. Or, come to think of it, whatever I please. And there's nothing particularly Slack-ish about the questions either.

![With DnD on, an override leads to an uncovered leaf, None. No override leads to a deliberate Some(false).](docs/figures/fork.svg)

```scala
enum Tree[Q[_], A]:
  case Leaf(value: A)
  case Node[Q[_], A, X](question: Q[X], next: X => Tree[Q, A])
      extends Tree[Q, A]
```

### Squint a little

Look at that second argument to `Node`.

```scala
X => Tree[Q, A]
```

Where have I seen this before?

```scala
def flatMap[A](f: X => Tree[Q, A]): Tree[Q, A]  // on Tree[Q, X]
```

Well, what would it mean to `flatMap` a tree? Replace every leaf with another tree!

```scala
import Tree.*

extension [Q[_], A](tree: Tree[Q, A])
  def flatMap[B](f: A => Tree[Q, B]): Tree[Q, B] = tree match
    case Leaf(a)       => f(a)
    case Node(q, next) => Node(q, x => next(x).flatMap(f))
```

What's the simplest tree I can build out of a question? Ask it and return whatever I get back.

```scala
def ask[Q[_], X](q: Q[X]): Tree[Q, X] = Node(q, x => Leaf(x))
```

And now for the fun bit. Substitute `ask(q)` into `flatMap`.

```scala
ask(q).flatMap(next)
// Node(q, x => Leaf(x).flatMap(next))
// Node(q, x => next(x))
```

That's our `Node(q, next)`! Every tree we can write is either a `pure` value or a lifted instruction followed by a `flatMap`. And we haven't asked for a single thing of `Q`.

![Before flatMap, asking Muted returns true or false. Afterwards the true leaf becomes Suppress and the false leaf becomes the next question, In DnD.](docs/figures/bind.svg)

At about this point a bell went off. Rúnar Bjarnason gets here by way of the Gang of Four in [*The Interpreter Pattern Revisited*](https://www.youtube.com/watch?v=hmX2s3pe_qk). I got here trying to find out why Slack was beeping at me.

We've just implemented a free monad.

```scala
import cats.free.Free

type Tree[Q[_], A] = Free[Q, A]
```

Cats represents the binds differently. We can happily throw away our implementation and use `Free.pure` and `Free.liftF(q).flatMap(next)` for the two cases.

### About that seed

I still don't have a tree.

Let's do this by hand. All five paths start with `muted`. Put the paths starting with `muted(true)` in one pile and those starting with `muted(false)` in another. Cross the first step off every path.

What's left in the first pile? A single rule with no more steps and an answer, `Suppress`. In the second pile I have four rules, all of which now start with `dnd`.

![The first step of the unfold (ana). Splitting the five rules at Muted leaves one finished rule on Yes and four suffixes starting with DnD on No.](docs/figures/split.svg)

Oh. I have exactly the same problem I started with, only smaller.

**The seed is the remaining rules.** The facts come in later, when we want to follow one particular path.

There's an assumption hiding in “all of which”. What if one rule wants to ask about `dnd` next and another wants to ask about `mention`? Both might be sensible business rules. They don't describe paths through the same ordered tree. I don't want the order in which I happened to write them to settle the matter.

Here's a handy way to check this. Lay two rules side by side and find the first step where they differ. They'd better be taking *different arrows out of the same diamond*. If one stops while the other keeps going, we've put both a leaf and a question in the same spot. If they finish together, their outcomes have to agree.

For five distinct rules that's ten pairs to check up front. In the runnable version, `Policy.checked` collapses identical rules, checks the pairs and makes sure each field appears at most once on a path. We're reading a fixed snapshot of the world.

### One layer at a time

I'd like to write the bit that splits the pile without having to write the recursion. Look at `Node` again. The only place the tree mentions itself is in the return type of `next`. What if, for the time being, I put the next pile there instead?

```scala
enum Layer[R]:
  case Done(result: Option[Boolean])
  case Ask[R, X](question: Question[X], next: X => R) extends Layer[R]

import Layer.*
type Seed = Vector[Rule]

def grow(remaining: Seed): Layer[Seed] =
  remaining.headOption match
    case None => Done(None)
    case Some(rule) => rule.steps.headOption match
      case None => Done(Some(rule.result))
      case Some(first) =>
        val groups = remaining.groupMap(_.steps.head)(r => r.copy(steps = r.steps.tail))
        val q = first.question
        Ask(q, answer => groups.getOrElse(Step(q, answer), Vector.empty))
```

I'm using `Step` as a map key here. For this to work, the questions and answers need stable equality and hash codes. We use the *same* selector from `q` everywhere and our answers are Booleans and enum cases. Two freshly allocated functions that happen to select the same field wouldn't do.

Those two `None`s are worth a second look. An empty **pile** means I took an arrow for which nobody wrote a rule. An empty **path** means I matched a rule all the way to the end.

I can now replace `R` with a tree, a pile of rules or, for that matter, the final answer. How do I go from one to the other?

```scala
def map[R, B](layer: Layer[R])(f: R => B): Layer[B] = layer match
  case Done(a)      => Done(a)
  case Ask(q, next) => Ask(q, next.andThen(f))
```

There's our `Functor`. Pay attention to that `andThen`. Composing two functions doesn't call either of them.

### Unfold the rules into a tree (`ana`)

Given a layer whose children are already trees, I know how to make a tree. We worked that one out a few paragraphs ago.

```scala
type Decision = Option[Boolean]
type T = Free[Question, Decision]

def embed(layer: Layer[T]): T = layer match
  case Done(a)      => Free.pure(a)
  case Ask(q, next) => Free.liftF(q).flatMap(next)

def ana(seed: Seed): T =
  embed(map(grow(seed))(ana))
```

Remember those two piles? `grow` splits the rules once. `ana` says “do the same thing with each pile”. That's an **unfold**, or *anamorphism*. `grow` is its coalgebra.

Thanks to `andThen` we've only had to split the first pile so far. The rest of the work is sitting in the continuation.

### Fold the tree into a decision (`cata`)

Give me the facts and I can tell you which arrow to follow. If you tell me the answer waiting at the end of that arrow, we're done.

```scala
def select(read: Question ~> Id)(layer: Layer[Decision]): Decision =
  layer match
    case Done(a)      => a
    case Ask(q, next) => next(read(q))
```

That's the algebra. To fold the tree, I need the other direction of `embed`. Cats' `foldStep` lets me look at a `Free` program one instruction at a time. The middle case handles a question lifted on its own, where the answer *is* the result.

```scala
def project(tree: T): Layer[T] =
  tree.foldStep[Layer[T]](
    a => Done(a),
    q => Ask(q, a => Free.pure(a)),
    [X] => (q: Question[X], next: X => T) => Ask(q, next)
  )

def cata(tree: T)(read: Question ~> Id): Decision =
  select(read)(map(project(tree))(child => cata(child)(read)))
```

And there's our **fold**, or *catamorphism* (`cata`). Where `grow` turned a pile of rules into one layer, `select(read)` takes one layer and gives me back a decision. It only calls `next` for the answer it got from `read`.

Let's try the last row of the table.

```scala
val facts = Facts[Id](Mentions, muted = false, dnd = true,
  overrideDnD = false, directMessage = false, mention = true)

val read = reader(facts)
val tree = ana(paths)
cata(tree)(read)  // Some(false)
```

I'm mentioned, but I'm in Do Not Disturb. We never even got around to asking about the mention.

![Fold (cata) with DnD on. Only the purple path is evaluated. Muted is false, DnD is true and override is false. The whole preference subtree is skipped.](docs/figures/trace.svg)

Try changing `mention`. Nothing happens. Now turn off DnD and try again.

<details>
<summary>Which questions do we ask this time?</summary>

![Fold (cata) with DnD off. The path goes through Mentions, skips the DM shortcut, and reaches Mentioned. Yes sends a notification.](docs/figures/mention.svg)

We finally got to `mention`! With `mention = true` we get `Some(true)`. Flip it to `false` and we get... `None`. Have another look at those five rules.

</details>

<details>
<summary>How do I walk the tree myself?</summary>

Open <a href="docs/index.html">docs/index.html</a> in a browser. On GitHub, use **Download raw file** on that page and open the downloaded HTML. Everything's in that one file.

**Replay** takes you back to the first question. **Next** follows one arrow and shows how many rules are left. Or just pick a leaf and see which facts would get you there.

</details>

### Fuse the unfold and the fold (`hylo`)

Do I actually have to build the tree?

Look at what `cata(ana(paths))(read)` does. As soon as `ana` wraps a layer in `Free`, `cata` takes it apart again. What if I just handed the layer straight to `select` after mapping the very same operation over the next pile?

```scala
def hylo(seed: Seed)(read: Question ~> Id): Decision =
  select(read)(map(grow(seed))(rest => hylo(rest)(read)))
```

We've just **fused the unfold and the fold**. Same `grow`, same `select(read)`. The pile of rules goes in, a decision comes out, and we never build the `Free` in between.

That's a *hylomorphism*. There's my `hylo`. Took me long enough :)

![Unfold (ana) turns the rules into a tree. Fold (cata) uses the facts to reach Suppress. Fusing the two (hylo) reaches Suppress directly from the same rules and facts.](docs/figures/fusion.svg)

In the runnable version [Droste](https://github.com/higherkindness/droste) supplies all three recursions. We abstract over the question family and the type of the result, wrap `grow` and `select` in `Coalgebra` and `Algebra` and give Droste the `Embed` and `Project` instances above. Here are the three calls, with the types filled in.

```scala
val build: Seed => T      = scheme.ana(grow)
val fold: T => Decision   = scheme.cata(select(read))
val run: Seed => Decision = scheme.hylo(select(read), grow)

assert(fold(build(paths)) == run(paths))
```

Both versions ask just one question on a muted channel. That's the doing of `next.andThen`. We already had that before we fused anything.

One wrinkle. Holding on to the result of `ana` keeps the first split, but a function doesn't memoize its result. Follow the same arrow twice and we'll split the next pile twice. For six fields I can live with that.

## Act III. Why didn't I get a notification?

I did go to all that trouble to get a `Free`, though. Can I do anything useful with it?

```scala
tree.foldMap(reader(facts))  // Some(false)
```

Well, yes. I wrote out the `cata` to see how it fuses with `ana`. When I already have a program to run, Cats gives me a stack-safe interpreter. And now I get to choose what to interpret the questions *into*. So far I've used `Id`. What would I have to change to get a log of the questions and answers?

```scala
import cats.data.Writer

type Trace[A] = Writer[Vector[Step[?]], A]

def explain(read: Question ~> Id): Question ~> Trace =
  new (Question ~> Trace):
    def apply[A](q: Question[A]): Trace[A] =
      val answer = read(q)
      Writer(Vector[Step[?]](Step(q, answer)), answer)

val (steps, decision) = tree.foldMap(explain(read)).run
// Vector(Step(muted,false), Step(dnd,true), Step(overrideDnD,false))
// Some(false)
```

Wait a minute.

```scala
assert(decision.map(b => Rule(steps, b)) == Some(inDnD ~ q.overrideDnD(false) ~> Suppress))
```

For a covered path, the output of my interpreter gives me back the very rule I gave the tree builder! Even the monoid `Writer` used to put the log together is the one we used to compose the path.

If looking up a setting requires a trip to the database, I can put the lookups in a `Facts[IO]` and pass `reader(lookups)` to `foldMap`. Same tree. A muted channel still only runs the lookup for `muted`.

### Can I have *all* my rules back?

A trace gives me one path. I'd like to see the arrows I didn't follow as well. There's a slight snag with `X => Tree`. What values of `X` do I pass in?

```scala
case class Finite[A](values: Vector[A])

val booleans = Finite(Vector(true, false))
val preferences = Finite(Preference.values.toVector)
```

Given a `Facts[Finite]`, our old friend `reader` would give me a `Question ~> Finite`. Peel off the wrapper and I have a `Question ~> Vector`. What happens if I pass *that* to `foldMap`?

```scala
val domain = reader(Facts[Finite](preferences, booleans, booleans, booleans, booleans, booleans))

val answers = new (Question ~> Vector):
  def apply[A](q: Question[A]): Vector[A] = domain(q).values

tree.foldMap(answers)
// Vector(Some(false), None, Some(false), Some(true), Some(true), Some(true), None)
```

Well, I got all the decisions. I've also lost the paths leading up to them. If only I had an interpreter that kept a log of the answers...

`Writer[Log, A]` is `WriterT[Id, Log, A]`. Abstract over the thing that changes.

```scala
import cats.Functor
import cats.data.WriterT
import cats.syntax.functor.*

type Log = Vector[Step[?]]
type Traced[F[_]] = [A] =>> WriterT[F, Log, A]

def explain[F[_]: Functor](ask: Question ~> F): Question ~> Traced[F] =
  new (Question ~> Traced[F]):
    def apply[A](q: Question[A]): Traced[F][A] =
      WriterT(ask(q).map(a => (Vector[Step[?]](Step(q, a)), a)))
```

The `[A] =>>` is Scala 3's type lambda. With `F` fixed, we still need a type constructor that takes the answer type `A`. Put `Id` back in and we're exactly where we started. Put `Vector` in and we get a separate log for every possible way through the tree.

```scala
val leaves = tree.foldMap(explain(answers)).run
val covered = leaves.collect { case (steps, Some(b)) => Rule(steps, b) }

assert(leaves.size == 7)
assert(covered.toSet == paths.toSet)
```

Five rules, seven leaves. One of the two holes is the DnD override we ran into earlier. The other is a message in a mentions-only channel that isn't a DM and doesn't mention me, with mute and DnD both off.

![All seven traces, including both dashed No rule leaves. The DnD override covers eight possible inputs and an unmentioned non-DM accounts for two.](docs/figures/leaves.svg)

The first hole accounts for eight possible snapshots of `Facts`. I still have two choices each for `preference`, `directMessage` and `mention`. The second accounts for two, since nobody asked about `overrideDnD`. Ten out of 64.

Remember `sendEverything`?

```scala
val overridePath = inDnD ~ q.overrideDnD(true) ~ sendEverything
val revised = paths :+ overridePath
```

That fills in four of the eight. I still have two holes! One of them just moved down a level to `preference(Mentions)`.

![The sixth rule replaces the override hole with a Preference question. Everything now sends, while Mentions still has no rule.](docs/figures/override.svg)

In the explorer, set **Muted** to No, both DnD fields to Yes and **Preference** to Everything. Toggle **Add the sixth rule**. We just went from `None` to `Some(true)` without touching the other side of the tree.

### Those dashes in the table

Go back to the first row of the table. What's the dash under “Override” supposed to mean?

I don't care. Any value will do. I have a *test* for each field, which either checks for a particular value or accepts anything. Where have I seen a record with exactly these fields?

```scala
Facts[Id]         // a snapshot
Facts[Question]   // a selector for each field
Facts[Finite]     // the possible answers
Facts[UnaryTest]  // one row's input tests
```

As it happens, that's exactly how [Decisions4s](https://business4s.org/decisions4s/docs/) models the inputs to a decision table. And it can take care of that bit of boilerplate I conveniently glossed over earlier.

Add `derives HKD` to `Facts`. Now `construct` hands us a typed field selector for every field. Wrap each one once, so paths referring to the same question share a single selector. Our little `Schema` does this for any such record. In the Scala example I call the resulting question type `Fact`.

```scala
val schema = new Schema[Facts]
export schema.{Question as Fact, questions as q, reader, fields}

given (Fact ~> Finite) =
  reader(HKD.gatherGivens[Facts, Finite])
```

`gatherGivens` fills in the record from a `Finite[Boolean]` and a `Finite[Preference]`. The latter is derived from the singleton cases of the enum.

Take our DnD rule again. If I were doing this by hand I'd write

```scala
val any = HKD[Facts].pure[UnaryTest]([A] => () => it.catchAll[A])
val dndRow = any.copy(muted = it.isFalse, dnd = it.isTrue, overrideDnD = it.isFalse)
```

For each covered path, `fields` builds just such a `Facts[UnaryTest]`. A step becomes an equality test, an absent question becomes `it.catchAll` and the leaf supplies the output. Two distinct covered paths must have parted company at some question, so no snapshot can match both rows. That's precisely the *at most one* requirement of `HitPolicy.Single`. A hole matches no row.

```scala
val table = decisionTable(covered)
table.evaluateSingle(facts).output.map(_.map(_.decision))  // Right(Some(false))
```

We can check this for all 64 inputs. Of course, if all I'd wanted was a decision table I could have turned the five rules into one directly. Going the long way round gave me something the dashes couldn't tell me. I now know *in what order* to ask the questions, when to stop, and which answers got me there.

And I finally know what to use as the seed.

## Running it

Once `Tree` takes a `Q` and an `A`, there's no reason to hardcode Slack into the steps and rules either. Here's how the earlier examples line up with the runnable code, where the selectors are called `Fact`.

```scala
case class Step[Q[_], X](question: Q[X], answer: X)
case class Path[Q[_], A](steps: Vector[Step[Q, ?]], result: A)
type Rule = Path[Fact, Boolean]

val policy = Policy.checked(paths)  // Either[Error, Policy[Fact, Boolean]]
policy.map(_.decide(read))         // Right(Some(false))
```

Run these from the repository root with [Scala CLI](https://scala-cli.virtuslab.org/).

```sh
scala-cli run .                 # the Slack checks
scala-cli run . -- --tables     # render the five rows as Markdown
scala-cli run . -- --deep       # also exercise the finite tree machinery at depth 10,000
```

Start with [the five rules](src/Slack.scala) and [the unfold and fold](src/Policy.scala). The [selectors](src/Schema.scala), [tracing and tabulation](src/Decisions.scala) and [table export](src/Tables.scala) are shared. The code keeps only the final versions of the types.

The [interactive tree](docs/index.html) runs offline. To regenerate the figures and both trees from the Scala traces, run `scala-cli run . -- --traces | node docs/render.mjs`.

[One more rule](bonus/README.md) looks at editing an already annotated tree and reusing untouched subtrees. There's also a [Haskell version](haskell/README.md).

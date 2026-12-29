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

### Haven't we met?

Suppose I have the `Facts` for a particular message, but I won't let you see them. I'll answer any of the six questions, though. Have you lost any information?

```scala
// On my side
val original = Facts(preference = Preference.Mentions, dnd = true)
def answer[A](q: Question[A]): A = read(q, original)

// On your side
val copy = Facts(
  preference    = answer(Question.Channel),
  muted         = answer(Question.Muted),
  dnd           = answer(Question.InDnD),
  overrideDnD   = answer(Question.OverrideDnD),
  directMessage = answer(Question.DirectMessage),
  mention       = answer(Question.Mention)
)

assert(copy == original)
```

Well, that was a fairly lousy attempt at hiding my notification settings :)

Look at the right-hand side of each assignment. What happens if we take away the calls to `answer`?

| Field | Before asking | After asking |
|---|---|---|
| `preference` | `Question.Channel` | `Preference.Mentions` |
| `muted` | `Question.Muted` | `false` |
| `dnd` | `Question.InDnD` | `true` |

I'd still like to use that very same constructor. Only now the `preference` field has to hold a `Question[Preference]` where it used to hold a `Preference`. And `muted` has to hold a `Question[Boolean]` where it used to hold a `Boolean`. And so on.

The six fields are the same. What's changing is what we put around each field's type. Let's abstract over that.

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

Stick Cats' `Id` in there and we have the facts we started with. Stick `Question` in there and we can finally do this.

```scala
val q = Facts[Question](
  preference    = Question.Channel,
  muted         = Question.Muted,
  dnd           = Question.InDnD,
  overrideDnD   = Question.OverrideDnD,
  directMessage = Question.DirectMessage,
  mention       = Question.Mention
)
```

This is *higher-kinded data* (HKD). We can use the same record for the questions and their answers.

Hang on, though. I've just paired `Question.Channel` with `preference` again. Didn't I already do that in the pattern match in `read`?

```scala
case Question.Channel => facts.preference
```

All `Question.Channel` does is pick a field out of `Facts`. What if the question *was* the field selector?

```scala
trait Question[A]:
  def extract[F[_]](facts: Facts[F]): F[A]

val channel = new Question[Preference]:
  def extract[F[_]](facts: Facts[F]) = facts.preference

val muted = new Question[Boolean]:
  def extract[F[_]](facts: Facts[F]) = facts.muted

def reader[F[_]](facts: Facts[F]): Question ~> F =
  new (Question ~> F):
    def apply[A](q: Question[A]): F[A] = q.extract(facts)
```

The pattern match is gone. Give `reader` a particular `Facts[Id]` and we're back to the little `answer` function we started with. For any `A`, give me a `Question[A]` and I'll give you an `A`. Generalize `Id` to `F` and I'll give you an `F[A]`. That's our natural transformation, `Question ~> F`.

For now assume we've filled in `q` with these selectors. We'll get rid of the remaining boilerplate later.

```scala
val facts = Facts[Id](Preference.Mentions, false, true, false, false, false)
val answer = reader(facts)

assert(answer(q.preference) == facts.preference)
assert(answer(q.muted)      == facts.muted)
```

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

I have absolutely no idea. I haven't written that rule yet. Returning `false` would be making a decision on my behalf.

![With DnD on, an override leads to an uncovered leaf, None. No override leads to a deliberate Some(false).](docs/figures/fork.svg)

I could change `Leaf` to hold an `Option[Boolean]`. But why does the tree care what I put in a leaf? Let's do what Rob does and abstract over the thing that changes.

```scala
enum Tree[A]:
  case Leaf(value: A)
  case Node[A, X](question: Question[X], next: X => Tree[A]) extends Tree[A]

val suppress: Tree[Option[Boolean]] = Tree.Leaf(Some(false))
val missing:  Tree[Option[Boolean]] = Tree.Leaf(None)
```

There are two types in `Node` now. `X` is the answer to *this question*. `A` is the result of *the whole tree*. Ask about the channel preference and `X` is a `Preference`. Ask whether I'm muted and it's a `Boolean`. Either way I'm still waiting for an `Option[Boolean]` at the end.

What else does `Tree` know about Slack?

Well, `Question[X]` knows how to pick a field out of my notification settings. Does `Node` ever do that? All it cares about is that whatever I get back from the question is something I can pass to `next`. So let's keep the `X` and abstract over `Question`.

```scala
enum Tree[Q[_], A]:
  case Leaf(value: A)
  case Node[Q[_], A, X](question: Q[X], next: X => Tree[Q, A])
      extends Tree[Q, A]

type Notifications = Tree[Question, Option[Boolean]]
```

### Where's the recursion?

There's one more thing we can abstract over. It's a little easier to see if we actually try to build the tree.

Let's do this by hand. All five paths start with `muted`. Put the paths starting with `muted(true)` in one pile and those starting with `muted(false)` in another. Cross the first step off every path.

What's left in the first pile? A single rule with no more steps and an answer, `Suppress`. In the second pile I have four rules, all of which now start with `dnd`.

![The first step of the unfold (ana). Splitting the five rules at Muted leaves one finished rule on Yes and four suffixes starting with DnD on No.](docs/figures/split.svg)

Oh. I have exactly the same problem I started with, only smaller.

**The seed is the remaining rules.** The facts come in later, when we want to follow one particular path.

<details>
<summary>What if two rules disagree about the next question?</summary>

What if one rule wants to ask about `dnd` next and another wants to ask about `mention`? Both might be sensible business rules. They don't describe paths through the same ordered tree. I don't want the order in which I happened to write them to settle the matter.

Here's a handy way to check this. Lay two rules side by side and find the first step where they differ. They'd better be taking *different arrows out of the same diamond*. If one stops while the other keeps going, we've put both a leaf and a question in the same spot. If they finish together, their outcomes have to agree.

For five distinct rules that's ten pairs to check up front. In the runnable version, `Policy.checked` collapses identical rules, checks the pairs and makes sure each field appears at most once on a path. We're reading a fixed snapshot of the world.

</details>

I'd like to write just the bit that splits the pile. Let's try it for `muted`.

```scala
type Seed = Vector[Rule]

def afterMuted(answer: Boolean): Seed =
  paths.collect {
    case Rule(head +: rest, result) if head == Step(q.muted, answer) =>
      Rule(rest, result)
  }

assert(afterMuted(false).size == 4)
```

Can I stick `afterMuted` in `Node(q.muted, afterMuted)`?

```scala
// required: Boolean => Tree[Question, Option[Boolean]]
// found:    Boolean => Vector[Rule]
```

Didn't we just give `Tree` a type parameter for this? Try `Tree[Question, Vector[Rule]]`. That puts the rules in the *leaves*. I'm still on the hook for a tree after every answer!

This is the bit I remember from Rob's talk. In his [`Prof` to `ProfF` example](https://github.com/tpolecat/cofree/blob/afe11f23ab5d11b94c180347b47ddfd3c59b6c85/tut/slides.html#L243-L255) the recursive occurrence was in `students: List[Prof]`. He put a type parameter there instead. Ours is hiding in the return type of `next`.

```scala
// next: X => Tree[Q, A]
// next: X => R

enum TreeF[Q[_], A, R]:
  case Leaf(value: A)
  case Node[Q[_], A, R, X](question: Q[X], next: X => R)
      extends TreeF[Q, A, R]
```

There's no `TreeF` inside `next` anymore. I can finally describe the first fork and stop there.

```scala
type Decision = Option[Boolean]
type NotificationF[R] = TreeF[Question, Decision, R]

val first: NotificationF[Seed] = TreeF.Node(q.muted, afterMuted)
```

### Can I have my tree back?

If I can put anything I like in `R`, presumably I can put the tree itself back in there?

```scala
type Notifications = NotificationF[Notifications]  // illegal cyclic type reference
```

Ah. Scala won't let me write a recursive type alias. It will, however, let me write a recursive *class*.

```scala
case class Notifications(unfix: NotificationF[Notifications])
```

And what's Slack doing in there? One more time...

```scala
case class Fix[F[_]](unfix: F[Fix[F]])

type Notifications = Fix[NotificationF]
```

Expand `unfix` for a `Fix[NotificationF]` and you get `NotificationF[Fix[NotificationF]]`. In other words, `next` returns another `Notifications`. There's our recursive tree again.

### Unfold the rules into a tree (`ana`)

Let's generalize `afterMuted` to whichever question comes next. A pile of rules goes in. Out comes either a leaf or a question whose answers give us smaller piles. That's our *coalgebra*.

```scala
import TreeF.*
import higherkindness.droste.{Algebra, Coalgebra, scheme}

// The rules have been checked. All paths here agree on the next question, if any.
val grow = Coalgebra[NotificationF, Seed] { remaining =>
  remaining.headOption match
    case None => Leaf(None)
    case Some(rule) => rule.steps.headOption match
      case None => Leaf(Some(rule.result))
      case Some(first) =>
        val groups = remaining.groupMap(_.steps.head)(r => r.copy(steps = r.steps.tail))
        val q = first.question
        Node(q, answer => groups.getOrElse(Step(q, answer), Vector.empty))
}
```

I'm using `Step` as a map key here. For this to work, the questions and answers need stable equality and hash codes. We use the *same* selector from `q` everywhere and our answers are Booleans and enum cases. Two freshly allocated functions that happen to select the same field wouldn't do.

Those two `None`s are worth a second look. An empty **pile** means I took an arrow for which nobody wrote a rule. An empty **path** means I matched a rule all the way to the end.

I'd like to take each of those smaller piles and do the same thing again. How do I apply a function to whatever's sitting in `R`? Well, there's only one place it can be.

```scala
given [Q[_], A]: cats.Functor[[R] =>> TreeF[Q, A, R]] with
  def map[R, B](t: TreeF[Q, A, R])(f: R => B): TreeF[Q, A, B] = t match
    case Leaf(a)       => Leaf(a)
    case Node(q, next) => Node(q, next.andThen(f))
```

The `[R] =>>` is a Scala 3 type lambda. Hold `Q` and `A` fixed and leave just the recursive position open. Neither the question nor the result has any bearing on how we implement `map`, so this works for any `Q` and `A`, including our `NotificationF`.

There's our `Functor`. And we're done! [Droste](https://github.com/higherkindness/droste) already has the standard **unfold**, or *anamorphism* (`ana`). Let's use its `Fix` in place of the one we just wrote.

```scala
import higherkindness.droste.data.Fix

val build: Seed => Fix[NotificationF] = scheme.ana(grow)
val fixed = build(paths)
```

Remember those two piles? `grow` splits the rules once. `ana` says “do the same thing with each pile” and wraps the result in `Fix`. And thanks to `next.andThen` we've only split the first pile so far. Composing two functions doesn't call either of them.

### Fold the tree into a decision (`cata`)

Now, am I getting a notification?

Suppose I'm at `muted`. If you give me the facts I can tell you which arrow to follow. And if that arrow already gives me a `Decision`, I'm done. What would it take to make `next` a `Boolean => Decision`?

```scala
def select(read: Question ~> Id) = Algebra[NotificationF, Decision] {
  case Leaf(a)       => a
  case Node(q, next) => next(read(q))
}
```

Remember the `R` we pulled out of `next`? Look at what happens to that one arrow as we go.

| At the `muted` fork | Type of `next` |
|---|---|
| Split the rules | `Boolean => Seed` |
| Unfold into a tree | `Boolean => Fix[NotificationF]` |
| Fold into a decision | `Boolean => Decision` |

That last row is the interesting one. Given a function from a tree to a decision, our `map` will happily compose it with `next`. Now I can pass the answer to `next` and get a decision back. And at a leaf I already have one.

That's our *algebra*. Droste supplies the recursion again, this time with a **fold**, or *catamorphism* (`cata`).

Let's try the DnD example.

```scala
val facts = Facts[Id](Mentions, muted = false, dnd = true,
  overrideDnD = false, directMessage = false, mention = true)

val read = reader(facts)
val fold: Fix[NotificationF] => Decision = scheme.cata(select(read))
fold(fixed)  // Some(false)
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

Look at `fold(build(paths))`. As soon as the unfold wraps a step in `Fix`, the fold unwraps it. What if we just handed the output of `grow` to `select(read)`, recursively doing the same thing with the remaining rules?

```scala
val run: Seed => Decision = scheme.hylo(select(read), grow)

assert(run(paths) == fold(build(paths)))
```

We've just **fused the unfold and the fold**. Same `grow`, same `select(read)`. The pile of rules goes in, a decision comes out, and we never build a tree in between.

That's a *hylomorphism*. There's my `hylo`. Took me long enough :)

![Unfold the rules into Fix with ana and fold with cata, or fuse the two with hylo. Both suppress the DnD notification.](docs/figures/fusion.svg)

Both versions ask just one question on a muted channel. That's the doing of `next.andThen`. We already had that before we fused anything.

One wrinkle. Holding on to the result of `ana` keeps the first split, but a function doesn't memoize its result. Follow the same arrow twice and we'll split the next pile twice. For six fields I can live with that.

## Act III. Why didn't I get a notification?

I got `Some(false)`. Was I muted? Was it Do Not Disturb? Did Slack get as far as checking whether I was mentioned?

I knew the answer a minute ago, when I was following the arrows. Let's write down each question and the answer I gave it.

```scala
import cats.data.Writer

type Trace[A] = Writer[Vector[Step[?]], A]

def explain(read: Question ~> Id): Question ~> Trace =
  new (Question ~> Trace):
    def apply[A](q: Question[A]): Trace[A] =
      val answer = read(q)
      Writer(Vector[Step[?]](Step(q, answer)), answer)
```

Can I pass `explain(read)` to `select`?

```scala
// required: Question ~> Id
// found:    Question ~> Trace
```

Ah. At a `Node`, `read(q)` used to give me an `X`. Now I've got a `Trace[X]`. And if I want to keep the log from the rest of the tree, `next` will have to return a `Trace[Decision]` as well.

```scala
def traced(ask: Question ~> Trace) = Algebra[NotificationF, Trace[Decision]] {
  case Leaf(a)       => Writer.value(a)
  case Node(q, next) => ask(q).flatMap(next)
}
```

What did I actually use of `Writer` here? I didn't even look at the log! I need to put a value in a `Trace` and I need `flatMap`. Abstract over the thing that changes.

```scala
import cats.Monad

def interpret[F[_]: Monad](ask: Question ~> F) = Algebra[NotificationF, F[Decision]] {
  case Leaf(a)       => Monad[F].pure(a)
  case Node(q, next) => Monad[F].flatMap(ask(q))(next)
}
```

Put `Id` back in. `pure(a)` is just `a` and `flatMap(ask(q))(next)` is `next(ask(q))`. There's our `select` again.

What happens to `hylo`? Absolutely nothing. The result of our fold happens to be an `F[Decision]`. We can still fuse it with the very same unfold.

```scala
def decide[F[_]: Monad](ask: Question ~> F): F[Decision] =
  scheme.hylo(interpret(ask), grow).apply(paths)

assert(decide(read) == Some(false))
val (steps, decision) = decide(explain(read)).run
// muted(false), dnd(true), overrideDnD(false)
// Some(false)
```

![The same DnD path interpreted with Id returns Suppress. Writer also keeps the three steps that produced it.](docs/figures/explain.svg)

Wait a minute.

```scala
assert(decision.map(b => Rule(steps, b)) == Some(inDnD ~ q.overrideDnD(false) ~> Suppress))
```

For a covered path, the output of my interpreter gives me back the very rule I gave the tree builder! Even the monoid `Writer` used to put the log together is the one we used to compose the path.

If looking up a setting requires a trip to the database, I can put the lookups in a `Facts[IO]` and call `decide(reader(lookups))` to get an `IO[Decision]`. A muted channel still only runs the lookup for `muted`.

### Can I have *all* my rules back?

A trace gives me one path. I'd like to see the arrows I didn't follow as well. There's a slight snag with `X => Tree`. What values of `X` do I pass in?

```scala
case class Finite[A](values: Vector[A])

val booleans = Finite(Vector(true, false))
val preferences = Finite(Preference.values.toVector)
```

Given a `Facts[Finite]`, our old friend `reader` would give me a `Question ~> Finite`. Peel off the wrapper and I have a `Question ~> Vector`. What happens if I pass *that* to `decide`?

```scala
val domain = reader(Facts[Finite](preferences, booleans, booleans, booleans, booleans, booleans))

val answers = new (Question ~> Vector):
  def apply[A](q: Question[A]): Vector[A] = domain(q).values

decide(answers)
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

Put `Id` back in and we're exactly where we started. Put `Vector` in and we get a separate log for every possible way through the tree.

```scala
val leaves = decide(explain(answers)).run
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

Remember how you reconstructed my notification settings by asking me all six questions? That's exactly what `fields` does. Give it a way to answer each question and it fills in the record.

```scala
assert(fields(reader(facts)) == facts)
```

This time I'd like the answer to each question to be a test. Take our DnD rule again. If I were doing this by hand I'd write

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

## Act IV. Wait a minute...

Have another look at the signature we ended up with.

```scala
def decide[F[_]: Monad](ask: Question ~> F): F[Decision]
```

I can give you this method and you can run my entire notification policy just by telling me how to answer a question in some `F`. As far as you're concerned, I might have implemented the whole thing with a bunch of nested `if`s. (I didn't. You were there.)

Isn't this already a **tagless final** encoding of our program?

And if this is the final encoding, what's the *initial* one?

So far, when I asked whether I was muted, you gave me an answer. What if you gave me back the question itself, together with what to do once I have the answer?

### Squint a little

I think we've written this already.

```scala
type Tree[Q[_], A] = Fix[[R] =>> TreeF[Q, A, R]]

def leaf[Q[_], A](a: A): Tree[Q, A] = Fix(Leaf(a))
def node[Q[_], A, X](q: Q[X], next: X => Tree[Q, A]): Tree[Q, A] =
  Fix(Node(q, next))

def ask[Q[_], X](q: Q[X]): Tree[Q, X] = node(q, x => leaf(x))
```

`ask(q.muted)` is a fairly boring tree. Ask whether I'm muted and return the answer. How do I attach the rest of the policy to it? Have another look at the type of `next`.

```scala
X => Tree[Q, A]
```

Where have I seen this before?

```scala
def flatMap[A](f: X => Tree[Q, A]): Tree[Q, A]  // on Tree[Q, X]
```

Replace the `true` leaf with the decision to suppress the notification and the `false` leaf with the whole subtree starting at `dnd`.

![Binding the continuation to ask(q.muted) replaces the true leaf with Suppress and the false leaf with the next question, In DnD.](docs/figures/bind.svg)

We've already folded a tree into a decision. Can I fold it into *another tree*?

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

That's it! The fold has already arranged for `next` to give me a `Tree[Q, B]`. All I do at a node is put it back together. At a leaf, `f` tells me what to put there instead.

And now for the fun bit. Substitute `ask(q)` into `flatMap`.

```scala
ask(q).flatMap(next)
// node(q, x => leaf(x).flatMap(next))
// node(q, x => next(x))
```

That's our `node(q, next)`! Every tree is either a pure value or a lifted question followed by a `flatMap`. And we haven't asked for a single thing of `Q`.

At about this point a bell went off. Rúnar Bjarnason gets here by way of the Gang of Four in [*The Interpreter Pattern Revisited*](https://www.youtube.com/watch?v=hmX2s3pe_qk). I got here trying to find out why Slack was beeping at me.

We've just rediscovered the **free monad**.

### One more interpreter

Cats already has `Free[Question, A]`, with `Free.pure` for `leaf` and `Free.liftF` for `ask`. And `Free.liftK` lifts each question into a program. Can I pass *that* to `decide`?

```scala
import cats.free.Free

type Program[A] = Free[Question, A]
val later: Question ~> Program = Free.liftK[Question]

val program: Program[Decision] = decide(later)
```

I particularly like what happened here. We went to all this trouble to get rid of the intermediate tree and then asked `hylo` to build us a program! Expand the two cases of `interpret(later)` and you'll see why.

```scala
// Leaf(a)       => Free.pure(a)
// Node(q, next) => Free.liftF(q).flatMap(next)
```

There's our initial encoding. Now look at the signature of `foldMap` on `program`, with the type parameters filled in.

```scala
def decide [F[_]: Monad](ask: Question ~> F): F[Decision]
def foldMap[F[_]: Monad](ask: Question ~> F): F[Decision]
```

Oh, for crying out loud. I've implemented `foldMap` as well!

Let's check. We went from the final encoding to the initial one with `decide(later)`. Going back should give us the same decision, the same explanation, even the same seven paths.

```scala
assert(program.foldMap(read) == decide(read))
assert(program.foldMap(explain(read)).run == (steps, decision))
assert(program.foldMap(explain(answers)).run == leaves)
```

![Interpret the rules directly with the reader, or defer the questions with Free.liftK and supply the reader to foldMap later. Both reach Suppress.](docs/figures/defer.svg)

### How much of this can I delete?

Quite a bit, as it happens. If I start with a `Free[Question, Decision]`, I can get rid of `interpret`, `decide` and my implementation of `flatMap`. I'm left with one small problem. How do I get from my five rules to a `Free` without using `decide` to build it?

Remember the two piles? All I need from `grow` is one step. Either I'm done with a `Decision`, or I ask a question and get a smaller pile. Let's use `Right` for “done” and `Left` for “keep going”.

```scala
def step(remaining: Seed): Program[Either[Seed, Decision]] =
  remaining.headOption match
    case None => Free.pure(Right(None))
    case Some(rule) => rule.steps.headOption match
      case None => Free.pure(Right(Some(rule.result)))
      case Some(first) =>
        val groups = remaining.groupMap(_.steps.head)(r => r.copy(steps = r.steps.tail))
        val q = first.question
        Free.liftF(q).map(answer => Left(groups.getOrElse(Step(q, answer), Vector.empty)))
```

`Seed => Program[Either[Seed, Decision]]`. I know this one too. It's the argument to `tailRecM`.

```scala
val notifications: Program[Decision] =
  Free.defer(Monad[Program].tailRecM(paths)(step))

assert(notifications.foldMap(read) == Some(false))
assert(notifications.foldMap(explain(answers)).run == leaves)
```

`Free.defer` puts off even the first split until we run the program. The next pile still depends on the answer to the current question. We never have to enumerate all the arrows just to find out that I'm muted.

So where did `hylo` go? If all I want is an answer, `hylo(select(read), grow)` gets me there in one go. In the runnable version I chose to keep the program so I can run it again with a different interpreter. Cats takes care of the unfold with `tailRecM` and the fold with `foldMap`. All I had to supply was the bit that splits the pile and a way to answer the questions.

## Epilogue. What happened to `Fix`?

Take a functor `F` describing a fork in a tree. If I can either return an `A` or give you another fork, one layer looks like `Either[A, F[R]]`. Put the recursion back in and we get the usual inductive definition of `Free`.

```scala
type FreeTree[F[_], A] = Fix[[R] =>> Either[A, F[R]]]
```

But our `Question` wasn't a functor! Have a look at `Node(q, next)`. We kept a `Q[X]` together with an `X => R` for some `X`, which gave us somewhere to compose a function. That's the functor in our tree. We never had to map over a question.

What if I want an `A` **and** a layer? Say I want to keep the result of a fold at every node.

```scala
import cats.Eval

// Free     Either[A, F[R]]
// Cofree   (A, F[R])

case class Cofree[F[_], A](head: A, tail: Eval[F[Cofree[F, A]]])
```

The sum becomes a product. The fixed points are dual too. In the usual mathematical definitions, `Free` takes the least fixed point and `Cofree` the greatest, so a `Cofree` can keep going forever. Cats suspends the tail in `Eval`.

There's a catch if we want to annotate *our* tree. A fork always has children. Where do we stop? We need to keep the decision at the leaves, so the layer we're annotating is the **whole** `Either[Decision, Fork[R]]`. Our summary sits alongside it, even at a leaf with no rule.

Remember the sixth rule? I'd like to know how many holes are left under each question without having to count them all over again. That's where [the bonus chapter](bonus/README.md) picks up.

## Running it

Once `Tree` takes a `Q` and an `A`, there's no reason to hardcode Slack into the steps and rules either. Here's how the earlier examples line up with the runnable code, where the selectors are called `Fact`.

```scala
case class Step[Q[_], X](question: Q[X], answer: X)
case class Path[Q[_], A](steps: Vector[Step[Q, ?]], result: A)
type Rule = Path[Fact, Boolean]

val checked = Policy.checked(paths)  // Either[Error, Free[Fact, Option[Boolean]]]
checked.map(_.foldMap(read))        // Right(Some(false))
```

Run these from the repository root with [Scala CLI](https://scala-cli.virtuslab.org/).

```sh
scala-cli run .                 # the Slack checks
scala-cli run . -- --tables     # render the five rows as Markdown
scala-cli run . -- --deep       # also exercise the finite tree machinery at depth 10,000
```

Start with [the five rules](src/Slack.scala) and [the validation and one step of the unfold](src/Policy.scala). The little `tailRecM` loop lives in [`unfoldProgram`](src/Decisions.scala). It turns out [Akinator](src/Akinator.scala) and [Sudoku](bonus/Sudoku.md) use exactly the same loop.

The [selectors](src/Schema.scala), [tracing and tabulation](src/Decisions.scala), [annotations](src/Schemes.scala) and [table export](src/Tables.scala) are shared.

The `--deep` check exercises `unfoldProgram` and the finite branches from the bonus chapter. The direct `cata` and `hylo` in the walkthrough use the call stack with strict interpreters such as `Id`.

The [interactive tree](docs/index.html) runs offline. To regenerate the figures and both trees from the Scala traces, run `scala-cli run . -- --traces | node docs/render.mjs`.

[One more rule](bonus/README.md) looks at editing an already annotated tree and reusing untouched subtrees. The [Haskell examples](haskell/README.md) use explicit finite branches and also keep the earlier expression and tagless-final experiments.

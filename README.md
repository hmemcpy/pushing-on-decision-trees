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

### What's the type of a question?

The first thing Slack wants to know is whether I've muted the channel. I can tell you that by looking at `facts.muted`. But I'd like to be able to write down the *question* before a message has even arrived.

Most of the questions in my little table have a yes or no answer. And then there's that pesky channel preference. If I ask for it, I'd like to get back a `Preference`. Let's give the question a type parameter for the answer.

```scala
enum Question[A]:
  case Muted         extends Question[Boolean]
  case InDnD         extends Question[Boolean]
  case OverrideDnD   extends Question[Boolean]
  case Channel       extends Question[Preference]
  case DirectMessage extends Question[Boolean]
  case Mention       extends Question[Boolean]
```

### Where do the arrows go?

So far I have `Facts` (the state of the world) and a bunch of questions I can ask about it. How do I get from one question to the next?

![Follow No from Muted, Yes from In DnD and No from Override to Suppress.](docs/figures/path.svg)

Follow the “No” arrow out of `Muted` and I get to `InDnD`. Follow the “Yes” arrow out of `InDnD` and I get to `OverrideDnD`. So an arrow takes me from one question to another.

Well, almost. Follow the “Yes” arrow out of `Muted` and I'm done. At any point in this tree I either have another question to ask or I've reached a decision.

```scala
enum Tree:
  case Leaf(send: Boolean)
  case Node[X](question: Question[X], next: X => Tree)
```

All the arrows coming out of a diamond are just *one function*. At `Muted` it's a `Boolean => Tree`, at `Channel` it's a `Preference => Tree`. I don't even have to know how many arrows there are.

How do I follow one? I'll need to get an `X` out of my `Facts`.

```scala
def read[A](q: Question[A], facts: Facts): A = q match
  case Question.Muted         => facts.muted
  case Question.InDnD         => facts.dnd
  case Question.OverrideDnD   => facts.overrideDnD
  case Question.Channel       => facts.preference
  case Question.DirectMessage => facts.directMessage
  case Question.Mention       => facts.mention

def decide(tree: Tree, facts: Facts): Boolean = tree match
  case Tree.Leaf(send)    => send
  case Tree.Node(q, next) => decide(next(read(q, facts)), facts)
```

There's our GADT earning its keep. Whatever type of answer `next` expects, `read(q, facts)` produces exactly that type.

### Haven't we met?

Look at what I'm doing with `facts` in `decide`. I keep passing them around just so I can call `read`.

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

At this point I'd normally reach for a lens. I have a product type, `Facts`, and I'd like to focus on one of its fields. I don't need to update anything, though, so let's just look at the getter.

```scala
val getAnswer: Facts[Id] => Preference = _.preference
```

What happens if I want to get at the same field in `q`?

```scala
val getChannel: Facts[Question] => Question[Preference] = _.preference
```

Well, I've written `_.preference` twice. The only thing that changed is what I put in `F`.

```scala
def getPreference[F[_]](facts: Facts[F]): F[Preference] =
  facts.preference
```

Apply `getPreference` to `facts` and I get the answer. Apply it to `q` and I get the question!

And what do I do with that question? Pass it to `read`, which pattern matches on `Question.Channel` and calls `_.preference`. Which is the getter I had in the first place.

What if the question *was* the getter? Let's abstract over `Preference` as well.

```scala
trait Question[A]:
  def extract[F[_]](facts: Facts[F]): F[A]

val channel = new Question[Preference]:
  def extract[F[_]](facts: Facts[F]) = facts.preference

val muted = new Question[Boolean]:
  def extract[F[_]](facts: Facts[F]) = facts.muted
```

Now fix a particular `Facts[F]`. I can answer *any* `Question[A]` by passing those facts to its getter.

```scala
def reader[F[_]](facts: Facts[F]): Question ~> F =
  new (Question ~> F):
    def apply[A](q: Question[A]): F[A] = q.extract(facts)
```

For any `A`, give me a `Question[A]` and I'll give you an `F[A]`. There's our natural transformation, `Question ~> F`. Put `Id` back in and we have the little `answer` function we started with.

For now assume we've filled in `q` with these selectors. We'll get rid of the remaining boilerplate later.

```scala
val facts = Facts[Id](Preference.Mentions, false, true, false, false, false)
val answer = reader(facts)

assert(q.preference.extract(facts) == facts.preference)
assert(q.preference.extract(q)     == q.preference)
assert(answer(q.muted)             == facts.muted)
```

### How much of Slack is left in the tree?

Now I'd like to do what Rob did in his talk and see how far I can generalize this thing.

Let's start with the `Boolean`. It appears in exactly one place, the leaf. Nothing in `Node` depends on what I eventually decide, so let's abstract over the result.

```scala
enum Tree[A]:
  case Leaf(value: A)
  case Node[A, X](question: Question[X], next: X => Tree[A]) extends Tree[A]
```

Incidentally, the two type parameters in `Node` have very different jobs. `X` is the answer to *this particular question*. It might be a `Boolean` or a `Preference`. `A` is the result of *the whole tree* and stays the same all the way down.

Just one Slack type left, `Question`. We went to all that trouble to turn it into a getter, and the tree never once calls `extract`! All it needs is for the answer type of the question to agree with the argument to `next`.

```scala
enum Tree[Q[_], A]:
  case Leaf(value: A)
  case Node[Q[_], A, X](question: Q[X], next: X => Tree[Q, A])
      extends Tree[Q, A]

type Notifications = Tree[Question, Boolean]
```

That's it as far as the domain is concerned. Put `Question` and `Boolean` back in and we have the tree we started with.

And what happened to `decide`?

```scala
def decide[Q[_], A](tree: Tree[Q, A])(answer: Q ~> Id): A = tree match
  case Tree.Leaf(a)       => a
  case Tree.Node(q, next) => decide(next(answer(q)))(answer)
```

`Facts` disappeared. I can give you a tree and you can walk it just by supplying a way to answer the questions.

## Act II. How do I build one?

I seem to have written an interpreter for a tree I don't have yet.

I could start with `Node(q.muted, ...)` and fill in the body of the function, then do the same for `q.dnd` and so on. Which is a rather elaborate way of writing those nested `if`s I was trying to avoid in the first place.

What I *do* have are the five rows in the table. Each one describes a single path through the tree. Let's see if I can build the tree out of those.

### One path

Take the last row. The channel isn't muted, I'm in Do Not Disturb and nobody's overridden it. Leave me alone.

At each `Node` I have a function telling me where *every* answer leads. For a single path I only want to write down one of those arrows. Let's start with the questions.

```scala
List(q.muted, q.dnd, q.overrideDnD)
```

Which way did I go at `overrideDnD`? Ah. I've written down all the diamonds and left out the arrows :)

```scala
List(q.muted -> false, q.dnd -> true, q.overrideDnD -> false)
```

Unfortunately, I can also write `q.preference -> true`. As far as `->` is concerned the two types are completely unrelated. We already solved this problem in `Node`! Use the same type parameter for the answer as we did for the question.

```scala
case class Step[A](question: Question[A], answer: A)

extension [A](question: Question[A])
  def apply(answer: A): Step[A] = Step(question, answer)
```

Now `q.preference(Preference.Mentions)` compiles and `q.preference(true)` doesn't. And look at these two expressions side by side.

```scala
q.muted(false)   // Step[Boolean]
answer(q.muted)  // Boolean
```

The first one specifies the “No” arrow out of `muted`. The second one tells me which arrow to follow for a particular message.

### Five rules

Four of the five paths start with `q.muted(false)`. Let's write that bit once. The answer type can change from one step to the next, hence the `?`.

```scala
val unmuted: List[Step[?]] = List(q.muted(false))
val inDnD = unmuted :+ q.dnd(true)
```

One more arrow and I'm at the bottom of the diagram. What turns this path into a rule? A decision.

```scala
case class Rule(steps: List[Step[?]], result: Boolean)

val Send = true
val Suppress = false

val dndPath = Rule(inDnD :+ q.overrideDnD(false), Suppress)
```

And the rest pretty much write themselves.

```scala
import Preference.*

val preference   = unmuted :+ q.dnd(false)
val mentionsOnly = preference :+ q.preference(Mentions)
val everything   = q.preference(Everything)

val paths = List(
  Rule(List(q.muted(true)), Suppress),
  dndPath,
  Rule(preference :+ everything, Send),
  Rule(mentionsOnly :+ q.directMessage(true), Send),
  Rule(mentionsOnly ++ List(q.directMessage(false), q.mention(true)), Send)
)
```

### Where's the recursion?

There's still one very concrete type in the definition of `Tree`. It's a little easier to spot if we actually try to build one.

Let's do this by hand. All five paths start with `muted`. Put the paths starting with `q.muted(true)` in one pile and those starting with `q.muted(false)` in another. Cross the first step off every path.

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
type Seed = List[Rule]

def afterMuted(answer: Boolean): Seed =
  paths.collect {
    case Rule(head :: rest, result) if head == q.muted(answer) =>
      Rule(rest, result)
  }

assert(afterMuted(false).size == 4)
```

Can I stick `afterMuted` in `Node(q.muted, afterMuted)`?

```scala
// required: Boolean => Tree[Question, Boolean]
// found:    Boolean => List[Rule]
```

Changing `A` to `List[Rule]` gives me a tree with lists of rules in the leaves. I'd like to put those lists where `Tree[Q, A]` appears on the right-hand side of the arrow.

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

One detail about our five rules. The only rule starting with `inDnD` has `overrideDnD = false`. If I split that pile in two, one side has a rule with no steps left and the other has no rules at all.

![No override leads to a finished rule, Some(false). An override leaves an empty pile, None.](docs/figures/fork.svg)

I'd like to preserve that distinction. Since we've already abstracted over the result, I can just pick `Option[Boolean]` for `A`.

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
  remaining match
    case Nil => Leaf(None)
    case Rule(Nil, result) :: _ => Leaf(Some(result))
    case Rule(first :: _, _) :: _ =>
      val groups = remaining.groupMap(_.steps.head)(r => r.copy(steps = r.steps.tail))
      val q = first.question
      Node(q, answer => groups.getOrElse(Step(q, answer), Nil))
}
```

I'm using `Step` as a map key here. For this to work, the questions and answers need stable equality and hash codes. We use the *same* selector from `q` everywhere and our answers are Booleans and enum cases. Two freshly allocated functions that happen to select the same field wouldn't do.

Notice how the two cases from the override example fall out of the pattern match. `Nil` is an empty pile. `Rule(Nil, result) :: _` is a finished rule.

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

Remember the recursive call in `decide`? We took `next(answer(q))`, got a subtree and called `decide` on it. What if `next` already gave me the decision for that subtree?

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

Remember `q.muted(false)`? I used it to specify which arrow to take. Now that I have the actual answer, `q.muted(read(q.muted))` tells me which arrow I *took*. Let's hang on to it.

```scala
import cats.data.Writer

type Trace[A] = Writer[List[Step[?]], A]

def explain(read: Question ~> Id): Question ~> Trace =
  new (Question ~> Trace):
    def apply[A](q: Question[A]): Trace[A] =
      val answer = read(q)
      Writer(List[Step[?]](q(answer)), answer)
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
assert(steps == List(q.muted(false), q.dnd(true), q.overrideDnD(false)))
assert(decision == Some(false))
```

![The same DnD path interpreted with Id returns Suppress. Writer also keeps the three steps that produced it.](docs/figures/explain.svg)

Wait a minute.

```scala
assert(decision.map(b => Rule(steps, b)) == Some(dndPath))
```

For a covered path, the output of my interpreter gives me back the very rule I gave the tree builder! `Writer` has been concatenating single-element lists of steps for me.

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

type Log = List[Step[?]]
type Traced[F[_]] = [A] =>> WriterT[F, Log, A]

def explain[F[_]: Functor](ask: Question ~> F): Question ~> Traced[F] =
  new (Question ~> Traced[F]):
    def apply[A](q: Question[A]): Traced[F][A] =
      WriterT(ask(q).map(a => (List[Step[?]](q(a)), a)))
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

We already have the step for a channel whose preference is `Everything`. Let's reuse it on the other side of the DnD override.

```scala
val overridePath = Rule(inDnD :+ q.overrideDnD(true) :+ everything, Send)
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

Add `derives HKD` to `Facts`. Now `construct` hands us a typed field selector for every field. Wrap each one once, so paths referring to the same question share a single selector. Our little `Schema` does this for any such record.

```scala
val schema = new Schema[Facts]
export schema.{Question, questions as q, reader, fields}

given (Question ~> Finite) =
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
  remaining match
    case Nil => Free.pure(Right(None))
    case Rule(Nil, result) :: _ => Free.pure(Right(Some(result)))
    case Rule(first :: _, _) :: _ =>
      val groups = remaining.groupMap(_.steps.head)(r => r.copy(steps = r.steps.tail))
      val q = first.question
      Free.liftF(q).map(answer => Left(groups.getOrElse(Step(q, answer), Nil)))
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

Once `Tree` takes a `Q` and an `A`, there's no reason to hardcode Slack into the steps and rules either. Here's how the earlier examples line up with the runnable code.

```scala
case class Step[Q[_], X](question: Q[X], answer: X)
case class Path[Q[_], A](steps: List[Step[Q, ?]], result: A)
type Rule = Path[Question, Boolean]

val checked = Policy.checked(paths)  // Either[Error, Free[Question, Option[Boolean]]]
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

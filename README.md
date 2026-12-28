# Pushing on decision trees

Nearly ten years ago I came across a diagram describing what Slack has to go through in order to decide whether to send me a notification. I remember looking at it and thinking - well, this looks an awful lot like a decision tree!

Which, having seen Zainab Ali's talk on decision trees, got me thinking. Given some initial state or configuration, I should be able to *unfold* it into a tree. And given a particular message and my notification settings, I should be able to *fold* that tree into an answer.

So, an `ana` followed by a `cata`. And if all I'm interested in is the answer, I should be able to do both in one go with a `hylo`.

There, I've saved you the trouble of reading the rest of this README :)

The idea has been in my head ever since, but I'd never quite worked out how to get from that diagram to a `hylo` - until now. I wanted to sit down and model Slack's notifications in Scala and see if I'd actually arrive at one. A good opportunity to try an approach I'd seen in Rob Norris's talk - start with a concrete data type and see what happens if I start abstracting over parts of it.

### Before we start

I'm assuming you're reasonably comfortable with Scala 3 and Cats and have seen the following two excellent talks. Consider them required viewing.

* Rob Norris, [Pure Functional Database Programming with Fixpoint Types](https://www.youtube.com/watch?v=rBmx9NsNSXM)
* Zainab Ali, [Exploring Decision Trees with Matryoshka](https://www.youtube.com/watch?v=TrPlVnoLxTI)

Rob refers to this as “pushing types”. Write a perfectly ordinary, very specific implementation. Change one thing about the problem, see which part of the code gets in the way, and abstract over the thing that changes. Every once in a while, have a good look at the type you've just written. You may recognise it.

I'll be redefining things as we go.

[Slack](#should-i-get-a-notification) · [Akinator](#is-your-character-a-musician) · [Back to Slack](#one-more-path) · [Titanic](#will-it-float) · [Running the examples](#running-the-examples)

## Should I get a notification?

Here's the diagram in question. I found it, of all places, in an article called [*Reducing Slack’s memory footprint*](https://slack.engineering/reducing-slacks-memory-footprint/).

[![Slack’s flowchart for deciding whether to notify a user about a message, including muted channels, thread subscriptions, Do Not Disturb and notification preferences](https://d34u8crftukxnk.cloudfront.net/slackpress/prod/sites/7/0_PV_09olld6K1l8jQ.png)](https://d34u8crftukxnk.cloudfront.net/slackpress/prod/sites/7/0_PV_09olld6K1l8jQ.png)

Let's take just the top few questions. I've set my channel preferences to receive everything and, for the time being, I'll ignore threads. I have three yes/no questions and a number of possible outcomes.

```scala
enum Question:
  case Muted, InDnD, DnDOverride

enum Outcome:
  case SendEverything, SendMention, SuppressMuted, SuppressDnD
```

At any point in the flowchart I'm either done, in which case I have an outcome, or I have a question to ask. If it's a yes/no question, I'll need two more trees to tell me what to do depending on the answer.

```scala
enum SlackTree:
  case Done(result: Outcome)
  case Ask(q: Question, yes: SlackTree, no: SlackTree)
```

Which gives me a way of writing down those first three questions.

```scala
import Question.*, Outcome.*, SlackTree.*

val notifications =
  Ask(Muted, Done(SuppressMuted),
    Ask(InDnD,
      Ask(DnDOverride, Done(SendEverything), Done(SuppressDnD)),
      Done(SendEverything)))
```

Where do I get the answers from? In this case I know the relevant settings when a message arrives. I'll keep them in a `Context`. To ask it a question, I give it a `Question` and it gives me a `Boolean`.

```scala
case class Context(muted: Boolean, dnd: Boolean, overrideDnD: Boolean):
  def answer(q: Question): Boolean = q match
    case Muted       => muted
    case InDnD       => dnd
    case DnDOverride => overrideDnD
```

Which means I can use the same tree for any context.

```scala
def decide(tree: SlackTree, ctx: Context): Outcome = tree match
  case Done(result) => result
  case Ask(q, yes, no) => decide(if ctx.answer(q) then yes else no, ctx)
```

If I'm in DnD and you override it, I get the message. If I've muted the channel, you can override DnD to your heart's content.

If you've seen Rúnar Bjarnason's excellent talk [*The Interpreter Pattern Revisited*](https://www.youtube.com/watch?v=hmX2s3pe_qk), the `Context` argument might look suspiciously familiar! `decide` is essentially the `interpret(Context)` method from the GoF book.

But what do I actually do with `ctx` in this function? The only thing I need from it is a way to answer a question. In his talk, Rúnar gets rid of the context as a special construct by supplying the functions needed to interpret an expression. When he gets to Boolean expressions with variables, the interpreter takes a function for looking up a variable's value. I can do the same thing here.

```scala
def decide(tree: SlackTree)(ask: Question => Boolean): Outcome = tree match
  case Done(result) => result
  case Ask(q, yes, no) => decide(if ask(q) then yes else no)(ask)

val ctx = Context(muted = false, dnd = true, overrideDnD = false)
val result = decide(notifications)(ctx.answer)
```

`decide` no longer needs to know anything about a `Context`. In fact, I could call it with `_ => true` or a lookup in a map of questions to answers. The context is just one way of supplying that function.

There's a recursive data type and a recursive function operating on it. I can see where the fold might come from. I've cheated somewhat with the unfold, having written out the entire tree by hand.

### How much of this is Slack?

Suppose, instead of returning an `Outcome`, I just wanted a `Boolean`. Or, better yet, I wanted an explanation of why I didn't get a notification. The only place in the tree where I have to make up my mind about this is `Done`.

```scala
enum Decision[A]:
  case Done(result: A)
  case Ask(q: Question, yes: Decision[A], no: Decision[A])
```

What about the two children? Scroll down a bit in the diagram. What's the answer to “What are the user's notification preferences for this channel?” I'm going to have a hard time answering that with a yes or a no.

Up until now, every question returned a `Boolean`. I rather like the idea of encoding what sort of answer a question expects in the question's type. Let's give `Question` a type parameter.

```scala
enum Preference:
  case Everything, Mentions

enum Question[A]:
  case Muted       extends Question[Boolean]
  case InDnD       extends Question[Boolean]
  case DnDOverride extends Question[Boolean]
  case Channel     extends Question[Preference]
  case Mention     extends Question[Boolean]
```

The function I pass to `decide` now needs to be able to answer both sorts of questions. What I used to get from a `Question => Boolean` I now need to get from a function that works for any `X`, from `Question[X]` to `X`. That's Cats' `FunctionK`, written `Question ~> Id`.

If I still want to obtain the answers from a context, I can change `answer` to have the corresponding signature.

```scala
case class Context(muted: Boolean = false, dnd: Boolean = false,
                   overrideDnD: Boolean = false,
                   preference: Preference = Preference.Everything,
                   mention: Boolean = false):
  def answer[X](q: Question[X]): X = q match
    case Muted       => muted
    case InDnD       => dnd
    case DnDOverride => overrideDnD
    case Channel     => preference
    case Mention     => mention

def reader(ctx: Context): Question ~> Id =
  new (Question ~> Id):
    def apply[X](q: Question[X]): X = ctx.answer(q)
```

And what do I do about `yes` and `no`? Instead of naming the children, I could replace them with a function. Give me the answer to the question and I'll give you the rest of the tree. The type of the answer, `X`, is local to `Ask`.

```scala
enum Decision[A]:
  case Done(result: A)
  case Ask[A, X](q: Question[X], next: X => Decision[A]) extends Decision[A]

def decide[A](tree: Decision[A])(ask: Question ~> Id): A = tree match
  case Decision.Done(result) => result
  case Decision.Ask(q, next) => decide(next(ask(q)))(ask)
```

That works nicely for `decide`. But I wanted to be able to *build* a tree first, without having to supply the user's notification settings. With `next` being a function, how do I get the subtrees for all the possible answers?

In Slack's case I happen to know all the possible values of `X`. I can apply the function to each of them and keep the results.

```scala
def alternatives[R](next: Preference => R): Vector[(Preference, R)] =
  Preference.values.toVector.map(a => a -> next(a))
```

I can do the same for a Boolean. The only thing that changes is where I get the answers from. Let's ask the person who supplied the questions. And while we're at it, what do I actually know about `Question`? It takes a type parameter.

```scala
trait AnswerSpace[Q[_]]:
  def values[X](question: Q[X]): Vector[X]

given AnswerSpace[Question] with
  def values[X](q: Question[X]): Vector[X] = q match
    case Muted       => Vector(true, false)
    case InDnD       => Vector(true, false)
    case DnDOverride => Vector(true, false)
    case Channel     => Preference.values.toVector
    case Mention     => Vector(true, false)
```

I now have a question of type `Q[X]` and a table of answers of type `Vector[(X, R)]`. I'd like to keep the two together. I'd also like to be able to put a question about the channel immediately after a question about DnD, so I can't have the type of the first answer appearing in the type of the entire tree.

I'll call that a `Branch`.

```scala
sealed abstract class Branch[Q[_], R] private ():
  type X
  val question: Q[X]
  val edges: Vector[(X, R)]

  def map[B](f: R => B): Branch[Q, B] =
    Branch.make(question, edges.map((a, r) => a -> f(r)))
```

Each branch gets to choose its own `X`. I can still look up an answer because I know that the question and the keys in *that particular table* agree on the type. I can also `map` over the children without changing the question or the labels.

`choices(q)(f)` is our little `alternatives` function generalised to any such question. We enumerate the answers and apply `f` to each of them. Here's a sketch of the constructor.

```scala
object Branch:
  private def make[Q[_], A, R](q: Q[A], children: Vector[(A, R)]): Branch[Q, R] =
    new Branch[Q, R]:
      type X = A
      val question = q
      val edges = children

  def choices[Q[_]: AnswerSpace, A, R](q: Q[A])(f: A => R): Branch[Q, R] =
    val answers = summon[AnswerSpace[Q]].values(q)
    require(answers.nonEmpty && answers.distinct.size == answers.size)
    make(q, answers.map(a => a -> f(a)))

import Branch.choices
```

In the full implementation the constructor also validates edge tables supplied by the caller.

Let's put the tree back together.

```scala
enum DecisionTree[Q[_], A]:
  case Done(result: A)
  case Ask(branch: Branch[Q, DecisionTree[Q, A]])
```

Compare this with the original `SlackTree`. We started with two recursive occurrences. We've moved them into `Branch`, which, incidentally, knows absolutely nothing about recursion. I can put a tree at the end of each edge, but I don't have to. I could put something that tells me how to build that tree instead.

### Abstract over the recursive bit

There's exactly one occurrence of `DecisionTree[Q, A]` on the right hand side. Replace it with `R`. We have two cases, one of which contains an `A` and the other a `Branch[Q, R]`. I believe we have a data type for that.

```scala
type View[Q[_], A, R] = Either[A, Branch[Q, R]]
type L[R] = View[Question, Outcome, R]
```

Now let's do something useful with `R`. Instead of supplying the entire subtree, I'll give each destination in my little flowchart a name.

```scala
enum Stage:
  case Start, CheckDnD, CheckOverride
  case Finish(result: Outcome)

import Stage.*

val next = Coalgebra[L, Stage] {
  case Start => Right(choices(Muted)(a => if a then Finish(SuppressMuted) else CheckDnD))
  case CheckDnD => Right(choices(InDnD)(a => if a then CheckOverride else Finish(SendEverything)))
  case CheckOverride => Right(choices(DnDOverride)(a =>
    if a then Finish(SendEverything) else Finish(SuppressDnD)))
  case Finish(result) => Left(result)
}
```

`next(Start)` gives me a question and two *destinations*. I can ask for the next layer by applying the very same function to each of those names. Which gives me the unfold I was missing.

```scala
def build(s: Stage): DecisionTree[Question, Outcome] =
  next(s) match
    case Left(a)  => DecisionTree.Done(a)
    case Right(b) => DecisionTree.Ask(b.map(build))
```

Now let's look at `decide` again. Suppose somebody's been kind enough to do the recursive calls for me. What's left?

```scala
def select(ask: Question ~> Id): Algebra[L, Outcome] = Algebra {
  case Left(result) => result
  case Right(b) =>
    val answer = ask(b.question)
    b.edges.find(_._1 == answer).get._2
}
```

The `.get` relies on the closed enums and the exhaustive table. The general evaluator checks for answers outside the declared domain.

In `next`, the value at the other end of the edge was a `Stage`. By the time `select` gets it, it's an `Outcome`. All that's left is to do the recursive calls and pass the resulting layer to `select`.

Since the recursive function itself doesn't care what an `Outcome` is, I can abstract over its result type, too. I've kept the input tree specific to Slack for now.

```scala
def collapse[A](tree: DecisionTree[Question, Outcome])(alg: Algebra[L, A]): A =
  tree match
    case DecisionTree.Done(a) => alg(Left(a))
    case DecisionTree.Ask(b)  => alg(Right(b.map(child => collapse(child)(alg))))
```

There's the other half of Rúnar's trick. We got rid of the interpreter's dependency on `Context` by passing in the function answering questions. Now we've extracted the recursion from the interpreter, too. What's specific to interpreting Slack's notification decision is entirely contained in `select(ask)`.

Read `build` and `collapse` side by side. In one direction I have a function of type `Stage => L[Stage]` and I supply the constructors. In the other I pattern match on those very same constructors and supply a function of type `L[A] => A`.

If I abstract over `Stage`, `L`, and the type of the finished tree, the two operations I need are

```scala
// ana  (S => F[S]) => (F[T] => T) => S => T
// cata (T => F[T]) => (F[A] => A) => T => A
```

### Hang on, do I need DecisionTree?

I need to be able to put a layer together and take it apart. [Droste](https://github.com/higherkindness/droste) calls these `Embed` and `Project`. Let's call the finished tree `Model`. What would the operations look like for my tree?

```scala
// L[Model] => Model
// Model    => Either[Outcome, Branch[Question, Model]]
```

That second signature looked awfully familiar to me. Reverse the two sides of the `Either` and you have the signature of `resume` on Cats' `Free`. In the other direction I have `Free.pure` for a leaf and `Free.roll` for a branch.

```scala
type Tree[Q[_], A] = Free[[R] =>> Branch[Q, R], A]
type Model = Tree[Question, Outcome]
```

Which is rather amusing in light of the Interpreter pattern above. Rúnar arrives at `Free` by abstracting over the terminal value and the functor describing the nonterminal expression. We've done almost exactly the same thing with our decision tree. That functor in our case is `Branch[Q, *]` (see [slides 55-60](https://www.dropbox.com/s/9pjla37wg3imnvg/Interpreter.pdf)).

There's also a rather nice interpretation of `flatMap` here. For every possible outcome, tell me what to do next. I've just grafted a tree onto each leaf. I haven't had to write a `Monad` instance for my tree. In fact, I've managed to get rid of the `DecisionTree` definition altogether!

### Build it, tear it down, fuse the two

Here's what those two instances look like for our Slack tree.

```scala
given Project[L, Model] with
  def coalgebra = Coalgebra(tree => tree.resume.swap)

given Embed[L, Model] with
  def algebra = Algebra {
    case Left(a) => Free.pure(a)
    case Right(b) => Free.roll[[R] =>> Branch[Question, R], Outcome](b)
  }
```

With them in scope, here's the experiment I wanted to do in the first place.

```scala
val ask = reader(Context(dnd = true))
val tree = ana[L, Stage, Model](Start)(next)
val result = cata(tree)(select(ask))           // SuppressDnD

assert(hylo(Start)(next)(select(ask)) == result)
```

If I inline the construction of a layer immediately followed by taking it apart, I'm left with this little function. I've taken off the Droste wrappers to make the types a bit easier to read.

```scala
def fused[F[_]: Functor, S, A](s: S)(grow: S => F[S])(join: F[A] => A): A =
  join(Functor[F].map(grow(s))(child => fused(child)(grow)(join)))
```

So, yes. It works. The checks compare the original recursive function, the two passes and the fused version on all eight combinations of settings. The actual implementation uses `Eval` for stack safety.

Now that the interpretation is a separate function, there's nothing stopping me from doing something else with the tree. If I want to know how many questions it contains, I just supply a different algebra.

```scala
val count = Algebra[L, Int] {
  case Left(_) => 0
  case Right(b) => 1 + b.edges.map(_._2).sum
}

val questions = cata(tree)(count)             // 3
assert(hylo(Start)(next)(count) == questions)
```

There's a catch with the original decision, though. Suppose I've muted the channel. How many questions does the original `decide` ask? One. How many times does the fused version call `ask`?

Three.

In this strict fold the children have already been evaluated by the time `select` gets to choose one. I've saved myself the intermediate tree. I'd also quite like to save myself the work.

## Is your character a musician?

Some time later I was trying to explain to my son how [Akinator](https://akinator.com/) works. You think of a character and the genie asks you questions until, somewhat annoyingly, it guesses who you're thinking of.

I had a go at implementing something like it in Scala. I wasn't thinking about Slack or recursion schemes at all. I was mostly curious how the genie knows which question to ask next.

I have no idea what the actual genie does. In my little guessing game each character has a profile assigning a probability to each yes answer. I ask the question with the highest expected information gain, update the probabilities using Bayes' rule and remove the question. An unknown answer simply removes it. Once the best candidate reaches 95% or I run out of questions, I make a guess. Three of my six characters are musicians, so as it happens the most informative first question is about musicians (about 0.92 bits).

Rather than using strings to represent the questions and answers, I can model them like so.

```scala
enum Attribute(val prompt: String):
  case Real      extends Attribute("Is your character a real person?")
  case Musician  extends Attribute("Is your character a musician?")
  case Guitar    extends Attribute("Does your character play guitar?")
  case Male      extends Attribute("Is your character male?")
  case Metal     extends Attribute("Is your character associated with heavy metal?")
  case Scientist extends Attribute("Is your character a scientist?")

enum Answer:
  case Yes, No, Unknown

enum Character:
  case Hetfield, Mercury, Einstein, Stark, Hermione, Swift

case class Guess(character: Character, confidence: Double)
```

Given an attribute, I can ask my son about it. Here's a little console version of `ask`.

```scala
def ask(attr: Attribute): IO[Answer] =
  IO.blocking(scala.io.StdIn.readLine(s"${attr.prompt} [y/n/?] ")).flatMap {
    case "y"  => IO.pure(Answer.Yes)
    case "n"  => IO.pure(Answer.No)
    case "?"  => IO.pure(Answer.Unknown)
    case null => IO.raiseError(new java.io.EOFException)
    case _    => ask(attr)
  }
```

My `Game` keeps the current distribution of candidates and the remaining attributes to ask about. Its state looks like this (leaving out the probability calculations).

```scala
case class Profile(character: Character, likelihoods: Map[Attribute, Double])
case class Game(posterior: Distribution[Profile], remaining: Vector[Attribute])
```

`Distribution` is a little helper for keeping a normalised distribution. `Game` has three operations: `best: Guess`, `informationGain(attr: Attribute): Double` and `update(attr: Attribute, a: Answer): Game`. The bit that chooses the most informative attribute doesn't care where the answers come from. Here's a perfectly reasonable way of playing the game.

```scala
def playDirect(game: Game)(ask: Attribute => IO[Answer]): IO[Guess] =
  if game.best.confidence >= 0.95 then IO.pure(game.best)
  else Information.best(game.remaining)(game.informationGain) match
    case None => IO.pure(game.best)
    case Some((attr, _)) =>
      ask(attr).flatMap(a => playDirect(game.update(attr, a))(ask))
```

At this point the questions and answers started looking suspiciously familiar. In the Slack example I had a question called `Muted` whose answer was a `Boolean`, and a question called `Channel` whose answer was a `Preference`. Here I had a question about an `Attribute`, whose answer was an `Answer`.

Was I modelling a decision tree again?

I can give the questions in the guessing game the same shape as the Slack ones, even though every question in this game happens to have the same answer type.

```scala
enum Question[A]:
  case Observe(attribute: Attribute) extends Question[Answer]

given AnswerSpace[Question] with
  def values[A](q: Question[A]): Vector[A] = q match
    case Question.Observe(_) => Answer.values.toVector
```

And here's the more interesting bit. Remember the `Q[_]` and the `A` we abstracted over in Slack?

```scala
type SlackLayer[R] = View[Slack.Question, Slack.Outcome, R]
type L[R]          = View[Question, Guess, R]
```

In Slack I knew the flowchart ahead of time. Here the next question depends on all the answers I've received so far. But I don't need to know how a question was selected in order to model the decision. I need the question and a way of producing the next state for each answer. The code in `playDirect` already tells me how to do both.

```scala
val next = Coalgebra[L, Game] { game =>
  if game.best.confidence >= 0.95 then Left(game.best)
  else Information.best(game.remaining)(game.informationGain) match
    case None => Left(game.best)
    case Some((attr, _)) =>
      Right(choices(Question.Observe(attr))(a => game.update(attr, a)))
}
```

Compare this with the Slack coalgebra. Where `choices(Muted)` had two possible `Stage`s, `choices(Question.Observe(attr))` has three possible `Game`s. One tree ends in notification outcomes, the other in guesses. The business of building and consuming the tree hasn't changed.

Which was not at all what I set out to do! There's one rather important difference between the two examples, though. My son's the one supplying the answer. Remember that we abstracted away the context entirely in Slack and passed a `Question ~> Id`. Here I need a `Question ~> IO` instead. I can use the `ask` I already wrote.

```scala
val console = new (Question ~> IO):
  def apply[X](q: Question[X]): IO[X] = q match
    case Question.Observe(attr) => ask(attr)
```

What happens to my nice little `hylo` when there's an `IO` involved?

```scala
// step  : S => M[F[S]]
// join  : F[A] => M[A]
// hyloM : S => M[A]
```

Enter `hyloM`. The implementation of our pure operations actually uses this with `Eval` to trampoline the recursion. There's a detail here I managed to gloss over in the definition of `fused`. In order to pass the results to `join`, I now have to get from `F[M[A]]` to `M[F[A]]`. Hence the `Traverse`.

Suppose I keep all three children and ask the question in the algebra, much like I did in `select`. To get to the point where I can ask “Is your character a musician?”, `hyloM` with `IO` has to sequence the three child games. I'll be asking my son the follow-up questions before he's had a chance to answer the first one!

There's a rather neat alternative. Go back to the ordinary `hylo` and make the *result* of the fold an `IO[Guess]`.

```scala
val chooseOne = Algebra[L, IO[Guess]] {
  case Left(guess) => IO.pure(guess)
  case Right(b) => console(b.question).flatMap { a =>
    b.edges.find(_._1 == a).get._2
  }
}
```

I can pass `next` and `chooseOne` to the very same `hylo` I used for Slack. Now I'm constructing three actions and executing only the one he picks. That works. With an eager coalgebra I'd still have to construct every possible game state up front. For six characters I can live with that. For six million I'd be tempted to go and do something else. The [Haskell version](haskell/src/Guessing.hs) gets away with exactly this trick thanks to laziness.

I could just ask the question in the step, as in `playDirect` above, and return a single next state. In fact, if I only wanted to play the game, that would do nicely. But I also want to be able to inspect it afterwards, including the bits we didn't play.

### Two uses for Free

Remember that function `X => Decision[A]` I got rid of earlier? Suddenly it looks rather attractive. I'd like to describe a question and what to do with the answer, leaving the business of supplying one until later.

```scala
def observe(attr: Attribute): Free[Question, Answer] =
  Free.liftF[Question, Answer](Question.Observe(attr))
```

In `playDirect` I asked for an `IO[Answer]`. What if the act of asking were represented by a `Free[Question, Answer]` instead? I can still describe how an answer produces the next game. Add the decision to stop and I get the following.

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

The type I ended up with is `Game => Program[Either[Game, Guess]]`. There's only one recursive position per answer and there's nothing to combine on the way back up. I'll spare you my attempts at spelling `tailRecM` using recursion schemes.

```scala
val program = Free.defer[Question, Guess](Monad[Program].tailRecM(initial)(step))
val play = program.foldMap(console)
```

And there's the `foldMap` Rúnar gets to at the end of his talk! This time I'm interpreting a description of a conversation, with `console` supplying the meaning of each question. Earlier, I was interpreting an explicitly branched tree.

The `defer` is deliberate. I don't even want to score the first batch of questions until somebody runs the program.

Try answering yes three times. Musician, male, metal. James Hetfield, with 98.97% confidence. With six hand-picked candidates I too can do impressive things with statistics.

### Where did my tree go?

I'd still like to inspect the game. How many ways are there to end up with a guess? What was rather useful about the Slack questions was that I could enumerate the answers. I didn't need that ability to *play*.

```scala
// Describe a conversation
type Program[A] = Free[Question, A]

// Inspect its possible continuations
type GameTree[A] = Free[[R] =>> Branch[Question, R], A]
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

The natural transformation here is beautifully uninteresting. For `Observe(Musician)` it produces the table `Yes -> Yes`, `No -> No`, `Unknown -> Unknown`. The continuation in `program` supplies the Bayesian update. I've managed to recover the tree without having to write a second version of the game.

There's a second `defer` around `mapK` because translating the program can otherwise expose the first question immediately. Resuming the translated tree gives me the three suspended continuations. Inspecting that layer performs zero Bayesian updates. Folding the whole thing visits 349 nodes. The checks recover 233 paths and replay every one against the original program, checking each question and the final guess. Replaying can redo the work. Nothing here memoizes it.

Two qualifications. Finite answers don't guarantee a finite game. Removing a question on every turn does. And if a question returns an `Int` but its table only allows 0 and 1, `foldMap` will happily accept 2. The tree evaluator reports `InvalidAnswer` in that case.

Remember my muted channel? We can now run the tree from the first example by following one edge at a time.

```scala
val muted = Slack.Context(muted = true)
val answer = run(tree)(Slack.reader(muted))  // Right(SuppressMuted)
```

And `run` takes the tree and an `ask: Q ~> F` for any `Monad[F]`. Its evaluator asks for one layer with `Project`, obtains the answer and uses `tailRecM` to continue with the selected child. One question. Finally!

## One more path

Back to Slack. I'd written the whole tree out by hand, then turned it into a little state machine. What I'd actually like to do now is take one path through the diagram at a time and compose the policy out of those paths. Let's put the channel preferences back in while we're at it.

| Muted | DnD | Override | Channel preference | Mentioned | Outcome |
|---|---|---|---|---|---|
| Yes | – | – | – | – | SuppressMuted |
| No | Yes | No | – | – | SuppressDnD |
| No | No | – | Everything | – | SendEverything |
| No | No | – | Mentions | Yes | SendMention |

I'm in Do Not Disturb. I haven't muted the channel. You've overridden DnD. Do I get the message?

I knew the answer in my little three-question example. In this table? Beats me. I haven't written that path yet.

The original `SlackTree` required an `Outcome` at every leaf. Fortunately we abstracted over the result type a while ago. `None` means we haven't supplied that path yet. `Some(SuppressDnD)` means we did, and decided to suppress the notification.

```scala
type Policy[Q[_], A] = Tree[Q, Option[A]]
type Model = Policy[Question, Outcome]
```

Here's how I can describe the second row. Just as in `Branch`, the question and the answer have to agree on `X`. I'm quite happy to forget what `X` was once I've paired them up.

```scala
final case class Step[Q[_], X](question: Q[X], answer: X)
final case class Path[Q[_], A](steps: Vector[Step[Q, ?]], result: A)

val dndPath = Path(Vector[Step[Question, ?]](
  Step(Muted, false), Step(InDnD, true), Step(DnDOverride, false)
), SuppressDnD)
```

As an exercise, try unfolding that one path into a tree. What do you use for a seed? I used an `Option[List[Step[Question, ?]]]`. `Some(Nil)` means I matched the entire path. `None` means I took a wrong turn somewhere.

### How much of the diagram have I drawn?

I can count the questions, the covered leaves and the holes with a single fold. The result is a `Stats(questions, covered, missing)`. Now suppose I want to display those numbers next to *each* question. I could do a fold of the whole tree, then a fold of the left subtree, then a fold of the right subtree...

Or I could keep the answers I just threw away.

```scala
type L[R] = View[Question, Option[Outcome], R]

case class Counted(stats: Stats, children: L[Counted])

def rollCounted(layer: L[Counted]): Counted =
  Counted(statistics(layer.map(_.map(_.stats))), layer)
```

All I know about `Stats` is how to produce one from an `L[Stats]`. And all I need from `L` is a `map`. Let's do the same exercise again.

```scala
case class Annotated[F[_], M](head: M, tail: F[Annotated[F, M]])
```

Put an `Eval` around `tail` and I've just written Cats' `Cofree`. Which is handy, as it's in the same import as `Free`.

```scala
def annotateLayer[F[_]: Functor, M](
    alg: Algebra[F, M]
): Algebra[F, Cofree[F, M]] =
  Algebra(layer => Cofree(alg(layer.map(_.head)), Eval.now(layer)))
```

`annotateLayer(statistics)` has precisely the type of algebra I need to put together a layer of the annotated tree. That's an `Embed`. To take a layer apart, I can just ask for `tail.value`. That's a `Project`. Use the same summary algebra throughout, as the type of the annotation alone doesn't tell me what I counted.

Let's add the missing override path for someone who wants every message. I'd like to keep the entire DnD-off subtree, complete with its annotations. And if I accidentally add the same path twice, I'd like the second insertion to hand me back the very same root.

What would I actually do at the first fork? I want to leave the yes branch of `Muted` alone and continue down the no branch with the rest of my path. `insert` marks the children like this, once it's checked the question and the answer.

```scala
val marked = b.mapWithAnswer { (a, child) =>
  (child, Option.when(Step(b.question, a) == first)(tail))
}
```

The old child stays put. Next to it I put the remaining work, if any. At a leaf I can either keep what I've got, install a new leaf or report a conflict. The comparison here assumes that equal questions have the same answer type, which holds for these enums. See [the Haskell version](haskell/src/Decisions.hs) for a way of asking for evidence of that.

I spent some time looking for a recursion scheme that would let me do this. Then I looked at the type of the edit.

```scala
enum Edit[F[_], T, R]:
  case Keep()
  case Replace(layer: F[T])
  case Descend(children: F[(T, Option[R])])
```

**What if the thing I'm unfolding is the edit?**

`Keep` and `Replace` have no recursive positions. In `Descend` I keep the old child next to an optional bit of work. The `Traverse` instance visits each edge and recurses only on the `Some`s. This time that's precisely what I want `hyloM` to do.

On the way down, `R` is the old child and the remaining steps. A conflicting outcome fails the edit in `EitherT[Eval, Error, A]`. On the way up, `R` is an `Option[T]`. Now the two `Option`s are telling me two different things.

| Child result | What happened |
|---|---|
| `None` | I didn't visit the child. |
| `Some(None)` | I visited it and nothing changed. |
| `Some(Some(t))` | Use the new subtree `t`. |

Only the last case requires me to rebuild the parent. The embedding computes its new annotation from the children's heads. Here's where the types land in `edit`.

```scala
type Check[A] = EitherT[Eval, E, A]
type Seed     = (T, S)
type Layer[R] = Edit[F, T, R]

// step: CoalgebraM[Check, Layer, Seed]
// join: Algebra[Layer, Option[T]]
val result = scheme.hyloM(join.lift[Check], step).apply((root, initial))
result.value.value.map(_.getOrElse(root))
```

One subtlety. If I supply a different layer to `Descend` and none of the children changes, that layer gets thrown away. For an unconditional change I have to use `Replace`.

`compose` starts with a single uncovered leaf and folds over the paths with `insert`. It needs both operations because each insertion inspects an existing tree before putting it back together.

```scala
type Cached = Cofree[L, Stats]

val plain  = compose[Question, Outcome, Model](paths)
val cached = compose[Question, Outcome, Cached](paths)
```

The fifth path rebuilds three existing questions, adds a fourth and fills one leaf. The other subtrees are shared between versions of the policy.

| Policy | Covered leaves | Holes | Uncovered contexts out of 32 | New annotations for the edit |
|---|---:|---:|---:|---:|
| Four paths | 4 | 2 | 6 | – |
| Add override for Everything | 5 | 2 | 4 | 5 |
| Add it again | 5 | 2 | 4 | 0 |

Why are there still two holes? I've replaced one hole with a question. I supplied an answer for Everything. I'm still missing Mentions.

These are ordered paths. Insertion order can vary, but two paths that share a prefix must agree on the next question. And a path that asks whether the channel is muted twice and requires different answers is structurally possible and unreachable in a fixed context. That's why the checks also compare all 32 contexts against a separate specification.

## Will it float?

What started out as modelling Slack's notifications turned into a way of modelling another problem entirely. I wanted to try a third one. Would Zainab's [Titanic example](https://github.com/zainab-ali/titanic) fit?

This time I don't know the paths. I have a bunch of passengers and I know who survived. The seed is a set of labelled rows, the remaining features and a fallback prediction. Pick a feature, partition the rows by answer and remove that feature. A pure group, or a group with no useful split, becomes a leaf.

The information gain function from the guessing game works unchanged. In one case the joint distribution is over characters and possible answers, weighted by the current posterior. In the other it's over survival labels and observed answers, obtained by counting rows.

Here's the bit of the coalgebra that does the splitting. Once I've chosen, say, the ticket class, I need a training set for each of First, Second and Third, even if nobody in the current sample travelled third class.

```scala
private def split[X](q: Question[X], state: Training, fallback: Label): L[Training] =
  val groups = state.rows.groupBy(_.passenger.answer(q))
  val next = state.remaining.filterNot(_ == q)
  Right(choices(q)(a => Training(groups.getOrElse(a, Vector.empty), next, fallback)))
```

There's our old friend `choices`. In Slack I put the name of the next stage against each answer. Here I put a smaller training problem. Which means I already know how to write `train`.

```scala
def train[T](rows: Vector[Example], features: Vector[Question[?]] = questions)
    (using Embed[L, T]): T =
  require(rows.nonEmpty)
  ana[L, Training, T](Training(rows, features, counts(rows).majority))(strategy)
```

Pick `Model` for `T` and I get a classifier. Pick `Cofree[L, Cost]` and I get a classifier annotated with the costs needed for pruning. The first line below builds a tree and folds it. In the second, `ana` uses `annotateLayer(summarize)` as its embedding, so the `hylo` underneath computes each annotation as it builds the node.

```scala
val twoPass = annotate[L, Model, Cost](train[Model](training))(summarize)
val fused   = train[Annotated](training)
```

The tests compare every node. The two trees could easily agree on the total number of mistakes and disagree on who survived.

For each candidate split I can calculate the extra training errors I'd make by replacing the whole subtree with a majority prediction, divided by the number of leaves I'd remove. I cache the smallest such value under each node. On each pass I prune all the weakest links using the old costs, then recompute costs at the affected ancestors.

Which leaves me with three possibilities. The subtree contains no candidate, the current node is a candidate, or I have to go looking for candidates in its children.

Here's `pruneAt`. This time I don't have any remaining steps to pass down, so the state is `Unit`. And there's no such thing as a conflicting path, so the error type is `Nothing`.

```scala
def pruneAt(tree: Annotated, threshold: Double): Annotated =
  val outcome = edit[L, Annotated, Unit, Nothing](tree, ()) { (node, _) =>
    val c = node.head
    def relevant(cost: Cost) = cost.leaves > 1 && cost.minAlpha <= threshold + 1e-12
    if !relevant(c) then Right(Edit.Keep())
    else if c.alpha <= threshold + 1e-12 then
      Right(Edit.Replace(Left(Prediction(c.counts.majority, c.counts))))
    else
      Right(Edit.Descend(node.tail.value.map(_.map(child =>
        (child, Option.when(relevant(child.head))(()))))))
  }
  outcome.fold(identity, identity)
```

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

Looking back at the little `hylo` I wanted to write in the first place, I'd expected the interesting part to be getting from a flowchart to a yes or a no. It took all of three questions to discover that I'd ask the lot of them even if the channel was muted.

What I hadn't anticipated was that I'd use the same idea, this time with `hyloM` over a description of an edit, to decide which parts of the tree I could leave alone.

## Running the examples

The code above develops the model in steps. The runnable version uses the final, shared abstractions, rather than keeping every intermediate type around.

* [Slack warm-up](src/FromSlack.scala) and [composing Slack's notification policy](src/Slack.scala)
* [Akinator](src/Akinator.scala)
* [Titanic](src/Titanic.scala)
* [The shared decision tree machinery](src/Decisions.scala), [recursion schemes](src/Schemes.scala) and [information gain](src/Information.scala)

From the root of the repository, with [Scala CLI](https://scala-cli.virtuslab.org/) installed:

```sh
scala-cli run .                 # check all three examples
scala-cli run . -- --play       # y, n or ?
scala-cli run . -- --deep       # also exercise a tree 10,000 levels deep
scala-cli run . -- --bonus      # four more recursion schemes
```

---

**Still here?** [The bonus chapter](bonus/README.md) takes the same examples apart with `para`, `zygo`, `apo` and Elgot. There's also a [Haskell version](haskell/README.md) if you'd like to see which bits disappear when the language is lazy.

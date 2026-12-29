# From colouring a map to solving Sudoku

[Back to the walkthrough](../README.md) · [More recursion schemes](README.md)

What colour is Brazil?

This is a perfectly reasonable question to ask if you're trying to colour a map of South America so that no two countries sharing a border have the same colour. Eric Lippert starts his series [Graph Colouring With Simple Backtracking](https://learn.microsoft.com/en-us/archive/blogs/ericlippert/graph-colouring-with-simple-backtracking-part-one) with a rather annoying bit of geography. Brazil, Bolivia, Paraguay and Argentina each share a border with the other three.

Give me red, green and blue. I'll paint Brazil red, Bolivia green, Paraguay blue and... well, what colour do I paint Argentina?

I could go back and paint Brazil green. For these four countries you can probably tell how that's going to end. But humour me for a minute. How do we get our decision tree to *go back*?

## Who answers the question?

Let's number the countries from 0 to 3 and use a dot for a country we haven't coloured yet. After my first two inspired choices, the map looks like `"RG.."`. For each uncoloured country, cross off the colours already used by its neighbours. Pick the country with the fewest colours left.

```scala
enum Question[A]:
  case Pick(vertex: Int, candidates: String) extends Question[Char]
```

Here's one step, given a palette and a function telling us who borders whom.

```scala
def step(state: String): Free[Question, Either[String, String]] =
  val open = state.indices.iterator.filter(i => state(i) == '.')
  def legal(i: Int) = palette.filterNot(c => neighbours(i).exists(j => state(j) == c))
  open.map(i => (i, legal(i))).minByOption(_._2.length) match
    case None => Free.pure(Right(state))
    case Some((i, cs)) =>
      Free.liftF[Question, Char](Question.Pick(i, cs)).map(c => Left(state.updated(i, c)))
```

There's that signature again! In Slack the seed was the remaining rules. Here it's the partially coloured map. [Akinator](../src/Akinator.scala) uses the remaining questions and the probabilities of the characters. All three share [the same little `tailRecM` loop](../src/Decisions.scala).

```scala
def unfoldProgram[Q[_], S, A](seed: S)(
    step: S => Free[Q, Either[S, A]]
): Free[Q, A] =
  type Program[X] = Free[Q, X]
  Free.defer[Q, A](Monad[Program].tailRecM(seed)(step))
```

Except I can't very well ask my son what colour Brazil is. I'd like to try *all* the answers. What should we interpret the program into?

```scala
val search = new (Question ~> LazyList):
  def apply[A](q: Question[A]): LazyList[A] = q match
    case Question.Pick(_, ds) => LazyList.from(ds)

unfoldProgram(initial)(step).foldMap(search)
```

So where's the backtracking?

When we get to Argentina we're asking `Pick(3, "")`. The interpreter returns `LazyList.empty`. That attempt contributes zero solutions, so `flatMap` tries the next available colour at the last place we had a choice. It still has the original map. There's nothing to undo!

I rather like the distinction here. A question with no answers is a dead end. *No more questions* means we've solved the problem. Our explicit `Branch` deliberately rejects empty answer spaces, so this time we can stop at `Free[Question, A]`.

Packaging the above as `colourings(palette, neighbours, initial)`, let's see what happens if we throw in yellow.

```scala
def borders(i: Int) = (0 until 4).filterNot(_ == i)

assert(colourings("RGB", borders, "....").isEmpty)
assert(colourings("RGBY", borders, "....").toSet == "RGBY".permutations.toSet)
```

All 24 ways of colouring the map. Lovely. Now, about that Sudoku...

## What if Brazil were a 7?

Give me 81 countries and nine colours. Each square shares a border with every other square in its row, column or 3×3 box. Some helpful person has already coloured in a few of the countries for us :)

```scala
val peers = Vector.tabulate(81) { i =>
  def box(n: Int) = (n / 27, n % 9 / 3)
  (0 until 81).filter(j => i != j &&
    (i / 9 == j / 9 || i % 9 == j % 9 || box(i) == box(j)))
}

def solutions(board: Board): LazyList[Board] =
  colourings("123456789", peers, board)
```

That's the entire change to the search. We validate the givens before we start, since the solver only ever asks about blank squares.

At the end of [part three](https://learn.microsoft.com/en-us/archive/blogs/ericlippert/graph-colouring-with-simple-backtracking-part-three), Eric points out a nice consequence of returning the answers lazily. How would you tell if a Sudoku has a unique solution?

```scala
solutions(board).take(2).toList
```

If I get two, I'm done. If I get just one, I've exhausted the alternatives. Try it on an empty board. You really don't want to call `toList` before `take(2)` here.

## Try it

Run [the Scala version](Sudoku.scala) from the repository root. Use a dot or a zero for each blank. Spaces between rows are optional.

```sh
scala-cli run . -- --bonus
scala-cli run . -- --sudoku 53..7.... 6..195... .98....6. 8...6...3 4..8.3..1 7...2...6 .6....28. ...419..5 ....8..79
```

In [the Haskell version](../haskell/src/Sudoku.hs) the continuation lives in the question itself. That gives us a functor, so we can use `unfold` straight out of `Control.Monad.Free`. See the [Haskell notes](../haskell/README.md) for the equivalent commands.

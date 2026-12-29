# From coloring a map to solving Sudoku

[Back to the walkthrough](../README.md) · [More recursion schemes](README.md)

Eric Lippert's series [Graph Colouring With Simple Backtracking](https://learn.microsoft.com/en-us/archive/blogs/ericlippert/graph-colouring-with-simple-backtracking-part-one) starts with a four-country map: Brazil, Bolivia, Paraguay, and Argentina all border one another. With three colors (red, green, blue), after coloring three of them there's no legal color left for the fourth, so the search has to backtrack.

We can express that backtracking search using the exact same `Free` decision-tree loop from Slack and Akinator.

## Search as a `LazyList` interpreter

Represent the map as a string of length 4 where `.` is an uncolored vertex (e.g. `"RG.."`). At each step, pick the uncolored vertex with the fewest legal colors remaining (minimum remaining values):

```scala
enum Question[A]:
  case Pick(vertex: Int, candidates: String) extends Question[Char]
```

One step either finishes with a solved state (`Right(state)`) or asks `Pick(i, cs)` and updates the state with the chosen character (`Left(nextState)`):

```scala
def step(state: String): Free[Question, Either[String, String]] =
  val open = state.indices.iterator.filter(i => state(i) == '.')
  def legal(i: Int) = palette.filterNot(c => neighbours(i).exists(j => state(j) == c))
  open.map(i => (i, legal(i))).minByOption(_._2.length) match
    case None => Free.pure(Right(state))
    case Some((i, cs)) =>
      Free.liftF[Question, Char](Question.Pick(i, cs)).map(c => Left(state.updated(i, c)))
```

This is the same seed-and-step shape used in Slack (remaining rules) and [Akinator](../src/Akinator.scala) (posterior distribution and remaining attributes). All three share [`unfoldProgram`](../src/Decisions.scala):

```scala
def unfoldProgram[Q[_], S, A](seed: S)(
    step: S => Free[Q, Either[S, A]]
): Free[Q, A] =
  type Program[X] = Free[Q, X]
  Free.defer[Q, A](Monad[Program].tailRecM(seed)(step))
```

Instead of supplying one answer, we interpret each question into a `LazyList` of all legal candidates:

```scala
val search = new (Question ~> LazyList):
  def apply[A](q: Question[A]): LazyList[A] = q match
    case Question.Pick(_, ds) => LazyList.from(ds)

unfoldProgram(initial)(step).foldMap(search)
```

Backtracking falls out of `LazyList.flatMap`: when a vertex has no legal colors (`Pick(3, "")`), `search` returns `LazyList.empty`, abandoning that branch without mutating or undoing state. No open vertices left means a solution; a question with zero candidates means a dead end. (Because `Branch` rejects empty domains, we stay in `Free[Question, A]` here rather than tabulating.)

Wrapped as `colourings(palette, neighbours, initial)`:

```scala
def borders(i: Int) = (0 until 4).filterNot(_ == i)

assert(colourings("RGB", borders, "....").isEmpty)
assert(colourings("RGBY", borders, "....").toSet == "RGBY".permutations.toSet)
```

Three colors yield no solutions; four colors yield all 24 valid colorings.

## Sudoku as 81 vertices and 9 colors

Sudoku is the same graph-coloring problem on 81 cells and digits `1`–`9`, where each cell borders every other cell in its row, column, or 3×3 box (with the givens validated upfront, since `step` only visits blanks):

```scala
val peers = Vector.tabulate(81) { i =>
  def box(n: Int) = (n / 27, n % 9 / 3)
  (0 until 81).filter(j => i != j &&
    (i / 9 == j / 9 || i % 9 == j % 9 || box(i) == box(j)))
}

def solutions(board: Board): LazyList[Board] =
  colourings("123456789", peers, board)
```

As Eric notes in [part three](https://learn.microsoft.com/en-us/archive/blogs/ericlippert/graph-colouring-with-simple-backtracking-part-three), returning a `LazyList` makes uniqueness checking trivial without enumerating all solutions (critical on an under-constrained or empty board):

```scala
solutions(board).take(2).toList
```

Two elements means multiple solutions (and stops immediately); one means a unique solution; empty means unsolvable.

## Running it

Run [Sudoku.scala](Sudoku.scala) from the repository root (`.` or `0` for blanks; spaces between rows are optional):

```sh
scala-cli run . -- --bonus
scala-cli run . -- --sudoku 53..7.... 6..195... .98....6. 8...6...3 4..8.3..1 7...2...6 .6....28. ...419..5 ....8..79
```

In [the Haskell version](../haskell/src/Sudoku.hs), putting the continuation directly in `Question` gives a `Functor`, so `Control.Monad.Free.unfold` handles the loop directly. See [haskell/README.md](../haskell/README.md) for commands.

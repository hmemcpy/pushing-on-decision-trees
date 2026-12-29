# Pushing on decision trees in Haskell

Run from this directory with GHC and Cabal. Once Cabal fetches the dependencies, the checks, table export, and guessing game all run completely offline:

```sh
cabal update
cabal run decisions
cabal run decisions -- --tables
cabal run decisions -- --play
cabal run decisions -- --bonus
cabal run decisions -- --sudoku 53..7.... 6..195... .98....6. 8...6...3 4..8.3..1 7...2...6 .6....28. ...419..5 ....8..79
```

Tested with GHC 9.6.7, cabal-install 3.12.1.0, `free` 5.2, and `recursion-schemes` 5.2.3 (no extra packages needed for tracing or decision tables). Answer with `y`, `n`, or `?` when playing - try three yeses, then try six abstentions (`?`).

[Scala path-based walkthrough](../Paths.md) · [Decisions4s article](../README.md) · [Bonus chapter](../bonus/README.md)

## Start with rules

[SlackRules.hs](src/SlackRules.hs) is the Haskell counterpart of the six-row Decisions4s example. Haskell doesn't call the Scala library. It uses [Tables.hs](src/Tables.hs)'s `Rule` and `evaluateFirst`, adding `IsNot` for the two exclusions. `NothingSet` is the channel preference called `Nothing` in Scala; `Nothing` itself means no rule matched.

Look at the type of `thread`:

```haskell
thread :: forall f. Facts f -> f Thread
```

With `f = UnaryTest` it picks the condition out of a row. With `f = IO` it picks the lookup out of a request. We need both operations at the same answer type. Put the `forall` inside a constructor and we can store nine differently typed selectors together:

```haskell
data Field d where
  Field :: Eq x => (forall f. d f -> f x) -> Field d

data Ask d r where
  Ask :: (forall f. d f -> f x) -> (x -> r) -> Ask d r
deriving instance Functor (Ask d)
```

`Field` carries the equality evidence for `matches`. `Ask` pairs a selector with a continuation accepting exactly its answer. This is the shape of `Coyoneda`. We don't need a second GADT of Slack questions or a finite enumeration of answers to run a policy. Unlike Scala's derived schema, the list `fields` is manual: include every selector exactly once. Its order breaks ties within a row.

The state is a pair of remaining fields and surviving rules. `break` finds the first field tested by the first surviving rule. Keeping both halves of the list lets us remove that field without comparing functions.

```haskell
firstStep :: Seed d a -> FreeF (Ask d) (Maybe a) (Seed d a)
firstStep (_, []) = Pure Nothing
firstStep (fields, rows@(first:_)) = case break needed fields of
  (_, []) -> Pure (Just (outcome first))
  (before, Field get : after) -> Free $ Ask get $ \x ->
    (before ++ after, filter (\r -> matches (get (when r)) x) rows)
  where needed (Field get) = get (when first) /= Any
```

`FreeF` already has the two constructors we wanted. `Pure` carries the answer; `Free` carries one question. The algebra needs only `pure` and bind:

```haskell
interpretFirst :: Monad m => d m -> FreeF (Ask d) a (m a) -> m a
interpretFirst _ (Pure a) = pure a
interpretFirst facts (Free (Ask get next)) = get facts >>= next
```

Now choose whether to keep the program. `firstProgram = ana firstStep` fixes the intermediate type to `Free (Ask d) (Maybe a)`.

```haskell
let seed = (fields, rules)
    program = firstProgram seed
    replay = cata (interpretFirst facts) program
    direct = hylo (interpretFirst facts) firstStep seed
```

The checks use `([String], a)` to record field names. Both expressions give the same ordered log without repeats and agree with a separate row scan on all 3,840 inputs: 360 send, 2,418 suppress, 1,062 uncovered. Each asks 15,090 questions in total. Lazy `all` in the Haskell row scan can also short-circuit; the Scala lookup savings aren't a claim about Haskell's baseline.

## What changed in the path-based examples?

Start in [Decisions.hs](src/Decisions.hs). Just like in Scala, a question `q x` pins down the type of its answer `x`. The `Ask` constructor of `Branch` hides `x` existentially while keeping the `Ord`, `Bounded`, and `Enum` dictionaries needed to enumerate every valid answer. Because `Decisions` doesn't export `Ask` and `fork`/`branch` populate every value in `[minBound .. maxBound]`, the interpreter can look up any answer safely. The examples stick to closed, finite enums with lawful ordering and enumeration - don't plug in a partial enum or an unbounded type here.

Our plain tree is `Free (Branch q) a`, and its single-layer view is `FreeF (Branch q) a`. Here's one place where Haskell pushes back a little: `recursion-schemes` uses the `Base` type family to attach a single base functor to each type, and for `Cofree` that base includes the annotation itself. Since we want the *same* logical layer `Layer q a` for both plain `Free` and annotated `Cofree` trees, we bundle projection and embedding explicitly into a small `Store` record. A `cached` store computes each parent annotation from its children's heads (just make sure to pass the same store into every edit).

This version keeps the earlier expression and tagless-final experiments alongside the path-based Slack example.

* [Expressions.hs](src/Expressions.hs) implements Rúnar's `Expr v = Free BoolAlg v` with variable substitution via `>>=`, short-circuiting monadic Boolean operators (`notM`, `&&.`, `||.`), and `interpretExpr` into any monad (`Identity`, `Trace`, or `Tree` via `branch`).
* [Tables.hs](src/Tables.hs) also provides the `evaluateSingle` hit policy, `lookupAnswer` (using `TestEquality` to extract typed column values and reject repeated questions), and `renderMarkdown`.
* [Decisions.hs](src/Decisions.hs) also provides `branch` (to reify expressions and tagless-final policies directly into `Tree q`), a small `Trace q` monad with `explain`, and `collectPaths`/`pathsOf` (used for both Slack paths and Titanic's 10-rule table export).

1. [Slack](src/Slack.hs) models `Facts f` as native higher-kinded data - `Facts Identity` holds answers, `Facts UnaryTest` holds table rules, and `Facts m` feeds the tagless-final `policy`. One nice laziness bonus over Scala: because `Facts` fields are lazy in Haskell, `policy` skips untouched fields even in `Identity` (the tests verify this by putting `error` in every field except `muted`). For the partial policy, `foldM` composes typed paths where pattern matching on `Just Refl` via `TestEquality` proves to the compiler that two questions share the same answer type. Try writing `Muted :-> Mentions` in a step - GHC refuses to compile it.
2. [Akinator](src/Akinator.hs) is where laziness really shows up. We get all three modes from the same `step` coalgebra: build the tree with `ana step initial`, play an existing tree with `cata (interpret ask) tree`, or fuse them directly with `hylo (interpret ask) step initial`. Because `Data.Map.Lazy` holds suspended children, `interpret` only forces the single branch matching the user's answer! The test suite proves this by wiring every unselected branch to throw `error "forced sibling"` if evaluated. (An algebra that summarizes every child, like counting nodes, still traverses the whole tree.)
3. [Titanic](src/Titanic.hs) models `Passenger f` as HKD too, reuses [Information.hs](src/Information.hs) unchanged, and trains the tree with `hylo roll step`. Passing `build model` as `roll` computes pruning costs on the fly during construction, `prune` removes splits using the exact same `edit` traversal that inserted paths in Slack, and `toTable` exports the pruned 10-leaf classifier into a single-hit Markdown table verified across all 324 passenger profiles.

For `edit`, we pull `elgot` straight from [recursion-schemes](https://hackage.haskell.org/package/recursion-schemes-5.2.3/docs/Data-Functor-Foldable.html#v:elgot). The outer `Either` decides whether to short-circuit or descend, while the result `Either e (Maybe t)` distinguishes a domain conflict, a no-op, and a replacement. `Compose f ((,) t)` keeps each original child paired with its recursive result so `join` can traverse for errors and only rebuild when a child actually changed. Skipped edges still allocate a tiny wrapper, but their subtrees stay untouched.

## Bonus · From colouring a map to solving Sudoku

[The Scala walkthrough](../bonus/Sudoku.md) asks what happens if a question has several legal answers, or none at all. In [Sudoku.hs](src/Sudoku.hs), put the continuation in the question and we get a `Functor` for free.

```haskell
data Question r = Pick Int String (Char -> r) deriving Functor
```

Now the `free` package already has the unfold we need. The search is `foldFree search . unfold step`. The list interpreter maps the continuation over the legal colours. An impossible square contributes `[]`, a completed board contributes a singleton, and `take 2` is enough to check uniqueness. Run `cabal run decisions -- --bonus` to check both the four-country map and the Sudoku puzzles.

## Comparing the ports

Both ports use the exact same seven-column extract of [Zainab's Titanic data](https://github.com/zainab-ali/titanic), with the parser tailored to that unquoted CSV (blank ages default to `Adult`, blank ports to `Southampton`). So both ports see the exact same train/validation/test passengers, `split.txt` freezes the zero-based shuffle produced by Scala 3.8.4's `new scala.util.Random(42).shuffle((0 until 1309).toVector)`: the first 785 rows train, the next 262 validate, and the last 262 test, breaking validation ties in favor of fewer leaves.

The Haskell checks exercise Slack's expression AST, tagless-final policy, `Trace` logs, 10-path tree reification, first-match and single-hit tables, 326 Slack subset/order combinations, all 64 contexts before and after the DnD-override rule, all six simulated Akinator characters, lazy branch selection, the full Titanic pruning sequence, and all 324 passenger profiles against the exported 10-rule table. Both ports produce identical predictions for all 1,309 passengers across all ten pruning stages: the greedy tree has 89 leaves (200/262 validation, 206/262 test), and the selected tree has 10 leaves (200/262 validation, 208/262 test) - keeping in mind this is a single split.

While the two ports agree on the data, their boundary behavior differs slightly: Scala rejects an empty training set upfront, whereas Haskell falls back to `Died`; Haskell's scoring code assumes valid weights and finite scores; and on EOF at the console, Haskell treats it as an abstention (`Unknown`), whereas Scala exits the game.

Finally, the Haskell port uses standard lazy recursion schemes directly. The 10,000-level stress test in the Scala project specifically exercises Scala's `Eval` trampolining and isn't meant as a general stack-safety guarantee for arbitrary Haskell folds.

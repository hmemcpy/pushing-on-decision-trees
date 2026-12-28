# Pushing on decision trees in Haskell

Run from this directory with GHC and Cabal. The checks and the guessing game work offline once Cabal has fetched the dependencies.

```sh
cabal update
cabal run decisions
cabal run decisions -- --play
```

Tested with GHC 9.6.7, cabal-install 3.12.1.0, free 5.2 and recursion-schemes 5.2.3. Use `y`, `n` or `?` when playing. Try three yeses and then six abstentions.

[Back to the Scala walkthrough](../README.md) · [Bonus chapter](../bonus/README.md)

## What changed in translation?

Start in [Decisions.hs](src/Decisions.hs). A question `q x` determines the type of the answer `x`. The constructor of `Branch` hides that type and retains the evidence needed to enumerate its values. The example uses closed, finite enums with lawful ordering and enumeration. The module hides the constructor and populates every label in `fork`, so the interpreter can look up any such answer. Don't substitute a partial enum or an unbounded domain here.

The ordinary tree is `Free (Branch q) a`. Its one-layer view is `FreeF (Branch q) a`. Haskell's `Base` type family assigns a single base functor to a type. For a `Cofree` tree that base includes the annotation. We want the same logical layer for both trees, so we pass the two operations explicitly in a `Store`. A cached store derives the parent annotation from its children. Use the same store on every edit.

1. [Slack](src/Slack.hs) composes typed paths with `foldM`. Pattern matching on `Just Refl` proves two answer types coincide. The instance checks the actual question as well. Try substituting `Muted :-> Mentions` for a step. GHC rejects it.
2. [The guessing game](src/Guessing.hs) offers three views of one strategy. Keep the tree with `ana step initial`, play it with `cata (interpret ask) tree`, or fuse them with `hylo (interpret ask) step initial`. The lazy map stores suspended children and the interpreter demands one. The test makes every unselected transition throw if forced. An algebra that sums all children still visits the entire tree.
3. [Titanic](src/Titanic.hs) reuses [information gain](src/Information.hs) and learns the tree with `hylo roll step`. Setting `roll` to the cached builder computes pruning costs directly. Its edit removes questions using the same traversal that added them in Slack.

The package [recursion-schemes](https://hackage.haskell.org/package/recursion-schemes-5.2.3/docs/Data-Functor-Foldable.html#v:elgot) supplies `elgot`. In `edit`, the outer choice stops or continues. The result type `Either e (Maybe t)` distinguishes failure, no change and replacement. `Compose f ((,) t)` keeps the old child beside its recursive result. The join traverses those results to propagate errors. Skipped edges still take work, but their subtrees stay closed.

## Comparing the ports

The [Titanic data](https://github.com/zainab-ali/titanic) are the same seven-column extract as in the Scala project. The parser targets that unquoted extract. It treats blank ages as adult and blank ports as Southampton. To compare the same passengers, split.txt contains the zero-based permutation generated with Scala 3.8.4 using `new scala.util.Random(42).shuffle((0 until 1309).toVector)`. The first 785 rows train the model, the next 262 select it and the last 262 test it. Selection breaks ties in favor of fewer leaves.

The checks cover 65 Slack subset/order combinations, all 32 contexts before and after the extra rule, all six simulated characters, lazy branch selection, and the pruning sequence. Both languages produced identical predictions for all 1,309 passengers at each of the ten pruning stages. The selected tree has ten leaves, with 200 correct on validation and 208 on test. The greedy tree has 89 leaves, with 200 and 206 correct respectively. This is a single split.

The two examples agree on the supplied data. Their input handling differs. Scala rejects an empty training set, whereas the Haskell example starts with a fallback of `Died`. The Haskell scoring code assumes valid weights and finite scores. The console in Haskell treats end of input as an abstention, whereas Scala ends the game.

The Haskell code uses ordinary lazy recursion schemes. The Scala 10,000-level stress test exercises Scala's trampolining and does not establish a general stack guarantee for arbitrary Haskell folds.

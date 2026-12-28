module Slack where

import Control.Comonad.Cofree (Cofree)
import qualified Control.Monad.Trans.Free as F
import Data.Functor (void)
import Data.Functor.Identity (Identity(..))
import Data.List (permutations, subsequences)
import Data.Type.Equality (TestEquality(..), (:~:)(Refl))
import Decisions
import Expressions
import Tables

data Preference = Everything | Mentions deriving (Eq, Ord, Bounded, Enum, Show)

data Q x where
  Muted, InDnD, Override, DirectMessage, Mention :: Q Bool
  Channel :: Q Preference

-- Refl is evidence that the edge label types agree. Muted and InDnD
-- are still different questions, even though both accept Bool.
instance TestEquality Q where
  testEquality Muted Muted                 = Just Refl
  testEquality InDnD InDnD                 = Just Refl
  testEquality Override Override           = Just Refl
  testEquality DirectMessage DirectMessage = Just Refl
  testEquality Mention Mention             = Just Refl
  testEquality Channel Channel             = Just Refl
  testEquality _ _                         = Nothing

-- Higher-kinded record: Facts Identity holds answers, Facts UnaryTest holds table rules,
-- Facts m feeds the tagless-final policy directly.
data Facts f = Facts
  { preference    :: f Preference
  , muted         :: f Bool
  , dnd           :: f Bool
  , overrideDnD   :: f Bool
  , directMessage :: f Bool
  , mention       :: f Bool
  }

reader :: Facts f -> Q x -> f x
reader f = \case
  Muted         -> muted f
  InDnD         -> dnd f
  Override      -> overrideDnD f
  Channel       -> preference f
  DirectMessage -> directMessage f
  Mention       -> mention f

answer :: Facts Identity -> Q x -> x
answer f q = runIdentity (reader f q)

fields :: (forall x. (Ord x, Bounded x, Enum x) => Q x -> f x) -> Facts f
fields ask = Facts
  { preference    = ask Channel
  , muted         = ask Muted
  , dnd           = ask InDnD
  , overrideDnD   = ask Override
  , directMessage = ask DirectMessage
  , mention       = ask Mention
  }

-- --- Complete Slack policy: function, expression AST, and tagless final ---

notifyUser :: Facts Identity -> Bool
notifyUser (Facts (Identity c) (Identity m) (Identity d) (Identity o) (Identity dm) (Identity a)) =
  not m && (not d || o) && (c == Everything || dm || a)

atom :: Q Bool -> Expr (Test Q)
atom q = variable (Test q id)

availableExpr, relevantExpr, notificationsExpr :: Expr (Test Q)
availableExpr = notE (atom Muted) &&^ (notE (atom InDnD) ||^ atom Override)
relevantExpr  = variable (Test Channel (== Everything)) ||^ atom DirectMessage ||^ atom Mention
notificationsExpr = availableExpr &&^ relevantExpr

policy :: Monad m => Facts m -> m Bool
policy f = avail &&. rel
  where
    avail = notM (muted f) &&. (notM (dnd f) ||. overrideDnD f)
    rel   = ((== Everything) <$> preference f) ||. directMessage f ||. mention f

-- --- Decision tables (first-match and disjoint single-hit) ---

anyFacts :: Facts UnaryTest
anyFacts = Facts Any Any Any Any Any Any

matchFacts :: Facts UnaryTest -> Facts Identity -> Bool
matchFacts r f =
     matches (preference r)    (runIdentity (preference f))
  && matches (muted r)         (runIdentity (muted f))
  && matches (dnd r)           (runIdentity (dnd f))
  && matches (overrideDnD r)   (runIdentity (overrideDnD f))
  && matches (directMessage r) (runIdentity (directMessage f))
  && matches (mention r)       (runIdentity (mention f))

ordered :: [Rule Facts Bool]
ordered =
  [ Rule anyFacts { muted = Is True } False
  , Rule anyFacts { dnd = Is True, overrideDnD = Is False } False
  , Rule anyFacts { preference = Is Everything } True
  , Rule anyFacts { directMessage = Is True } True
  , Rule anyFacts { mention = Is True } True
  , Rule anyFacts False
  ]

toTable :: [Path Q Bool] -> Either TableError [Rule Facts Bool]
toTable = traverse $ \(Path ss out) -> do
  c  <- lookupAnswer Channel ss
  m  <- lookupAnswer Muted ss
  d  <- lookupAnswer InDnD ss
  o  <- lookupAnswer Override ss
  dm <- lookupAnswer DirectMessage ss
  a  <- lookupAnswer Mention ss
  pure (Rule (Facts c m d o dm a) out)

renderSlackTable :: [Rule Facts Bool] -> String
renderSlackTable rules = renderMarkdown headers (map renderRow rules)
  where
    headers =
      [ "(I) preference", "(I) muted", "(I) dnd"
      , "(I) overrideDnD", "(I) directMessage", "(I) mention", "(O) decision"
      ]
    showBool b = if b then "true" else "false"
    renderRow (Rule r out) =
      [ showTest show (preference r)
      , showTest showBool (muted r)
      , showTest showBool (dnd r)
      , showTest showBool (overrideDnD r)
      , showTest showBool (directMessage r)
      , showTest showBool (mention r)
      , showBool out
      ]

-- --- Partial policy composed from five paths ---

paths :: [Path Q Bool]
paths =
  [ Path [Muted :-> True] False
  , Path [Muted :-> False, InDnD :-> True, Override :-> False] False
  , Path [Muted :-> False, InDnD :-> False, Channel :-> Everything] True
  , Path [Muted :-> False, InDnD :-> False, Channel :-> Mentions, DirectMessage :-> True] True
  , Path [Muted :-> False, InDnD :-> False, Channel :-> Mentions, DirectMessage :-> False, Mention :-> True] True ]

extra :: Path Q Bool
extra = Path [Muted :-> False, InDnD :-> True, Override :-> True,
              Channel :-> Everything] True

type L = Layer Q (Maybe Bool)
data Stats = Stats Int Int Int deriving (Show, Eq)

stats :: L Stats -> Stats
stats (F.Pure Nothing)  = Stats 0 0 1
stats (F.Pure (Just _)) = Stats 0 1 0
stats (F.Free b) = foldr add (Stats 1 0 0) b
  where add (Stats a c h) (Stats x y z) = Stats (a+x) (c+y) (h+z)

policyStore :: Store L (Cofree L Stats)
policyStore = cached stats

contexts :: [Facts Identity]
contexts =
  [ Facts (Identity c) (Identity m) (Identity d) (Identity o) (Identity dm) (Identity a)
  | m <- bs, d <- bs, o <- bs, c <- [Everything, Mentions], dm <- bs, a <- bs
  ]
  where bs = [False, True]

expected :: Bool -> Facts Identity -> Maybe Bool
expected revised (Facts (Identity c) (Identity m) (Identity d) (Identity o) (Identity dm) (Identity a))
  | m = Just False
  | d && not o = Just False
  | d && not revised = Nothing
  | c == Everything = Just True
  | not d && (dm || a) = Just True
  | otherwise = Nothing

check :: Bool -> IO ()
check showTables = do
  let ok :: Show e => Either e a -> a
      ok = either (error . show) id

  -- 1. Expression AST, tagless final, tree reification, tracing, and first-match/single-hit tables.
  let fromExpr   = interpretExpr notificationsExpr branch
      fromPolicy = policy (fields branch)
      exprPaths  = collectPaths plain pure fromExpr
      polPaths   = collectPaths plain pure fromPolicy
      named      = variable "available" &&^ variable "relevant"
      expanded   = named >>= \case
        "available" -> availableExpr
        "relevant"  -> relevantExpr
        other       -> error other
      expPaths   = collectPaths plain pure (interpretExpr expanded branch)
      fullTable  = ok (toTable exprPaths)
      failAsk :: Q x -> Identity x
      failAsk _ = error "unexpected question"
      mutedOnly = Facts
        { preference    = error "unexpected preference"
        , muted         = Identity True
        , dnd           = error "unexpected dnd"
        , overrideDnD   = error "unexpected overrideDnD"
        , directMessage = error "unexpected directMessage"
        , mention       = error "unexpected mention"
        }
  assertThat "10 paths" (length exprPaths == 10 && exprPaths == polPaths && expPaths == exprPaths)
  assertThat "expr short-circuit" (not (runIdentity (interpretExpr (literal False &&^ atom Muted) (\q -> failAsk q)))
                                && runIdentity (interpretExpr (literal True ||^ atom Mention) (\q -> failAsk q)))
  assertThat "lazy policy short-circuit" (not (runIdentity (policy mutedOnly)))
  assertThat "all 64 complete" $ flip all contexts $ \ctx ->
    let want  = notifyUser ctx
        tr    = runTrace (interpretExpr notificationsExpr (explain (answer ctx)))
    in runIdentity (policy ctx) == want
    && runIdentity (interpretExpr notificationsExpr (\q -> reader ctx q)) == want
    && answerWith plain (answer ctx) fromExpr == want
    && answerWith plain (answer ctx) fromPolicy == want
    && evaluateFirst matchFacts ordered ctx == Just want
    && evaluateSingle matchFacts fullTable ctx == Right (Just want)
    && snd tr == want
    && runTrace (policy (fields (explain (answer ctx)))) == tr
    && runTrace (evaluate plain (explain (answer ctx)) fromPolicy) == tr

  -- 2. Partial policy composition, sharing, conflicts, and single-hit table checks.
  let before = ok (compose policyStore paths)
      after  = ok (insert policyStore before extra)
      results store tree = [answerWith store (answer c) tree | c <- contexts]
      compareOrder ps = let raw = ok (compose plain ps)
                            annotated = ok (compose policyStore ps)
                        in results plain raw == results policyStore annotated
                        && length (pathsOf plain raw) == length ps
      orders = concatMap permutations (subsequences paths)
      partialTable  = ok (toTable (pathsOf policyStore before))
      extendedTable = ok (toTable (pathsOf policyStore after))
      overlapTable  = ok (toTable (paths ++ take 1 paths))
      repeatedPath  = Path [Muted :-> True, Muted :-> True] False
  assertThat "orders" (length orders == 326 && all compareOrder orders)
  assertThat "Slack before" (results policyStore before == map (expected False) contexts
                          && summary before == Stats 6 5 2)
  assertThat "Slack after" (results policyStore after == map (expected True) contexts
                         && summary after == Stats 7 6 2)
  assertThat "Slack tables"
    (void (toTable [repeatedPath]) == Left DuplicateQuestion
     && all (\c -> evaluateSingle matchFacts partialTable c == Right (expected False c)) contexts
     && all (\c -> evaluateSingle matchFacts extendedTable c == Right (expected True c)) contexts
     && all (\c -> (evaluateSingle matchFacts overlapTable c == Left MultipleMatches) == runIdentity (muted c)) contexts)

  let conflict p = either Just (const Nothing) (insert policyStore before p)
  assertThat "conflicts" (conflict (Path [] True) == Just PathEndsAtBranch
    && conflict (Path [InDnD :-> True] True) == Just DifferentQuestions
    && conflict (Path [Muted :-> True] True) == Just ConflictingOutcome
    && conflict (Path [Muted :-> True, Mention :-> False] True) == Just PathPastLeaf)
  -- A duplicate must return the old root without calling build at all.
  let noRebuild = policyStore { build = const (error "rebuilt duplicate") }
  assertThat "duplicate" (summary (ok (insert noRebuild after extra)) == summary after)

  if showTables then do
    putStrLn "### Slack (first match)\n"
    putStrLn (renderSlackTable ordered)
    putStrLn "### Slack (five disjoint paths)\n"
    putStrLn (renderSlackTable partialTable)
  else pure ()

  putStrLn "Slack: expressions, tagless final, trees and tables agree on all 64 contexts (326 orders, 10 -> 6 uncovered, 2 -> 2 holes)."

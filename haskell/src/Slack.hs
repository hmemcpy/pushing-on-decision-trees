module Slack where

import Control.Comonad.Cofree (Cofree)
import qualified Control.Monad.Trans.Free as F
import Data.List (permutations, subsequences)
import Data.Type.Equality (TestEquality(..), (:~:)(Refl))
import Decisions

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

data Context = Context Bool Bool Bool Preference Bool Bool

answer :: Context -> Q x -> x
answer (Context m d o c dm a) = \case
  Muted -> m
  InDnD -> d
  Override -> o
  Channel -> c
  DirectMessage -> dm
  Mention -> a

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

policy :: Store L (Cofree L Stats)
policy = cached stats

contexts :: [Context]
contexts = [Context m d o c dm a | m <- bs, d <- bs, o <- bs,
            c <- [Everything,Mentions], dm <- bs, a <- bs] where bs = [False,True]

expected :: Bool -> Context -> Maybe Bool
expected revised (Context m d o c dm a)
  | m = Just False
  | d && not o = Just False
  | d && not revised = Nothing
  | c == Everything = Just True
  | not d && (dm || a) = Just True
  | otherwise = Nothing

check :: IO ()
check = do
  let ok = either (error . show) id
      before = ok (compose policy paths)
      after = ok (insert policy before extra)
      results store tree = [answerWith store (answer c) tree | c <- contexts]
      compareOrder ps = let raw = ok (compose plain ps)
                            annotated = ok (compose policy ps)
                        in results plain raw == results policy annotated
                        && length (routes plain raw) == length ps
      orders = concatMap permutations (subsequences paths)
  assertThat "orders" (length orders == 326 && all compareOrder orders)
  assertThat "Slack before" (results policy before == map (expected False) contexts
                          && summary before == Stats 6 5 2)
  assertThat "Slack after" (results policy after == map (expected True) contexts
                         && summary after == Stats 7 6 2)
  let conflict p = either Just (const Nothing) (insert policy before p)
  assertThat "conflicts" (conflict (Path [] True) == Just PathEndsAtBranch
    && conflict (Path [InDnD :-> True] True) == Just DifferentQuestions
    && conflict (Path [Muted :-> True] True) == Just ConflictingOutcome
    && conflict (Path [Muted :-> True, Mention :-> False] True) == Just PathPastLeaf)
  -- A duplicate must return the old root without calling build at all.
  let noRebuild = policy {build = const (error "rebuilt duplicate")}
  assertThat "duplicate" (summary (ok (insert noRebuild after extra)) == summary after)
  putStrLn "Slack: 326 orders, 64 contexts. Uncovered contexts 10 -> 6, holes 2 -> 2."

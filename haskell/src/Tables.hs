module Tables
  ( UnaryTest(..), matches, showTest
  , Rule(..), TableError(..)
  , evaluateFirst, evaluateSingle
  , Field(..), firstStep, interpretFirst, firstProgram
  , lookupAnswer, renderMarkdown
  ) where

import Control.Monad.Free (Free)
import Control.Monad.Trans.Free (FreeF(..))
import Data.Functor.Foldable (ana)
import Data.List (intercalate, transpose)
import Data.Type.Equality (TestEquality(..), (:~:)(Refl))
import Decisions (Step(..))

data UnaryTest a = Any | Is a | IsNot a deriving (Eq, Show)

matches :: Eq a => UnaryTest a -> a -> Bool
matches Any    _ = True
matches (Is x) y = x == y
matches (IsNot x) y = x /= y

showTest :: (a -> String) -> UnaryTest a -> String
showTest _ Any    = "-"
showTest f (Is x) = f x
showTest f (IsNot x) = "not(" ++ f x ++ ")"

data Rule d a = Rule { when :: d UnaryTest, outcome :: a }

data TableError = DuplicateQuestion | MultipleMatches deriving (Eq, Show)

evaluateFirst :: (d UnaryTest -> input -> Bool) -> [Rule d a] -> input -> Maybe a
evaluateFirst checkRule rules input = case [outcome r | r <- rules, checkRule (when r) input] of
  []    -> Nothing
  (x:_) -> Just x

-- A selector works on the tests and on the effectful inputs at the same type.
data Field d where
  Field :: Eq x => (forall f. d f -> f x) -> Field d

data Ask d r where
  Ask :: (forall f. d f -> f x) -> (x -> r) -> Ask d r
deriving instance Functor (Ask d)

-- Supply each field once. Remove by position, without comparing functions.
type Seed d a = ([Field d], [Rule d a])

firstStep :: Seed d a -> FreeF (Ask d) (Maybe a) (Seed d a)
firstStep (_, []) = Pure Nothing
firstStep (fields, rows@(first:_)) = case break needed fields of
  (_, []) -> Pure (Just (outcome first))
  (before, Field get : after) -> Free $ Ask get $ \x ->
    (before ++ after, filter (\r -> matches (get (when r)) x) rows)
  where needed (Field get) = get (when first) /= Any

interpretFirst :: Monad m => d m -> FreeF (Ask d) a (m a) -> m a
interpretFirst _ (Pure a) = pure a
interpretFirst facts (Free (Ask get next)) = get facts >>= next

firstProgram :: Seed d a -> Free (Ask d) (Maybe a)
firstProgram = ana firstStep

evaluateSingle :: (d UnaryTest -> input -> Bool) -> [Rule d a] -> input -> Either TableError (Maybe a)
evaluateSingle checkRule rules input = case [outcome r | r <- rules, checkRule (when r) input] of
  []  -> Right Nothing
  [x] -> Right (Just x)
  _   -> Left MultipleMatches

-- Extract the unique answer for a question from a path, rejecting repeated questions.
lookupAnswer :: TestEquality q => q x -> [Step q] -> Either TableError (UnaryTest x)
lookupAnswer target steps = case concatMap matchStep steps of
  []  -> Right Any
  [v] -> Right (Is v)
  _   -> Left DuplicateQuestion
  where
    matchStep (q :-> v) = case testEquality target q of
      Just Refl -> [v]
      Nothing   -> []

renderMarkdown :: [String] -> [[String]] -> String
renderMarkdown headers rows = unlines (formatRow headers : separator : map formatRow rows)
  where
    widths = map (maximum . map length) (transpose (headers : rows))
    pad w s =
      let extra = w - length s
          left  = extra `div` 2
          right = extra - left
      in replicate left ' ' ++ s ++ replicate right ' '
    formatRow cells = "|" ++ intercalate "|" (zipWith pad widths cells) ++ "|"
    separator       = "|" ++ intercalate "|" (map (`replicate` '-') widths) ++ "|"
